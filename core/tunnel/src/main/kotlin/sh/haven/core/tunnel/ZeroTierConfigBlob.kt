package sh.haven.core.tunnel

import org.json.JSONException
import org.json.JSONObject
import java.io.InputStream
import java.util.Base64

/** Encrypted by TunnelConfigRepository. A Planet supplies roots, not membership or a node identity. */
class ZeroTierConfigBlob private constructor(val networkId: String, val planetBytes: ByteArray) {
    // Network IDs are unsigned on the wire; JNI passes their exact 64 bits as a jlong.
    fun networkIdLong(): Long = java.lang.Long.parseUnsignedLong(networkId, 16)

    fun encode(): ByteArray = JSONObject()
        .put("version", 1)
        .put("networkId", networkId)
        .put("planetBase64", Base64.getEncoder().encodeToString(planetBytes))
        .toString().toByteArray()

    companion object {
        const val MAX_PLANET_BYTES = 4096 // libzt ZTS_STORE_DATA_LEN, not the larger World buffer
        private const val MAX_BASE64 = ((MAX_PLANET_BYTES + 2) / 3) * 4
        private val networkPattern = Regex("[0-9a-fA-F]{16}")

        fun validNetworkId(value: String): Boolean = networkPattern.matches(value) && value.any { it != '0' }

        /** Bound provider reads even when OpenDocument supplies no length (or an incorrect one). */
        fun readPlanet(input: InputStream): ByteArray? {
            val data = ByteArray(MAX_PLANET_BYTES + 1)
            var size = 0
            while (size < data.size) {
                val count = input.read(data, size, data.size - size)
                if (count < 0) break
                size += count
            }
            return if (validPlanet(data, size)) data.copyOf(size) else null
        }

        // Reject text, Moons, truncated records and embedded private keys before storing
        // anything. The actual SDK World parser runs again before installing the roots.
        private fun validPlanet(data: ByteArray, size: Int): Boolean {
            // type, world ID, timestamp, update public key, signature, root count
            var pos = 1 + 8 + 8 + 64 + 96
            if (size !in (pos + 1)..MAX_PLANET_BYTES || data[0].toInt() != 1) return false
            if ((1..8).all { data[it].toInt() == 0 }) return false
            val roots = data[pos++].toInt()
            if (roots !in 1..4) return false
            var hasEndpoint = false
            repeat(roots) {
                // Public identity: address[5], type, key[64], zero private-key length.
                if (pos + 72 > size || data[pos + 5].toInt() != 0 || data[pos + 70].toInt() != 0) return false
                pos += 71
                val endpoints = data[pos++].toInt()
                if (endpoints !in 0..32) return false
                repeat(endpoints) {
                    if (pos >= size) return false
                    pos += when (data[pos].toInt()) {
                        4 -> 1 + 4 + 2
                        6 -> 1 + 16 + 2
                        else -> return false
                    }
                    if (pos > size || (data[pos - 2].toInt() == 0 && data[pos - 1].toInt() == 0)) return false
                    hasEndpoint = true
                }
            }
            return hasEndpoint && pos == size
        }

        fun create(networkId: String, planetBytes: ByteArray): ZeroTierConfigBlob? {
            val id = networkId.trim()
            if (!validNetworkId(id) || !validPlanet(planetBytes, planetBytes.size)) return null
            return ZeroTierConfigBlob(id.lowercase(), planetBytes)
        }

        fun fromBase64(networkId: String, encoded: String): ZeroTierConfigBlob? {
            if (encoded.length !in 1..MAX_BASE64) return null
            val bytes = try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return create(networkId, bytes)
        }

        fun parse(bytes: ByteArray): ZeroTierConfigBlob? = try {
            val obj = JSONObject(String(bytes, Charsets.UTF_8))
            if (obj.opt("version") != 1) null else fromBase64(obj.getString("networkId"), obj.getString("planetBase64"))
        } catch (_: JSONException) {
            null
        }
    }
}
