package sh.haven.core.ssh.server

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.security.SftpServerProfileBlobStore
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Base64
import java.util.UUID

enum class SftpShareSourceKind {
    SAF_TREE,
    LOCAL_DIRECTORY,
    SHARED_STORAGE,
}

data class SftpWifiNetworkSnapshot(
    val addresses: List<InetAddress> = emptyList(),
    val gatewayAddresses: List<InetAddress> = emptyList(),
    val ssid: String? = null,
)

enum class TrustedWifiMatchResult {
    MATCHED,
    NO_WIFI,
    UNTRUSTED_NETWORK,
    AWAITING_CONFIRMATION_SSID_REDACTED,
}

/**
 * Saved SFTP sharing profile that survives app restarts and device reboots (#1014 Stage 2).
 *
 * Security & privacy invariants:
 * - Client public-key authentication is always mandatory (`authorizedKeys` non-empty).
 * - Network matchers (`trustedSubnetsCidr`, `trustedGatewayAddresses`, `trustedSsids`) act as
 *   transport-activation filters on non-VPN Wi-Fi interfaces, never bypassing SSH public-key auth.
 * - If a profile specifies only `trustedSsids` (no CIDR or gateway filter) and Android redacts the
 *   Wi-Fi SSID (`null` / `<unknown ssid>`), [evaluateTrustedWifi] returns
 *   [TrustedWifiMatchResult.AWAITING_CONFIRMATION_SSID_REDACTED] rather than silently opening the
 *   listener on an unidentified network.
 * - When the user deliberately stops an auto-started profile, [pausedByUser] latches `true` so
 *   Wi-Fi reconnects do not restart the server until the user explicitly resumes the profile.
 */
data class SftpShareProfile(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val sourceKind: SftpShareSourceKind,
    val target: String,
    val folderLabel: String = label,
    val port: Int = SftpShareManager.DEFAULT_PORT,
    val username: String = SftpShareManager.DEFAULT_USERNAME,
    val readOnly: Boolean = true,
    val authorizedKeys: List<SftpAuthorizedClientKey>,
    val autoStartOnTrustedWifi: Boolean = false,
    val trustedSubnetsCidr: List<String> = emptyList(),
    val trustedGatewayAddresses: List<String> = emptyList(),
    val trustedSsids: List<String> = emptyList(),
    val resumeAfterBoot: Boolean = false,
    val pausedByUser: Boolean = false,
) {
    init {
        require(id.isNotBlank()) { "Profile id must not be blank" }
        require(label.isNotBlank()) { "Profile label must not be blank" }
        require(port == 0 || port in SftpShareManager.MIN_UNPRIVILEGED_PORT..SftpShareManager.MAX_PORT) {
            "Port must be between ${SftpShareManager.MIN_UNPRIVILEGED_PORT} and ${SftpShareManager.MAX_PORT} (got $port)"
        }
        val cleanUser = username.trim()
        require(cleanUser.isNotEmpty() && cleanUser.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }) {
            "Username must contain only letters, digits, '.', '_', or '-'"
        }
        require(authorizedKeys.isNotEmpty()) {
            "Profile must authorize at least one client SSH public key"
        }
        for (cidr in trustedSubnetsCidr) {
            CidrSubnetMatcher.validate(cidr)
        }
    }

    /**
     * Evaluates whether [wifi] satisfies this profile's trusted Wi-Fi criteria.
     *
     * When all three filter lists (`trustedSubnetsCidr`, `trustedGatewayAddresses`, `trustedSsids`)
     * are empty and [autoStartOnTrustedWifi] is enabled, any active non-VPN Wi-Fi transport matches.
     * When one or more filter lists are non-empty, EVERY configured non-empty category must match
     * — except when `trustedSsids` is configured alongside a matching CIDR or gateway and Android
     * redacted the SSID (`wifi.ssid == null`), in which case the verified non-location CIDR/gateway
     * match satisfies identification without requiring `ACCESS_FINE_LOCATION`.
     */
    fun evaluateTrustedWifi(wifi: SftpWifiNetworkSnapshot): TrustedWifiMatchResult {
        if (wifi.addresses.isEmpty()) return TrustedWifiMatchResult.NO_WIFI

        val hasSubnetRule = trustedSubnetsCidr.isNotEmpty()
        val hasGatewayRule = trustedGatewayAddresses.isNotEmpty()
        val hasSsidRule = trustedSsids.isNotEmpty()

        if (!hasSubnetRule && !hasGatewayRule && !hasSsidRule) {
            return TrustedWifiMatchResult.MATCHED
        }

        if (hasSubnetRule) {
            val subnetMatched = wifi.addresses.any { addr ->
                trustedSubnetsCidr.any { cidr -> CidrSubnetMatcher.matches(cidr, addr) }
            }
            if (!subnetMatched) return TrustedWifiMatchResult.UNTRUSTED_NETWORK
        }

        if (hasGatewayRule) {
            val gwStrings = wifi.gatewayAddresses
                .map { it.hostAddress.orEmpty().substringBefore('%') }
                .toSet()
            val normalizedTargets = trustedGatewayAddresses
                .mapNotNull { raw ->
                    runCatching { InetAddress.getByName(raw.trim()).hostAddress.orEmpty().substringBefore('%') }.getOrNull()
                }
            if (normalizedTargets.none { it in gwStrings }) {
                return TrustedWifiMatchResult.UNTRUSTED_NETWORK
            }
        }

        if (hasSsidRule) {
            val cleanSsid = wifi.ssid?.trim()?.takeIf { it.isNotEmpty() && !it.equals("<unknown ssid>", ignoreCase = true) }
            if (cleanSsid == null) {
                return if (hasSubnetRule || hasGatewayRule) {
                    // Non-location subnet/gateway filter already matched; allow headless reconnect without FINE_LOCATION.
                    TrustedWifiMatchResult.MATCHED
                } else {
                    TrustedWifiMatchResult.AWAITING_CONFIRMATION_SSID_REDACTED
                }
            }
            val ssidMatched = trustedSsids.any { it.trim().equals(cleanSsid, ignoreCase = false) }
            if (!ssidMatched) return TrustedWifiMatchResult.UNTRUSTED_NETWORK
        }

        return TrustedWifiMatchResult.MATCHED
    }
}

fun SftpAuthorizedClientKey.toOpenSshLine(): String {
    val b64 = Base64.getEncoder().encodeToString(publicKeyBlob)
    return if (comment.isBlank()) "$keyType $b64" else "$keyType $b64 ${comment.trim()}"
}

/** Pure-Kotlin IPv4 (`/0..32`) and IPv6 (`/0..128`) CIDR matcher for trusted Wi-Fi subnet rules. */
object CidrSubnetMatcher {

    data class ParsedCidr(
        val networkBytes: ByteArray,
        val prefixLength: Int,
    )

    fun parse(cidr: String): ParsedCidr {
        val trimmed = cidr.trim()
        val slash = trimmed.indexOf('/')
        require(slash > 0 && slash < trimmed.length - 1) {
            "Invalid CIDR '$cidr' (expected <ip>/<prefix>)"
        }
        val ipPart = trimmed.substring(0, slash).trim()
        val prefixPart = trimmed.substring(slash + 1).trim()
        require(!ipPart.any { it.isLetter() && it !in 'a'..'f' && it !in 'A'..'F' } || ':' in ipPart) {
            "CIDR network '$ipPart' must be a numeric IP literal, not a hostname"
        }
        val addr = InetAddress.getByName(ipPart)
        val bytes = when (addr) {
            is Inet4Address -> addr.address
            is Inet6Address -> addr.address
            else -> throw IllegalArgumentException("Unsupported IP address in CIDR '$cidr'")
        }
        val maxPrefix = bytes.size * 8
        val prefix = prefixPart.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid CIDR prefix length in '$cidr'")
        require(prefix in 0..maxPrefix) {
            "CIDR prefix length $prefix out of range 0..$maxPrefix for '$cidr'"
        }
        return ParsedCidr(bytes, prefix)
    }

    fun validate(cidr: String) {
        parse(cidr)
    }

    fun matches(cidr: String, candidate: InetAddress): Boolean {
        val parsed = runCatching { parse(cidr) }.getOrNull() ?: return false
        val candBytes = candidate.address
        if (candBytes.size != parsed.networkBytes.size) return false
        val fullBytes = parsed.prefixLength / 8
        val remBits = parsed.prefixLength % 8
        for (i in 0 until fullBytes) {
            if (candBytes[i] != parsed.networkBytes[i]) return false
        }
        if (remBits > 0) {
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            if ((candBytes[fullBytes].toInt() and mask) != (parsed.networkBytes[fullBytes].toInt() and mask)) {
                return false
            }
        }
        return true
    }
}

object SftpShareProfileJsonCodec {

    fun encodeAll(profiles: List<SftpShareProfile>): String {
        val arr = JSONArray()
        for (p in profiles) {
            val keysArr = JSONArray()
            for (k in p.authorizedKeys) {
                keysArr.put(
                    JSONObject()
                        .put("publicKey", k.toOpenSshLine())
                        .put("allowWrite", k.allowWrite),
                )
            }
            val obj = JSONObject()
                .put("id", p.id)
                .put("label", p.label)
                .put("sourceKind", p.sourceKind.name)
                .put("target", p.target)
                .put("folderLabel", p.folderLabel)
                .put("port", p.port)
                .put("username", p.username)
                .put("readOnly", p.readOnly)
                .put("authorizedKeys", keysArr)
                .put("autoStartOnTrustedWifi", p.autoStartOnTrustedWifi)
                .put("trustedSubnetsCidr", JSONArray(p.trustedSubnetsCidr))
                .put("trustedGatewayAddresses", JSONArray(p.trustedGatewayAddresses))
                .put("trustedSsids", JSONArray(p.trustedSsids))
                .put("resumeAfterBoot", p.resumeAfterBoot)
                .put("pausedByUser", p.pausedByUser)
            arr.put(obj)
        }
        return JSONObject()
            .put("version", 1)
            .put("profiles", arr)
            .toString()
    }

    fun decodeAll(json: String): List<SftpShareProfile> {
        if (json.isBlank()) return emptyList()
        val root = JSONObject(json)
        val arr = root.optJSONArray("profiles") ?: return emptyList()
        val out = mutableListOf<SftpShareProfile>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            try {
                val keysJson = obj.optJSONArray("authorizedKeys") ?: JSONArray()
                val keys = mutableListOf<SftpAuthorizedClientKey>()
                for (kIdx in 0 until keysJson.length()) {
                    val kObj = keysJson.optJSONObject(kIdx) ?: continue
                    val pubLine = kObj.optString("publicKey", "").trim()
                    if (pubLine.isNotEmpty()) {
                        keys += SftpAuthorizedClientKey.parse(
                            line = pubLine,
                            allowWrite = kObj.optBoolean("allowWrite", true),
                        )
                    }
                }
                if (keys.isEmpty()) continue
                val sourceKind = SftpShareSourceKind.valueOf(obj.getString("sourceKind"))
                val label = obj.getString("label")
                out += SftpShareProfile(
                    id = obj.getString("id"),
                    label = label,
                    sourceKind = sourceKind,
                    target = obj.getString("target"),
                    folderLabel = obj.optString("folderLabel", label).ifBlank { label },
                    port = obj.optInt("port", SftpShareManager.DEFAULT_PORT),
                    username = obj.optString("username", SftpShareManager.DEFAULT_USERNAME),
                    readOnly = obj.optBoolean("readOnly", true),
                    authorizedKeys = keys,
                    autoStartOnTrustedWifi = obj.optBoolean("autoStartOnTrustedWifi", false),
                    trustedSubnetsCidr = obj.optJSONArray("trustedSubnetsCidr").toStringList(),
                    trustedGatewayAddresses = obj.optJSONArray("trustedGatewayAddresses").toStringList(),
                    trustedSsids = obj.optJSONArray("trustedSsids").toStringList(),
                    resumeAfterBoot = obj.optBoolean("resumeAfterBoot", false),
                    pausedByUser = obj.optBoolean("pausedByUser", false),
                )
            } catch (_: Exception) {
                // Skip malformed entry while preserving remaining profiles
            }
        }
        return out
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until length()) {
            val s = optString(i, "").trim()
            if (s.isNotEmpty()) list += s
        }
        return list
    }
}

interface SftpShareProfileStore {
    fun loadProfiles(): List<SftpShareProfile>
    fun saveProfiles(profiles: List<SftpShareProfile>)
}

class InMemorySftpShareProfileStore(
    initial: List<SftpShareProfile> = emptyList(),
) : SftpShareProfileStore {
    @Volatile
    private var serialized: String = SftpShareProfileJsonCodec.encodeAll(initial)

    override fun loadProfiles(): List<SftpShareProfile> = SftpShareProfileJsonCodec.decodeAll(serialized)

    override fun saveProfiles(profiles: List<SftpShareProfile>) {
        serialized = SftpShareProfileJsonCodec.encodeAll(profiles)
    }
}

/**
 * Tink AES-256-GCM encrypted persistence for [SftpShareProfile] configurations (#1014 Stage 2).
 *
 * Delegates Keystore-backed AEAD file encryption to [SftpServerProfileBlobStore] (`:core:security`).
 */
class TinkSftpShareProfileStore(
    private val context: Context,
) : SftpShareProfileStore {

    override fun loadProfiles(): List<SftpShareProfile> {
        val json = SftpServerProfileBlobStore.readEncryptedJson(context) ?: return emptyList()
        return SftpShareProfileJsonCodec.decodeAll(json)
    }

    override fun saveProfiles(profiles: List<SftpShareProfile>) {
        val json = SftpShareProfileJsonCodec.encodeAll(profiles)
        SftpServerProfileBlobStore.writeEncryptedJson(context, json)
    }
}
