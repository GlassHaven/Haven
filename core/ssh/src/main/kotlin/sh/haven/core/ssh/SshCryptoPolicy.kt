package sh.haven.core.ssh

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.firstOrNull
import sh.haven.core.data.preferences.UserPreferencesRepository

/**
 * Opt-in strict SSH cryptographic directives carried inside `sshOptions`
 * (zero Room DB schema changes; mirrors [LegacyHostKeyFallback] and
 * [SshEngine]):
 *
 * - `HavenRefuseRsa yes|no`: removes all RSA algorithms (`*rsa*`) from
 *   `server_host_key`, `PubkeyAcceptedAlgorithms`, and `CASignatureAlgorithms`,
 *   and disables [LegacyHostKeyFallback].
 * - `HavenRequirePqKex yes|no`: restricts SSH key exchange (`kex`) to
 *   post-quantum hybrid algorithms (`mlkem768x25519-sha256`,
 *   `sntrup761x25519-sha512@openssh.com`).
 */
object SshCryptoPolicy {

    const val DIRECTIVE_REFUSE_RSA = "HavenRefuseRsa"
    const val DIRECTIVE_REQUIRE_PQ_KEX = "HavenRequirePqKex"

    private val REFUSE_RSA_KEYS = setOf("havenrefusersa", "haven_refuse_rsa")
    private val REQUIRE_PQ_KEYS = setOf("havenrequirepqkex", "haven_require_pq_kex")
    private val TRUTHY = setOf("yes", "true", "on", "1")
    private val FALSY = setOf("no", "false", "off", "0")

    const val PQ_KEX_ALGORITHMS = "mlkem768x25519-sha256,sntrup761x25519-sha512@openssh.com"

    /** Explicit per-profile value, or null when the profile defers to global default. */
    fun explicitRefuseRsa(options: Map<String, String>): Boolean? =
        parseFlag(options, REFUSE_RSA_KEYS)

    /** Explicit per-profile value, or null when the profile defers to global default. */
    fun explicitRequirePqKex(options: Map<String, String>): Boolean? =
        parseFlag(options, REQUIRE_PQ_KEYS)

    fun isRefuseRsa(options: Map<String, String>, globalDefault: Boolean = false): Boolean =
        explicitRefuseRsa(options) ?: globalDefault

    fun isRequirePqKex(options: Map<String, String>, globalDefault: Boolean = false): Boolean =
        explicitRequirePqKex(options) ?: globalDefault

    fun isRefuseRsaFromText(sshOptions: String?, globalDefault: Boolean = false): Boolean =
        isRefuseRsa(ConnectionConfig.parseSshOptions(sshOptions), globalDefault)

    fun isRequirePqKexFromText(sshOptions: String?, globalDefault: Boolean = false): Boolean =
        isRequirePqKex(ConnectionConfig.parseSshOptions(sshOptions), globalDefault)

    /**
     * Merges global Settings defaults into [options] without overwriting an
     * explicit per-profile `HavenRefuseRsa` / `HavenRequirePqKex` directive.
     */
    fun withGlobalDefaults(
        options: Map<String, String>,
        globalRefuseRsa: Boolean,
        globalRequirePqKex: Boolean,
    ): Map<String, String> {
        if (!globalRefuseRsa && !globalRequirePqKex) return options
        val merged = LinkedHashMap(options)
        if (globalRefuseRsa && explicitRefuseRsa(merged) == null) {
            merged[DIRECTIVE_REFUSE_RSA] = "yes"
        }
        if (globalRequirePqKex && explicitRequirePqKex(merged) == null) {
            merged[DIRECTIVE_REQUIRE_PQ_KEX] = "yes"
        }
        return merged
    }

    /**
     * Parses [rawOptions] and merges global Settings defaults (`sshRefuseRsa`,
     * `sshRequirePqKex`) from [preferencesRepository], preserving any explicit
     * per-profile `HavenRefuseRsa` / `HavenRequirePqKex` directives.
     */
    suspend fun effectiveOptions(
        rawOptions: String?,
        preferencesRepository: UserPreferencesRepository?,
    ): Map<String, String> {
        val parsed = ConnectionConfig.parseSshOptions(rawOptions)
        if (preferencesRepository == null) return parsed
        val globalRefuseRsa = try {
            preferencesRepository.sshRefuseRsa.firstOrNull() ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        val globalRequirePq = try {
            preferencesRepository.sshRequirePqKex.firstOrNull() ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        return withGlobalDefaults(
            options = parsed,
            globalRefuseRsa = globalRefuseRsa,
            globalRequirePqKex = globalRequirePq,
        )
    }

    fun setRefuseRsaInOptions(options: String, enabled: Boolean): String =
        setDirectiveInOptions(options, REFUSE_RSA_KEYS, DIRECTIVE_REFUSE_RSA, enabled)

    fun setRequirePqKexInOptions(options: String, enabled: Boolean): String =
        setDirectiveInOptions(options, REQUIRE_PQ_KEYS, DIRECTIVE_REQUIRE_PQ_KEX, enabled)

    /** Remove any algorithm token mentioning RSA (case-insensitive). */
    fun stripRsaAlgorithms(csv: String): String =
        csv.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.lowercase().contains("rsa") }
            .joinToString(",")

    /**
     * Enforces [DIRECTIVE_REQUIRE_PQ_KEX] and [DIRECTIVE_REFUSE_RSA] on a
     * JSch [SshOptionsApplier.Target]. Called after standard OpenSSH directives
     * so explicit strict policy wins and cannot silently retain RSA or
     * classical KEX fallbacks.
     */
    fun applyToTarget(target: SshOptionsApplier.Target, options: Map<String, String>) {
        if (isRequirePqKex(options)) {
            val currentKex = target.getConfig("kex").orEmpty()
            val pqOnly = currentKex.split(',')
                .map { it.trim() }
                .filter { SshNegotiatedCrypto.isPostQuantumKexName(it) }
            target.setConfig(
                "kex",
                if (pqOnly.isNotEmpty()) pqOnly.joinToString(",") else PQ_KEX_ALGORITHMS,
            )
        }
        if (isRefuseRsa(options)) {
            for (key in listOf("server_host_key", "PubkeyAcceptedAlgorithms", "CASignatureAlgorithms")) {
                val cur = target.getConfig(key).orEmpty()
                if (cur.isNotEmpty()) {
                    val filtered = stripRsaAlgorithms(cur)
                    if (filtered.isNotEmpty()) {
                        target.setConfig(key, filtered)
                    }
                }
            }
        }
    }

    private fun parseFlag(options: Map<String, String>, keys: Set<String>): Boolean? {
        val raw = options.entries
            .lastOrNull { (k, _) -> k.trim().lowercase() in keys }
            ?.value
            ?.trim()
            ?.lowercase()
            ?: return null
        return when (raw) {
            in TRUTHY -> true
            in FALSY -> false
            else -> null
        }
    }

    private fun setDirectiveInOptions(
        options: String,
        matchKeys: Set<String>,
        canonicalKey: String,
        enabled: Boolean,
    ): String {
        val kept = options.lines().filterNot { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("#")) return@filterNot false
            val sep = trimmed.indexOfFirst { it == ' ' || it == '\t' || it == '=' }
            if (sep <= 0) return@filterNot false
            trimmed.substring(0, sep).trim().lowercase() in matchKeys
        }
        val base = kept.joinToString("\n").trim('\n')
        return when {
            !enabled -> base
            base.isBlank() -> "$canonicalKey yes"
            else -> "$base\n$canonicalKey yes"
        }
    }
}
