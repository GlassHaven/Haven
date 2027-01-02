package sh.haven.core.security

import android.content.Context
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Immutable `ssh-ed25519` host key used by Haven's built-in SFTP server (#1014).
 *
 * Pure JVM representation so the SFTP server and unit tests do not depend on
 * Android `Context` or Android Keystore directly.
 */
class SftpServerHostKey private constructor(
    private val seed: ByteArray,
    val publicKeyRaw: ByteArray,
    val publicKeyBlob: ByteArray,
    val publicKeyOpenSsh: String,
    val fingerprintSha256: String,
) {
    fun copySeed(): ByteArray = seed.copyOf()

    /** Signs [data] using raw Ed25519 (RFC 8709 `ssh-ed25519` 64-byte signature). */
    fun signRaw(data: ByteArray): ByteArray {
        val priv = Ed25519PrivateKeyParameters(seed, 0)
        val signer = Ed25519Signer()
        signer.init(true, priv)
        signer.update(data, 0, data.size)
        return signer.generateSignature()
    }

    /** Returns the full SSH signature blob `string("ssh-ed25519") || string(sig64)`. */
    fun signSshBlob(data: ByteArray): ByteArray {
        val sig = signRaw(data)
        val out = ByteArrayOutputStream(4 + 11 + 4 + sig.size)
        writeSshBytes(out, KEY_TYPE_BYTES)
        writeSshBytes(out, sig)
        return out.toByteArray()
    }

    companion object {
        const val KEY_TYPE = "ssh-ed25519"
        private const val SEED_BYTES = 32
        private val KEY_TYPE_BYTES = KEY_TYPE.toByteArray(Charsets.US_ASCII)

        fun generate(random: SecureRandom = SecureRandom()): SftpServerHostKey {
            val seed = ByteArray(SEED_BYTES).also { random.nextBytes(it) }
            return fromSeed(seed)
        }

        fun fromSeed(seed: ByteArray): SftpServerHostKey {
            require(seed.size == SEED_BYTES) { "Ed25519 seed must be $SEED_BYTES bytes (got ${seed.size})" }
            val seedCopy = seed.copyOf()
            val priv = Ed25519PrivateKeyParameters(seedCopy, 0)
            val pubRaw = priv.generatePublicKey().encoded
            val blobOut = ByteArrayOutputStream(4 + KEY_TYPE_BYTES.size + 4 + pubRaw.size)
            writeSshBytes(blobOut, KEY_TYPE_BYTES)
            writeSshBytes(blobOut, pubRaw)
            val pubBlob = blobOut.toByteArray()
            val pubB64 = Base64.getEncoder().encodeToString(pubBlob)
            val sha256 = MessageDigest.getInstance("SHA-256").digest(pubBlob)
            val fp = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(sha256)
            return SftpServerHostKey(
                seed = seedCopy,
                publicKeyRaw = pubRaw,
                publicKeyBlob = pubBlob,
                publicKeyOpenSsh = "$KEY_TYPE $pubB64",
                fingerprintSha256 = fp,
            )
        }

        private fun writeSshBytes(out: ByteArrayOutputStream, bytes: ByteArray) {
            val len = bytes.size
            out.write((len ushr 24) and 0xFF)
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(bytes)
        }
    }
}

/**
 * Device-bound persistent store for Haven's built-in SFTP server `ssh-ed25519`
 * host key (#1014).
 *
 * The 32-byte Ed25519 seed is encrypted with Tink AES-256-GCM under a dedicated
 * Android Keystore master key ([MASTER_KEY_URI]) so SSHFS and SFTP clients see a
 * stable host key fingerprint across app restarts and device reboots while keeping
 * key material encrypted at rest.
 */
object SftpServerHostKeyStore {

    private const val KEYSET_NAME = "haven_sftp_server_host_keyset"
    private const val PREFERENCE_FILE = "haven_sftp_server_host_keyset_prefs"
    private const val MASTER_KEY_URI = "android-keystore://haven_sftp_server_host_key_master"
    private const val FILE_NAME = "sftp-server-host-key.enc"
    private val ASSOCIATED_DATA = "haven-sftp-server-host-key-v1".toByteArray(Charsets.US_ASCII)
    private const val SEED_BYTES = 32

    @Volatile
    private var aead: Aead? = null

    private fun getAead(context: Context): Aead {
        aead?.let { return it }
        synchronized(this) {
            aead?.let { return it }
            AeadConfig.register()
            val keysetHandle = AndroidKeysetManager.Builder()
                .withSharedPref(context.applicationContext, KEYSET_NAME, PREFERENCE_FILE)
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .withMasterKeyUri(MASTER_KEY_URI)
                .build()
                .keysetHandle
            return keysetHandle.getPrimitive(Aead::class.java).also { aead = it }
        }
    }

    private fun file(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    /** Loads the persisted `ssh-ed25519` host key, generating and storing one on first use. */
    fun getOrCreateHostKey(context: Context): SftpServerHostKey = synchronized(this) {
        val f = file(context)
        if (f.exists()) {
            try {
                val seed = getAead(context).decrypt(f.readBytes(), ASSOCIATED_DATA)
                if (seed.size == SEED_BYTES) {
                    return@synchronized SftpServerHostKey.fromSeed(seed)
                }
            } catch (_: Exception) {
                // Keystore master reset (e.g. cross-key channel migration) — fall through to regenerate.
            }
        }
        generateAndPersistLocked(context)
    }

    /** Explicitly rotates the SFTP server host key and returns the new key. */
    fun rotateHostKey(context: Context): SftpServerHostKey = synchronized(this) {
        generateAndPersistLocked(context)
    }

    private fun generateAndPersistLocked(context: Context): SftpServerHostKey {
        val hostKey = SftpServerHostKey.generate()
        val encrypted = getAead(context).encrypt(hostKey.copySeed(), ASSOCIATED_DATA)
        file(context).writeBytes(encrypted)
        return hostKey
    }
}

/**
 * Device-bound Tink AES-256-GCM encrypted blob store for Haven's saved SFTP share
 * profiles (#1014 Stage 2).
 *
 * Encrypts authorized client public keys, SAF folder grants, and trusted Wi-Fi network
 * identifiers at rest in `filesDir/sftp-share-profiles.enc` under a dedicated Android
 * Keystore master key ([MASTER_KEY_URI]).
 */
object SftpServerProfileBlobStore {

    private const val KEYSET_NAME = "haven_sftp_share_profiles_keyset"
    private const val PREFERENCE_FILE = "haven_sftp_share_profiles_keyset_prefs"
    private const val MASTER_KEY_URI = "android-keystore://haven_sftp_share_profiles_master"
    private const val FILE_NAME = "sftp-share-profiles.enc"
    private val ASSOCIATED_DATA = "haven-sftp-share-profiles-v1".toByteArray(Charsets.US_ASCII)

    @Volatile
    private var aead: Aead? = null

    private fun getAead(context: Context): Aead {
        aead?.let { return it }
        synchronized(this) {
            aead?.let { return it }
            AeadConfig.register()
            val keysetHandle = AndroidKeysetManager.Builder()
                .withSharedPref(context.applicationContext, KEYSET_NAME, PREFERENCE_FILE)
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .withMasterKeyUri(MASTER_KEY_URI)
                .build()
                .keysetHandle
            return keysetHandle.getPrimitive(Aead::class.java).also { aead = it }
        }
    }

    private fun file(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    fun readEncryptedJson(context: Context): String? = synchronized(this) {
        val f = file(context)
        if (!f.exists()) return null
        return try {
            val plain = getAead(context).decrypt(f.readBytes(), ASSOCIATED_DATA)
            String(plain, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    fun writeEncryptedJson(context: Context, json: String) = synchronized(this) {
        val enc = getAead(context).encrypt(json.toByteArray(Charsets.UTF_8), ASSOCIATED_DATA)
        val tmp = File(context.applicationContext.filesDir, "$FILE_NAME.tmp")
        tmp.writeBytes(enc)
        if (!tmp.renameTo(file(context))) {
            file(context).writeBytes(enc)
            tmp.delete()
        }
    }
}
