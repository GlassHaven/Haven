package sh.haven.core.rdp

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.os.Build
import android.os.CancellationSignal
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val DNS_CLASS_IN = 1
private const val DNS_TYPE_SRV = 33
private const val DEFAULT_KDC_PORT = 88
private const val SRV_LOOKUP_TIMEOUT_MS = 5_000L
private const val MAX_DNS_COMPRESSION_HOPS = 32

/** A single parsed RFC 2782 DNS SRV record (#920). */
data class DnsSrvRecord(
    val priority: Int,
    val weight: Int,
    val port: Int,
    val target: String,
)

/** Outcome of resolving a Kerberos KDC endpoint prior to `RdpClient.connect` (#920). */
sealed class KdcResolutionResult {
    data class Resolved(
        val kdcUrl: String,
        val source: String,
        val recordCount: Int = 1,
    ) : KdcResolutionResult()

    data class Failed(val reason: String) : KdcResolutionResult()
}

/**
 * Extract the Kerberos realm / DNS domain from the RDP logon credentials (#920).
 *
 * Matches `sspi-rs`'s `get_client_principal_realm` precedence:
 * 1. Explicit domain (from the profile domain field or `DOMAIN\user` prefix,
 *    excluding `.` which denotes the local workstation).
 * 2. UPN suffix after the last `@` in the username (`user@corp.example.com`).
 */
fun extractKerberosRealm(rawUsername: String, rawDomain: String): String? {
    val logon = qualifyRdpLogon(rawUsername, rawDomain)
    val explicitDomain = logon.domain.trim().trimEnd('.')
    if (explicitDomain.isNotEmpty()) {
        return explicitDomain
    }
    val at = logon.username.lastIndexOf('@')
    if (at in 0 until logon.username.lastIndex) {
        val suffix = logon.username.substring(at + 1).trim().trimEnd('.')
        if (suffix.isNotEmpty()) return suffix
    }
    return null
}

/**
 * Normalize a user-supplied or SRV-resolved KDC specification into a URL
 * accepted by `rdp-kotlin` / `ironrdp-connector` (#920).
 *
 * Returns `null` if the input is blank, uses an unsupported scheme, or has an
 * invalid port / bracket syntax.
 */
fun normalizeKdcUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    val schemeSep = trimmed.indexOf("://")
    val scheme: String
    val rest: String
    if (schemeSep >= 0) {
        scheme = trimmed.substring(0, schemeSep).lowercase(Locale.ROOT)
        if (scheme !in setOf("tcp", "udp", "http", "https")) return null
        rest = trimmed.substring(schemeSep + 3).trim()
    } else {
        scheme = "tcp"
        rest = trimmed
    }

    if (rest.isEmpty()) return null
    if (scheme == "http" || scheme == "https") {
        return "$scheme://$rest"
    }

    val authority = rest.substringBefore('/').trimEnd('.')
    if (authority.isEmpty()) return null

    val formattedAuthority = when {
        authority.startsWith('[') -> {
            val close = authority.indexOf(']')
            if (close <= 1) return null
            val hostPart = authority.substring(0, close + 1)
            val tail = authority.substring(close + 1)
            when {
                tail.isEmpty() -> "$hostPart:$DEFAULT_KDC_PORT"
                tail.startsWith(':') -> {
                    val port = tail.substring(1).toIntOrNull()?.takeIf { it in 1..65535 }
                        ?: return null
                    "$hostPart:$port"
                }
                else -> return null
            }
        }
        authority.count { it == ':' } > 1 -> {
            // Bare IPv6 literal without brackets or port.
            "[$authority]:$DEFAULT_KDC_PORT"
        }
        authority.contains(':') -> {
            val colon = authority.lastIndexOf(':')
            val hostPart = authority.substring(0, colon).trim().trimEnd('.')
            val port = authority.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 }
                ?: return null
            if (hostPart.isEmpty()) return null
            "$hostPart:$port"
        }
        else -> "$authority:$DEFAULT_KDC_PORT"
    }

    return "$scheme://$formattedAuthority"
}

/** Format the highest-priority RFC 2782 SRV record as a `tcp://host:port` KDC URL. */
fun selectBestSrvKdcUrl(records: List<DnsSrvRecord>): String? {
    val best = sortSrvRecords(records).firstOrNull() ?: return null
    val host = if (best.target.contains(':') && !best.target.startsWith('[')) {
        "[${best.target}]"
    } else {
        best.target
    }
    return "tcp://$host:${best.port}"
}

/** Sort SRV records per RFC 2782: lowest priority first, then highest weight, then target. */
fun sortSrvRecords(records: List<DnsSrvRecord>): List<DnsSrvRecord> =
    records
        .filter { it.target.isNotEmpty() && it.target != "." && it.port in 1..65535 }
        .sortedWith(
            compareBy<DnsSrvRecord> { it.priority }
                .thenByDescending { it.weight }
                .thenBy { it.target.lowercase(Locale.ROOT) }
                .thenBy { it.port },
        )

/**
 * Build an RFC 1035 DNS query packet for `QTYPE=SRV (33)`, `QCLASS=IN (1)` (#920).
 */
fun buildDnsSrvQuery(serviceName: String, transactionId: Int = 0x4B44): ByteArray {
    val labels = serviceName.trim().trimEnd('.').split('.').filter { it.isNotEmpty() }
    require(labels.isNotEmpty()) { "DNS query name must not be empty" }

    val out = ByteArrayOutputStream(64)
    // Header: ID, Flags (RD=1), QDCOUNT=1, ANCOUNT=0, NSCOUNT=0, ARCOUNT=0
    writeU16(out, transactionId and 0xFFFF)
    writeU16(out, 0x0100)
    writeU16(out, 1)
    writeU16(out, 0)
    writeU16(out, 0)
    writeU16(out, 0)

    for (label in labels) {
        val bytes = label.toByteArray(Charsets.US_ASCII)
        require(bytes.size in 1..63) { "DNS label length out of range: ${bytes.size}" }
        out.write(bytes.size)
        out.write(bytes)
    }
    out.write(0) // root label
    writeU16(out, DNS_TYPE_SRV)
    writeU16(out, DNS_CLASS_IN)
    return out.toByteArray()
}

/**
 * Parse RFC 2782 SRV answer records from a raw RFC 1035 DNS response packet (#920).
 *
 * Handles standard DNS name compression pointers (`0xC0`) with a hop bound so
 * malformed packets cannot loop. Returns an empty list on NXDOMAIN / error RCODE
 * or malformed packets.
 */
fun parseDnsSrvResponse(packet: ByteArray, expectedTxId: Int? = null): List<DnsSrvRecord> {
    if (packet.size < 12) return emptyList()

    val txId = readU16(packet, 0)
    if (expectedTxId != null && txId != (expectedTxId and 0xFFFF)) return emptyList()

    val flags = readU16(packet, 2)
    val isResponse = (flags and 0x8000) != 0
    val rcode = flags and 0x000F
    if (!isResponse || rcode != 0) return emptyList()

    val qdCount = readU16(packet, 4)
    val anCount = readU16(packet, 6)
    if (anCount == 0) return emptyList()

    var offset = 12
    repeat(qdCount) {
        val next = skipDnsName(packet, offset) ?: return emptyList()
        offset = next + 4 // QTYPE (2) + QCLASS (2)
        if (offset > packet.size) return emptyList()
    }

    val records = ArrayList<DnsSrvRecord>(anCount)
    repeat(anCount) {
        val nameEnd = skipDnsName(packet, offset) ?: return sortSrvRecords(records)
        if (nameEnd + 10 > packet.size) return sortSrvRecords(records)

        val rrType = readU16(packet, nameEnd)
        val rrClass = readU16(packet, nameEnd + 2)
        // TTL at nameEnd + 4 .. nameEnd + 7
        val rdLength = readU16(packet, nameEnd + 8)
        val rdataStart = nameEnd + 10
        val rdataEnd = rdataStart + rdLength
        if (rdataEnd > packet.size) return sortSrvRecords(records)

        if (rrType == DNS_TYPE_SRV && rrClass == DNS_CLASS_IN && rdLength >= 6) {
            val priority = readU16(packet, rdataStart)
            val weight = readU16(packet, rdataStart + 2)
            val port = readU16(packet, rdataStart + 4)
            val target = decodeDnsName(packet, rdataStart + 6)?.trimEnd('.')
            if (!target.isNullOrEmpty() && port in 1..65535) {
                records.add(DnsSrvRecord(priority = priority, weight = weight, port = port, target = target))
            }
        }
        offset = rdataEnd
    }

    return sortSrvRecords(records)
}

private fun writeU16(out: ByteArrayOutputStream, value: Int) {
    out.write((value ushr 8) and 0xFF)
    out.write(value and 0xFF)
}

private fun readU16(buf: ByteArray, offset: Int): Int =
    ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

private fun skipDnsName(packet: ByteArray, start: Int): Int? {
    var pos = start
    var steps = 0
    while (pos < packet.size && steps < 256) {
        val len = packet[pos].toInt() and 0xFF
        when {
            len == 0 -> return pos + 1
            (len and 0xC0) == 0xC0 -> {
                return if (pos + 2 <= packet.size) pos + 2 else null
            }
            (len and 0xC0) != 0 -> return null
            else -> {
                pos += 1 + len
                steps++
            }
        }
    }
    return null
}

private fun decodeDnsName(packet: ByteArray, start: Int): String? {
    val labels = ArrayList<String>()
    var pos = start
    var jumps = 0
    var steps = 0
    while (pos < packet.size && steps < 256) {
        val len = packet[pos].toInt() and 0xFF
        when {
            len == 0 -> return labels.joinToString(".")
            (len and 0xC0) == 0xC0 -> {
                if (pos + 2 > packet.size) return null
                val ptr = ((len and 0x3F) shl 8) or (packet[pos + 1].toInt() and 0xFF)
                if (ptr >= packet.size || ++jumps > MAX_DNS_COMPRESSION_HOPS) return null
                pos = ptr
            }
            (len and 0xC0) != 0 -> return null
            else -> {
                val next = pos + 1 + len
                if (next > packet.size) return null
                labels.add(String(packet, pos + 1, len, Charsets.US_ASCII))
                pos = next
                steps++
            }
        }
    }
    return null
}

/**
 * Android runtime Kerberos KDC resolver (#920).
 *
 * Uses Android's `DnsResolver.rawQuery` on API 29+ (which routes through the
 * active VPN's DNS automatically) to query `_kerberos._tcp.<realm>` SRV records,
 * with a UDP fallback against `LinkProperties.dnsServers` on API 26–28.
 */
object AndroidKdcResolver {
    private val nextTxId = AtomicInteger(0x4B44)

    fun resolve(
        context: Context?,
        explicitKdcUrl: String?,
        username: String,
        domain: String,
        useSocksProxy: Boolean,
    ): KdcResolutionResult {
        if (!explicitKdcUrl.isNullOrBlank()) {
            val normalized = normalizeKdcUrl(explicitKdcUrl)
                ?: return KdcResolutionResult.Failed(
                    "Invalid Kerberos KDC server address. Use hostname, host:port, or tcp://host:88.",
                )
            return KdcResolutionResult.Resolved(normalized, source = "manual", recordCount = 1)
        }

        if (useSocksProxy) {
            return KdcResolutionResult.Failed(
                "When routing RDP through an in-app tunnel, configure the Kerberos KDC server " +
                    "manually on the profile (automatic DNS SRV queries Android's active network DNS).",
            )
        }

        val realm = extractKerberosRealm(username, domain)
            ?: return KdcResolutionResult.Failed(
                "Kerberos requires a domain or UPN username (user@realm) to discover the KDC " +
                    "via DNS SRV, or a manual KDC server address on the connection profile.",
            )

        val qname = "_kerberos._tcp.${realm.lowercase(Locale.ROOT)}"
        val records = querySrvRecords(context, qname)
        val bestUrl = selectBestSrvKdcUrl(records)
            ?: return KdcResolutionResult.Failed(
                "No Kerberos KDC found via DNS SRV ($qname). Check that your VPN DNS serves " +
                    "Kerberos SRV records or set the KDC server manually on the profile.",
            )

        return KdcResolutionResult.Resolved(
            kdcUrl = bestUrl,
            source = "dns_srv",
            recordCount = records.size,
        )
    }

    private fun querySrvRecords(context: Context?, qname: String): List<DnsSrvRecord> {
        val cm = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetwork = runCatching { cm?.activeNetwork }.getOrNull()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val viaApi = queryViaDnsResolver(activeNetwork, qname)
            if (viaApi.isNotEmpty()) return viaApi
        }

        // Fallback for API 26–28 (or if DnsResolver returned empty/unavailable).
        val dnsServers = activeNetwork
            ?.let { net -> runCatching { cm?.getLinkProperties(net)?.dnsServers }.getOrNull() }
            .orEmpty()
        for (server in dnsServers.take(3)) {
            val viaUdp = queryViaUdpDns(server, qname)
            if (viaUdp.isNotEmpty()) return viaUdp
        }
        return emptyList()
    }

    // DnsResolver.rawQuery supports arbitrary RFC 1035 QTYPEs including SRV (33),
    // but Android's @QueryType annotation only enumerates A/AAAA/HTTPS.
    @SuppressLint("WrongConstant")
    private fun queryViaDnsResolver(
        network: android.net.Network?,
        qname: String,
    ): List<DnsSrvRecord> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val future = CompletableFuture<ByteArray?>()
        val cancel = CancellationSignal()
        val executor = Executors.newSingleThreadExecutor()
        return try {
            DnsResolver.getInstance().rawQuery(
                network,
                qname,
                DnsResolver.CLASS_IN,
                DNS_TYPE_SRV,
                DnsResolver.FLAG_EMPTY,
                executor,
                cancel,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        future.complete(if (rcode == 0) answer else null)
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        future.complete(null)
                    }
                },
            )
            val answer = future.get(SRV_LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (answer != null) parseDnsSrvResponse(answer, expectedTxId = null) else emptyList()
        } catch (_: Exception) {
            cancel.cancel()
            emptyList()
        } finally {
            executor.shutdownNow()
        }
    }

    internal fun queryViaUdpDns(server: InetAddress, qname: String, port: Int = 53): List<DnsSrvRecord> {
        val txId = nextTxId.incrementAndGet() and 0xFFFF
        val query = buildDnsSrvQuery(qname, txId)
        val socket = try {
            if (server is Inet6Address) DatagramSocket() else DatagramSocket()
        } catch (_: Exception) {
            return emptyList()
        }
        return socket.use { sock ->
            try {
                sock.soTimeout = 2_500
                sock.send(DatagramPacket(query, query.size, server, port))
                val recvBuf = ByteArray(2048)
                val reply = DatagramPacket(recvBuf, recvBuf.size)
                sock.receive(reply)
                parseDnsSrvResponse(recvBuf.copyOf(reply.length), expectedTxId = txId)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
