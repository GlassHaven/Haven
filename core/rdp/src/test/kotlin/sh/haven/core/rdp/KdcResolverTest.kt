package sh.haven.core.rdp

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KdcResolverTest {

    @Test
    fun extractKerberosRealm_handlesUpnExplicitDomainAndDownLevel() {
        assertEquals("corp.example.com", extractKerberosRealm("alice@corp.example.com", ""))
        assertEquals("CORP.LOCAL", extractKerberosRealm("alice", "CORP.LOCAL"))
        assertEquals("CORP.LOCAL", extractKerberosRealm("alice@other.net", "CORP.LOCAL."))
        assertEquals("CORP", extractKerberosRealm("CORP\\alice", ""))
        assertNull(extractKerberosRealm(".\\localuser", ""))
        assertNull(extractKerberosRealm("localuser", ""))
        assertNull(extractKerberosRealm("alice@", ""))
    }

    @Test
    fun normalizeKdcUrl_formatsCommonForms() {
        assertEquals("tcp://dc01.corp.local:88", normalizeKdcUrl("dc01.corp.local"))
        assertEquals("tcp://dc01.corp.local:88", normalizeKdcUrl("  dc01.corp.local.  "))
        assertEquals("tcp://dc01.corp.local:1088", normalizeKdcUrl("dc01.corp.local:1088"))
        assertEquals("tcp://10.0.0.10:88", normalizeKdcUrl("10.0.0.10"))
        assertEquals("tcp://[2001:db8::1]:88", normalizeKdcUrl("2001:db8::1"))
        assertEquals("tcp://[2001:db8::1]:88", normalizeKdcUrl("[2001:db8::1]"))
        assertEquals("tcp://[2001:db8::1]:9088", normalizeKdcUrl("[2001:db8::1]:9088"))
        assertEquals("tcp://dc01.corp.local:88", normalizeKdcUrl("TCP://dc01.corp.local"))
        assertEquals("udp://dc01.corp.local:88", normalizeKdcUrl("udp://dc01.corp.local:88"))
        assertEquals("https://kdc.corp.example/KdcProxy", normalizeKdcUrl("https://kdc.corp.example/KdcProxy"))
        assertNull(normalizeKdcUrl(""))
        assertNull(normalizeKdcUrl("ftp://dc01.corp.local"))
        assertNull(normalizeKdcUrl("dc01.corp.local:99999"))
        assertNull(normalizeKdcUrl("[2001:db8::1"))
    }

    @Test
    fun buildDnsSrvQuery_encodesValidRfc1035SrvPacket() {
        val pkt = buildDnsSrvQuery("_kerberos._tcp.corp.local", transactionId = 0x1234)
        assertEquals(0x12, pkt[0].toInt() and 0xFF)
        assertEquals(0x34, pkt[1].toInt() and 0xFF)
        // Flags: RD=1 (0x0100), QDCOUNT=1
        assertEquals(0x01, pkt[2].toInt() and 0xFF)
        assertEquals(0x00, pkt[3].toInt() and 0xFF)
        assertEquals(1, ((pkt[4].toInt() and 0xFF) shl 8) or (pkt[5].toInt() and 0xFF))
        // Ends with QTYPE=33 (SRV), QCLASS=1 (IN)
        val n = pkt.size
        assertEquals(33, ((pkt[n - 4].toInt() and 0xFF) shl 8) or (pkt[n - 3].toInt() and 0xFF))
        assertEquals(1, ((pkt[n - 2].toInt() and 0xFF) shl 8) or (pkt[n - 1].toInt() and 0xFF))
    }

    @Test
    fun parseDnsSrvResponse_sortsByPriorityAndWeightAndHandlesCompression() {
        val packet = buildSyntheticSrvResponse(
            txId = 0xBEEF,
            qname = "_kerberos._tcp.corp.local",
            answers = listOf(
                // Lower priority (20) should sort after priority 10
                DnsSrvRecord(priority = 20, weight = 100, port = 88, target = "dc-backup.corp.local"),
                // Empty target "." (service unavailable per RFC 2782) must be ignored
                DnsSrvRecord(priority = 0, weight = 100, port = 88, target = "."),
                // Same priority 10: higher weight (80) beats lower weight (20)
                DnsSrvRecord(priority = 10, weight = 20, port = 88, target = "dc02.corp.local"),
                DnsSrvRecord(priority = 10, weight = 80, port = 1088, target = "dc01.corp.local"),
            ),
            compressTargets = true,
        )

        val parsed = parseDnsSrvResponse(packet, expectedTxId = 0xBEEF)
        assertEquals(3, parsed.size)
        assertEquals(DnsSrvRecord(10, 80, 1088, "dc01.corp.local"), parsed[0])
        assertEquals(DnsSrvRecord(10, 20, 88, "dc02.corp.local"), parsed[1])
        assertEquals(DnsSrvRecord(20, 100, 88, "dc-backup.corp.local"), parsed[2])
        assertEquals("tcp://dc01.corp.local:1088", selectBestSrvKdcUrl(parsed))

        // Mismatched txId rejected; null expectedTxId accepted
        assertTrue(parseDnsSrvResponse(packet, expectedTxId = 0x1111).isEmpty())
        assertEquals(3, parseDnsSrvResponse(packet, expectedTxId = null).size)
    }

    @Test
    fun parseDnsSrvResponse_rejectsNxdomainAndCompressionLoops() {
        val nxdomain = buildSyntheticSrvResponse(
            txId = 0x1234,
            qname = "_kerberos._tcp.none.local",
            answers = listOf(DnsSrvRecord(0, 100, 88, "dc01.none.local")),
            rcode = 3,
        )
        assertTrue(parseDnsSrvResponse(nxdomain, expectedTxId = 0x1234).isEmpty())

        // Craft a packet whose SRV target has a self-referential compression pointer
        val out = ByteArrayOutputStream()
        fun u16(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        u16(0x5555) // ID
        u16(0x8180) // QR=1, NOERROR
        u16(0) // QDCOUNT
        u16(1) // ANCOUNT
        u16(0) // NSCOUNT
        u16(0) // ARCOUNT
        out.write(0) // root name
        u16(33) // SRV
        u16(1) // IN
        u16(0); u16(60) // TTL
        u16(8) // RDLENGTH
        u16(0); u16(100); u16(88) // priority, weight, port
        val ptrPos = out.size()
        u16(0xC000 or ptrPos) // points to itself!
        assertTrue(parseDnsSrvResponse(out.toByteArray(), expectedTxId = 0x5555).isEmpty())
    }

    @Test
    fun queryViaUdpDns_roundTripsAgainstMockLoopbackDnsServer() {
        val serverSocket = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val serverPort = serverSocket.localPort
        val serverThread = Thread {
            serverSocket.use { sock ->
                sock.soTimeout = 3_000
                val buf = ByteArray(512)
                val req = DatagramPacket(buf, buf.size)
                sock.receive(req)
                val txId = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                val resp = buildSyntheticSrvResponse(
                    txId = txId,
                    qname = "_kerberos._tcp.lab.internal",
                    answers = listOf(DnsSrvRecord(0, 100, 88, "kdc01.lab.internal")),
                )
                sock.send(DatagramPacket(resp, resp.size, req.address, req.port))
            }
        }
        serverThread.start()

        val records = AndroidKdcResolver.queryViaUdpDns(
            server = InetAddress.getByName("127.0.0.1"),
            qname = "_kerberos._tcp.lab.internal",
            port = serverPort,
        )
        serverThread.join(3_000)

        assertEquals(1, records.size)
        assertEquals("tcp://kdc01.lab.internal:88", selectBestSrvKdcUrl(records))
    }

    @Test
    fun resolve_failsClosedWhenSocksProxyActiveAndNoManualKdcSet() {
        val res = AndroidKdcResolver.resolve(
            context = null,
            explicitKdcUrl = null,
            username = "alice@corp.example",
            domain = "",
            useSocksProxy = true,
        )
        assertTrue(res is KdcResolutionResult.Failed)
        assertTrue((res as KdcResolutionResult.Failed).reason.contains("in-app tunnel"))

        val manual = AndroidKdcResolver.resolve(
            context = null,
            explicitKdcUrl = "dc01.corp.example",
            username = "alice@corp.example",
            domain = "",
            useSocksProxy = true,
        )
        assertEquals(
            KdcResolutionResult.Resolved("tcp://dc01.corp.example:88", source = "manual", recordCount = 1),
            manual,
        )
    }

    private fun buildSyntheticSrvResponse(
        txId: Int,
        qname: String,
        answers: List<DnsSrvRecord>,
        rcode: Int = 0,
        compressTargets: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun u32(v: Int) {
            u16((v ushr 16) and 0xFFFF)
            u16(v and 0xFFFF)
        }
        fun writeName(name: String) {
            val trimmed = name.trimEnd('.')
            if (trimmed.isNotEmpty()) {
                for (label in trimmed.split('.')) {
                    val b = label.toByteArray(Charsets.US_ASCII)
                    out.write(b.size)
                    out.write(b)
                }
            }
            out.write(0)
        }

        u16(txId)
        u16(0x8180 or (rcode and 0x0F))
        u16(1) // QDCOUNT
        u16(answers.size) // ANCOUNT
        u16(0) // NSCOUNT
        u16(0) // ARCOUNT

        val qnameOffset = out.size() // 12
        writeName(qname)
        // Find offset of the realm suffix (`corp.local`) inside qname for pointer tests
        val suffixOffset = qnameOffset + "_kerberos".length + 1 + "_tcp".length + 1
        u16(33) // QTYPE=SRV
        u16(1) // QCLASS=IN

        for (rr in answers) {
            // Answer name points back to question QNAME via 0xC0 compression pointer
            u16(0xC000 or qnameOffset)
            u16(33) // SRV
            u16(1) // IN
            u32(300) // TTL

            val rdata = ByteArrayOutputStream()
            rdata.write((rr.priority ushr 8) and 0xFF)
            rdata.write(rr.priority and 0xFF)
            rdata.write((rr.weight ushr 8) and 0xFF)
            rdata.write(rr.weight and 0xFF)
            rdata.write((rr.port ushr 8) and 0xFF)
            rdata.write(rr.port and 0xFF)
            if (rr.target == ".") {
                rdata.write(0)
            } else if (compressTargets && rr.target.endsWith(".corp.local")) {
                val hostLabel = rr.target.removeSuffix(".corp.local").toByteArray(Charsets.US_ASCII)
                rdata.write(hostLabel.size)
                rdata.write(hostLabel)
                rdata.write(0xC0 or ((suffixOffset ushr 8) and 0x3F))
                rdata.write(suffixOffset and 0xFF)
            } else {
                for (label in rr.target.split('.')) {
                    val b = label.toByteArray(Charsets.US_ASCII)
                    rdata.write(b.size)
                    rdata.write(b)
                }
                rdata.write(0)
            }

            val rdataBytes = rdata.toByteArray()
            u16(rdataBytes.size)
            out.write(rdataBytes)
        }
        return out.toByteArray()
    }
}
