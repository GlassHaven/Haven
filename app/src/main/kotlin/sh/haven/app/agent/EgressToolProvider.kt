package sh.haven.app.agent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import sh.haven.core.data.agent.AgentConsentManager
import sh.haven.core.data.agent.EgressDecision
import sh.haven.core.data.agent.EgressTarget
import sh.haven.core.data.agent.McpToolCategory
import sh.haven.core.local.egress.EgressDeniedException
import sh.haven.core.local.egress.EgressGateProxy
import sh.haven.core.local.egress.SsrfBlockedException
import sh.haven.core.mcp.McpError
import sh.haven.core.security.EgressGrantSigner
import sh.haven.core.security.EgressSigningKeyStore
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Controlled-egress consent tools:
 * - [REQUEST_EGRESS_GRANT] & [GET_EGRESS_SIGNING_SECRET]: HMAC-signed grants
 *   for external workstation egress proxies.
 * - [WEB_FETCH]: On-device consent-gated, SSRF-guarded read-only HTTP(S) GET
 *   for AI chat and local MCP clients without requiring shell execution.
 *
 * [clientHintProvider] reads the calling MCP client name for the sheet's
 * "From:" line; egress consent ignores it for bypass purposes entirely.
 */
internal class EgressToolProvider(
    private val consentManager: AgentConsentManager,
    private val context: Context,
    private val clientHintProvider: () -> String?,
    /** Secret source; injectable so the handler glue unit-tests without Keystore. */
    private val secretProvider: () -> ByteArray = { EgressSigningKeyStore.getOrCreateSecret(context) },
    private val egressGateProxy: EgressGateProxy = EgressGateProxy(consentManager),
    private val baseHttpClient: OkHttpClient = defaultFetchClient(),
    /** Test hook overriding the SSRF gate on `web_fetch` (used ONLY in loopback unit tests). */
    private val customAuthorizer: (suspend (host: String, port: Int, scheme: String, reason: String) -> List<java.net.InetAddress>)? = null,
) : ToolProvider {

    override val defaultCategory = McpToolCategory.CONNECTIONS

    override fun tools(): Map<String, ToolHandler> = toolMapOf(
        REQUEST_EGRESS_GRANT to ToolHandler(
            description = "Request a human-approved internet-egress grant for a sandboxed agent's " +
                "Bash request to host:port. Raises a dedicated non-bypassable consent sheet on the " +
                "phone (Allow once / Allow session / Deny); fails closed to a signed deny on timeout " +
                "or when Haven is unreachable. The decision is HMAC-SHA256 signed for the root egress " +
                "proxy to verify against its provisioned secret. Called by the claude-egress-proxy " +
                "client, not by the sandboxed model directly.",
            inputSchema = objectSchema {
                string("request_id", "Proxy-generated unique id for this parked request.", required = true)
                string("sandbox_id", "Identifier of the requesting sandbox.", required = true)
                string("host", "Target host exactly as the proxy will dial it (no normalisation).", required = true)
                integer("port", "Target port.", required = true)
                string("scheme", "https or http.", enum = listOf("https", "http"), required = true)
                string("reason", "Proxy-generated display reason (untrusted text).")
            },
            consentLevel = sh.haven.core.data.agent.ConsentLevel.EVERY_CALL,
            nonBypassable = true,
            summarise = { args ->
                "Allow internet egress to ${args.optString("host", "?")}:${args.optInt("port", 0)}?"
            },
        ) { args -> requestEgressGrant(args) },

        GET_EGRESS_SIGNING_SECRET to ToolHandler(
            description = "Reveal the egress decision signing secret so it can be provisioned " +
                "root-owned (0600) to the host's /usr/local/lib/claude-egress/haven.key. Consent-gated: " +
                "Ian approves the reveal on the phone. Returns the base64 secret, a key id, and the " +
                "canonical message format. Haven never writes host root files itself.",
            inputSchema = emptyObjectSchema(),
            consentLevel = sh.haven.core.data.agent.ConsentLevel.EVERY_CALL,
            nonBypassable = true,
            summarise = { "Reveal the egress signing secret to provision the host?" },
        ) { egressSigningSecret() },

        WEB_FETCH to ToolHandler(
            description = "Fetch a public HTTP/HTTPS URL via a read-only GET request after user egress " +
                "consent (Allow once / Allow session / Deny) and SSRF validation (blocks localhost, " +
                "RFC 1918 LAN, link-local, and CGNAT/mesh addresses across initial and redirect hops). " +
                "Strips HTML scripts/tags into readable text by default (set stripHtml:false for raw HTML); " +
                "JSON, Markdown, and plain text are returned verbatim up to maxChars.",
            inputSchema = objectSchema {
                string("url", "Public https:// or http:// URL to fetch.", required = true)
                integer("maxChars", "Maximum characters of body text to return (500..100000). Default 16000.")
                boolean("stripHtml", "Convert text/html responses into plain readable text. Default true.")
            },
            consentLevel = sh.haven.core.data.agent.ConsentLevel.EVERY_CALL,
            nonBypassable = true,
            summarise = { args ->
                "Fetch URL ${args.optString("url", "?").take(120)}?"
            },
        ) { args -> webFetch(args) },
    )

    private suspend fun requestEgressGrant(args: JSONObject): JSONObject {
        val requestId = args.optString("request_id").takeIf { it.isNotEmpty() }
            ?: throw McpError(-32602, "request_id is required")
        val sandboxId = args.optString("sandbox_id").takeIf { it.isNotEmpty() }
            ?: throw McpError(-32602, "sandbox_id is required")
        val host = args.optString("host").takeIf { it.isNotEmpty() }
            ?: throw McpError(-32602, "host is required")
        val port = args.optInt("port", -1).takeIf { it in 1..65535 }
            ?: throw McpError(-32602, "port must be 1..65535")
        val scheme = args.optString("scheme", "https").takeIf { it == "https" || it == "http" }
            ?: throw McpError(-32602, "scheme must be https or http")
        val reason = args.optString("reason", "Bash egress to $host")

        val target = EgressTarget(requestId, sandboxId, host, port, scheme, reason)
        val decision = consentManager.requestEgressConsent(target, clientHintProvider(), timeoutMs = 60_000)

        val now = System.currentTimeMillis()
        val decisionStr: String
        val expiryMs: Long?
        when (decision) {
            EgressDecision.ONCE -> { decisionStr = EgressGrantSigner.DECISION_ONCE; expiryMs = now + ONCE_TTL_MS }
            EgressDecision.SESSION -> { decisionStr = EgressGrantSigner.DECISION_SESSION; expiryMs = now + SESSION_TTL_MS }
            EgressDecision.DENY -> { decisionStr = EgressGrantSigner.DECISION_DENY; expiryMs = null }
        }
        val grantId = UUID.randomUUID().toString()
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val secret = secretProvider()
        val signature = EgressGrantSigner.signDecision(
            secret, requestId, sandboxId, host, port, decisionStr, expiryMs, grantId, nonce,
        )
        return JSONObject().apply {
            put("decision", decisionStr)
            put("host", host)
            put("port", port)
            put("scheme", scheme)
            put("sandbox_id", sandboxId)
            put("request_id", requestId)
            put("expiry_ms", expiryMs ?: JSONObject.NULL)
            put("grant_id", grantId)
            put("nonce", nonce)
            put("signature", signature)
        }
    }

    private suspend fun egressSigningSecret(): JSONObject {
        val target = EgressTarget(
            requestId = "reveal-signing-secret-${UUID.randomUUID()}",
            sandboxId = "provision-host",
            host = "signing-key.local",
            port = 1,
            scheme = "https",
            reason = "Reveal the egress decision signing secret to provision the host",
        )
        val decision = consentManager.requestEgressConsent(target, clientHintProvider(), timeoutMs = 60_000)
        if (decision != EgressDecision.ONCE) {
            throw McpError(-32001, "Egress signing secret reveal denied")
        }
        val secret = secretProvider()
        return JSONObject().apply {
            put("algorithm", EgressGrantSigner.ALGORITHM)
            put("secret_base64", java.util.Base64.getEncoder().encodeToString(secret))
            put("key_id", signingKeyId(secret))
            put(
                "canonical_format",
                "request_id\\nsandbox_id\\nhost\\nport\\ndecision\\nexpiry_ms(empty if null)\\ngrant_id\\nnonce",
            )
        }
    }

    private suspend fun webFetch(args: JSONObject): JSONObject {
        val rawUrl = args.optString("url").trim()
        if (rawUrl.isEmpty()) {
            throw McpError(-32602, "url is required")
        }
        val maxChars = args.optInt("maxChars", DEFAULT_FETCH_MAX_CHARS).coerceIn(500, 100_000)
        val stripHtml = args.optBoolean("stripHtml", true)

        var currentUrl = rawUrl.toHttpUrlOrNull()
            ?: throw McpError(-32602, "Invalid http/https URL: $rawUrl")
        if (currentUrl.username.isNotEmpty() || currentUrl.password.isNotEmpty()) {
            throw McpError(-32602, "URLs with embedded credentials are not allowed")
        }

        var hops = 0
        while (true) {
            val scheme = currentUrl.scheme.lowercase(Locale.ROOT)
            if (scheme != "https" && scheme != "http") {
                throw McpError(-32602, "Unsupported URL scheme: $scheme")
            }
            val host = currentUrl.host
            val port = currentUrl.port
            val reason = "web_fetch GET ${currentUrl.redact()}"

            val pinnedAddresses = try {
                val authorizer = customAuthorizer
                if (authorizer != null) {
                    authorizer(host, port, scheme, reason)
                } else {
                    egressGateProxy.authorizeAndResolve(
                        sandboxId = WEB_FETCH_SANDBOX_ID,
                        clientHint = clientHintProvider(),
                        rawHost = host,
                        port = port,
                        scheme = scheme,
                        reason = reason,
                        timeoutMs = 55_000L,
                    )
                }
            } catch (e: SsrfBlockedException) {
                throw McpError(-32003, e.message ?: "Blocked destination")
            } catch (e: EgressDeniedException) {
                throw McpError(-32001, e.message ?: "Egress denied")
            }

            val pinnedClient = baseHttpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(
                    Dns { lookupHost ->
                        if (lookupHost.equals(host, ignoreCase = true) ||
                            lookupHost.trim('[', ']').equals(host.trim('[', ']'), ignoreCase = true)
                        ) {
                            pinnedAddresses
                        } else {
                            throw java.net.UnknownHostException("Unexpected unpinned lookup: $lookupHost")
                        }
                    },
                )
                .build()

            val request = Request.Builder()
                .url(currentUrl)
                .get()
                .header("User-Agent", "Haven-WebFetch/1.0")
                .header("Accept", "text/markdown, text/plain, application/json, text/html;q=0.9, */*;q=0.5")
                .build()

            val hopOutcome = withContext(Dispatchers.IO) {
                try {
                    pinnedClient.newCall(request).execute().use { resp ->
                        val code = resp.code
                        if (code in REDIRECT_CODES) {
                            val location = resp.header("Location")?.trim()?.takeIf { it.isNotEmpty() }
                                ?: throw McpError(-32603, "HTTP $code redirect missing Location header")
                            val nextUrl = currentUrl.resolve(location)
                                ?: throw McpError(-32602, "Invalid redirect Location: $location")
                            if (nextUrl.username.isNotEmpty() || nextUrl.password.isNotEmpty()) {
                                throw McpError(-32602, "Redirect to URL with embedded credentials blocked")
                            }
                            FetchHopOutcome.Redirect(nextUrl)
                        } else {
                            val contentType = resp.header("Content-Type").orEmpty()
                            val mediaType = resp.body?.contentType()
                            val charset: Charset = runCatching {
                                mediaType?.charset(StandardCharsets.UTF_8)
                            }.getOrNull() ?: StandardCharsets.UTF_8

                            val (rawBytes, byteTruncated) = readBoundedBytes(
                                resp.body?.byteStream(),
                                MAX_FETCH_BYTES,
                            )
                            FetchHopOutcome.Final(
                                statusCode = code,
                                contentType = contentType,
                                rawBytes = rawBytes,
                                charset = charset,
                                byteTruncated = byteTruncated,
                            )
                        }
                    }
                } catch (e: McpError) {
                    throw e
                } catch (e: Exception) {
                    throw McpError(-32603, "Fetch failed for $currentUrl: ${e.message ?: e::class.simpleName}")
                }
            }

            when (hopOutcome) {
                is FetchHopOutcome.Redirect -> {
                    hops++
                    if (hops > MAX_REDIRECT_HOPS) {
                        throw McpError(-32603, "Exceeded maximum redirects ($MAX_REDIRECT_HOPS)")
                    }
                    currentUrl = hopOutcome.nextUrl
                }
                is FetchHopOutcome.Final -> {
                    val isBinary = isLikelyBinary(hopOutcome.contentType, hopOutcome.rawBytes)
                    if (isBinary) {
                        return JSONObject().apply {
                            put("url", rawUrl)
                            put("finalUrl", currentUrl.toString())
                            put("status", hopOutcome.statusCode)
                            put("contentType", hopOutcome.contentType)
                            put("bytesRead", hopOutcome.rawBytes.size)
                            put("binary", true)
                            put("truncated", hopOutcome.byteTruncated)
                            put("body", "[Binary response (${hopOutcome.contentType.ifEmpty { "application/octet-stream" }}, ${hopOutcome.rawBytes.size} bytes)]")
                        }
                    }

                    val decoded = String(hopOutcome.rawBytes, hopOutcome.charset)
                    val isHtml = hopOutcome.contentType.contains("text/html", ignoreCase = true) ||
                        hopOutcome.contentType.contains("application/xhtml+xml", ignoreCase = true)
                    val processed = if (stripHtml && isHtml) htmlToReadableText(decoded) else decoded
                    val charTruncated = processed.length > maxChars
                    val finalBody = if (charTruncated) processed.take(maxChars) else processed

                    return JSONObject().apply {
                        put("url", rawUrl)
                        put("finalUrl", currentUrl.toString())
                        put("status", hopOutcome.statusCode)
                        put("contentType", hopOutcome.contentType)
                        put("bytesRead", hopOutcome.rawBytes.size)
                        put("truncated", hopOutcome.byteTruncated || charTruncated)
                        put("body", finalBody)
                    }
                }
            }
        }
    }

    private sealed interface FetchHopOutcome {
        data class Redirect(val nextUrl: okhttp3.HttpUrl) : FetchHopOutcome
        data class Final(
            val statusCode: Int,
            val contentType: String,
            val rawBytes: ByteArray,
            val charset: Charset,
            val byteTruncated: Boolean,
        ) : FetchHopOutcome
    }

    private fun signingKeyId(secret: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(secret)
            .take(8)
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val REQUEST_EGRESS_GRANT = "request_egress_grant"
        const val GET_EGRESS_SIGNING_SECRET = "get_egress_signing_secret"
        const val WEB_FETCH = "web_fetch"
        const val WEB_FETCH_SANDBOX_ID = "web-fetch"

        /** A single-use grant must be consumed promptly; bounds replay of a captured decision. */
        private const val ONCE_TTL_MS = 120_000L

        /** A session grant lives for the sandbox lifetime, bounded so a long-lived sandbox re-asks. */
        private const val SESSION_TTL_MS = 8 * 60 * 60_000L

        private const val DEFAULT_FETCH_MAX_CHARS = 16_000
        private const val MAX_FETCH_BYTES = 512 * 1024
        private const val MAX_REDIRECT_HOPS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        private fun defaultFetchClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        internal fun readBoundedBytes(stream: java.io.InputStream?, maxBytes: Int): Pair<ByteArray, Boolean> {
            if (stream == null) return ByteArray(0) to false
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            var truncated = false
            while (true) {
                val remaining = maxBytes - total
                if (remaining <= 0) {
                    if (stream.read() >= 0) truncated = true
                    break
                }
                val n = stream.read(buf, 0, minOf(buf.size, remaining))
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
            }
            return out.toByteArray() to truncated
        }

        private fun isLikelyBinary(contentType: String, bytes: ByteArray): Boolean {
            val ct = contentType.lowercase(Locale.ROOT)
            if (ct.startsWith("image/") || ct.startsWith("audio/") || ct.startsWith("video/") ||
                ct.contains("application/octet-stream") || ct.contains("application/pdf") ||
                ct.contains("application/zip") || ct.contains("application/gzip")
            ) {
                return true
            }
            val sampleLen = minOf(bytes.size, 1024)
            var nulCount = 0
            for (i in 0 until sampleLen) {
                if (bytes[i].toInt() == 0) nulCount++
            }
            return nulCount > 0
        }

        internal fun htmlToReadableText(html: String): String {
            var s = html
            // Drop script/style/noscript/svg/head blocks first.
            s = Regex("(?is)<(script|style|noscript|svg|template)\\b[^>]*>.*?</\\1>").replace(s, " ")
            s = Regex("(?is)<!--.*?-->").replace(s, " ")
            // Preserve structural line breaks around block elements.
            s = Regex("(?i)<\\s*(br|hr)\\s*/?>").replace(s, "\n")
            s = Regex("(?i)</?\\s*(p|div|section|article|header|footer|main|aside|nav|h[1-6]|li|tr|pre|blockquote|table|ul|ol)\\b[^>]*>").replace(s, "\n")
            // Strip remaining tags.
            s = Regex("(?s)<[^>]+>").replace(s, " ")
            // Decode common HTML entities.
            s = s.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
            // Collapse runs of horizontal whitespace and excessive blank lines.
            s = Regex("[ \\t\\x0B\\f\\r]+").replace(s, " ")
            s = Regex(" *\\n *").replace(s, "\n")
            s = Regex("\\n{3,}").replace(s, "\n\n")
            return s.trim()
        }
    }
}
