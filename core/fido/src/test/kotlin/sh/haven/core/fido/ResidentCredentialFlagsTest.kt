package sh.haven.core.fido

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

/** An imported resident key must keep its verify-required setting, or the server rejects its signatures. */
class ResidentCredentialFlagsTest {

    @Test
    fun `credProtect level 3 imports as verify-required`() = assertEquals(0x05.toByte(), importedFlags(credProtect = 3))

    @Test
    fun `credProtect level 1 imports as touch only`() = assertEquals(0x01.toByte(), importedFlags(credProtect = 1))

    @Test
    fun `missing credProtect imports as touch only`() = assertEquals(0x01.toByte(), importedFlags(credProtect = null))

    private fun importedFlags(credProtect: Int?): Byte {
        val cbor = ByteArrayOutputStream().apply {
            write(if (credProtect == null) 0xA2 else 0xA3)
            write(byteArrayOf(0x07, 0xA1.toByte(), 0x62, 'i'.code.toByte(), 'd'.code.toByte(), 0x41, 0x09)) // 7: {"id": h'09'}
            write(byteArrayOf(0x08, 0xA4.toByte(), 0x01, 0x01, 0x03, 0x27, 0x20, 0x06, 0x21, 0x58, 0x20)) // 8: OKP, EdDSA, x(32)
            write(ByteArray(32))
            credProtect?.let { write(byteArrayOf(0x0A, it.toByte())) }
        }.toByteArray()
        return SkKeyParser.buildFromCtapCredential(Ctap2Cbor.decodeEnumerateCredentialsResponse(cbor), "ssh:").flags
    }
}
