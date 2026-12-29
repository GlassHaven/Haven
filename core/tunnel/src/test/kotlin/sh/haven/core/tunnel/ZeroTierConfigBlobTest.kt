package sh.haven.core.tunnel

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class ZeroTierConfigBlobTest {
    private val network = "FEDCBA9876543210"
    private val planet = ByteArray(257).apply {
        this[0] = 1 // planet, world ID 1
        this[8] = 1
        this[17] = 0xff.toByte()
        this[177] = 1 // one public root
        this[178] = 1
        this[249] = 1 // one endpoint: 127.0.0.1/9993
        this[250] = 4
        this[251] = 127
        this[254] = 1
        this[255] = 0x27
        this[256] = 9
    }

    @Test fun binaryFileAndUnsignedMembershipSurviveRoundTrip() {
        val bytes = ZeroTierConfigBlob.readPlanet(planet.inputStream())!!
        val blob = ZeroTierConfigBlob.create(network, bytes)!!
        val restored = ZeroTierConfigBlob.parse(blob.encode())!!
        assertEquals("fedcba9876543210", restored.networkId)
        assertEquals(0xfedcba9876543210UL.toLong(), restored.networkIdLong())
        assertArrayEquals(planet, restored.planetBytes)
        assertFalse(blob.toString().contains(Base64.getEncoder().encodeToString(planet)))
    }

    @Test fun idMustBeNonzeroAndExactlySixteenHexDigits() {
        for (bad in listOf("", "0000000000000000", "fffffffffffffff", "${network}0", "+123456789abcdef", "0123456789abcdeg")) {
            assertNull(bad, ZeroTierConfigBlob.create(bad, planet))
        }
    }

    @Test fun rejectMoonsEmptyRootsPrivateKeysTruncationAndTrailingJunk() {
        fun changed(offset: Int, value: Int) = planet.clone().apply { this[offset] = value.toByte() }
        for (bad in listOf(
            byteArrayOf(), "not a planet".toByteArray(), changed(0, 127), changed(8, 0), changed(177, 0),
            changed(248, 64), changed(249, 2), changed(250, 3), planet.copyOf(256), planet + 1.toByte(),
        )) {
            assertNull(ZeroTierConfigBlob.create(network, bad))
            assertNull(ZeroTierConfigBlob.readPlanet(bad.inputStream()))
        }
    }

    @Test fun pickerStopsOneByteBeyondTheLimitWithoutBufferingTheRest() {
        val file = ByteArray(100_000).inputStream()
        assertNull(ZeroTierConfigBlob.readPlanet(file))
        assertEquals(100_000 - 4097, file.available())
    }

    @Test fun malformedBackupIsNotReinterpretedAsAnotherVersion() {
        val obj = JSONObject(String(ZeroTierConfigBlob.create(network, planet)!!.encode()))
        fun parsed() = ZeroTierConfigBlob.parse(obj.toString().toByteArray())
        obj.put("version", 2)
        assertNull(parsed())
        obj.remove("version")
        assertNull(parsed())
        obj.put("version", 1).put("planetBase64", "!" + obj.getString("planetBase64"))
        assertNull(parsed())
        obj.put("planetBase64", "A".repeat(5465))
        assertNull(parsed())
        assertNull(ZeroTierConfigBlob.parse(byteArrayOf(0)))
    }
}
