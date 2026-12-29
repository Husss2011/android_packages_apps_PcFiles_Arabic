package org.lineageos.pcfiles.server

import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.lineageos.pcfiles.core.LanNetwork
import org.lineageos.pcfiles.core.LanNetworks

/**
 * How Windows finds the PC (README, "Sharing folders"): WS-Discovery (UDP 3702) puts it under Network, its metadata
 * (HTTP on 5357) names it as a computer, and LLMNR (UDP 5355) turns that name into the address, so \\NAME opens
 * it. Android and macOS find the server by mDNS (`_smb._tcp`, [SharingService]). Only on the private [networks].
 */
class Discovery(private val name: String, private val endpoint: String, private val networks: List<LanNetwork>) {
    private val sockets = mutableListOf<java.io.Closeable>()
    private val messageNumber = AtomicInteger(1)
    private val instanceId = System.currentTimeMillis() / 1000
    private val sequenceId = "urn:uuid:${UUID.randomUUID()}"

    @Volatile
    private var isRunning = false

    @Volatile
    private var wsdSocket: MulticastSocket? = null

    fun start() {
        isRunning = true
        listOf(::startWsd, ::startMetadata, ::startLlmnr).forEach { part ->
            try {
                part()
            } catch (error: IOException) {
                Log.w(TAG, "A part of the network discovery did not start", error)
            }
        }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        wsdSocket?.let { socket -> runCatching { sendToGroup(socket, buildBye()) } }
        wsdSocket = null
        synchronized(sockets) {
            sockets.forEach { runCatching { it.close() } }
            sockets.clear()
        }
    }

    // WS-Discovery: Hello when it starts, Bye when it stops, and answers to Probe and Resolve.

    private fun startWsd() {
        val socket = joinGroup(WSD_PORT, WSD_GROUP)
        wsdSocket = socket
        sendToGroup(socket, buildHello())
        thread(isDaemon = true, name = "pcfiles-wsd") {
            receive(socket) { text, from -> answerWsd(socket, text, from) }
        }
    }

    private fun answerWsd(socket: MulticastSocket, text: String, from: InetSocketAddress) {
        val action = ACTION.find(text)?.groupValues?.get(1).orEmpty()
        val relatesTo = MESSAGE_ID.find(text)?.groupValues?.get(1) ?: return
        val network = networkFor(from) ?: return
        val reply = when {
            action.endsWith("/Probe") && isProbeForUs(text) -> buildMatch("ProbeMatches", "ProbeMatch", relatesTo, network)
            action.endsWith("/Resolve") && text.contains(endpointAddress) -> buildMatch("ResolveMatches", "ResolveMatch", relatesTo, network)
            else -> return
        }
        val bytes = reply.toByteArray(Charsets.UTF_8)
        runCatching { socket.send(DatagramPacket(bytes, bytes.size, from)) }
    }

    /** A probe with no types, or one asking for devices or computers. */
    private fun isProbeForUs(text: String): Boolean {
        val types = TYPES.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        return types.isEmpty() || types.contains("Device") || types.contains("Computer")
    }

    // The metadata Windows asks for over HTTP (WS-Transfer Get): this is a computer, named [name].

    private fun startMetadata() {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(METADATA_PORT))
        synchronized(sockets) { sockets += server }
        thread(isDaemon = true, name = "pcfiles-wsd-http") {
            while (isRunning) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true, name = "pcfiles-wsd-get") { client.use(::answerGet) }
            }
        }
    }

    private fun answerGet(client: Socket) {
        try {
            client.soTimeout = HTTP_TIMEOUT_MS
            val local = client.localAddress.hostAddress
            if (networks.none { it.ipv4 == local }) return
            val body = readHttpBody(client) ?: return
            val relatesTo = MESSAGE_ID.find(body)?.groupValues?.get(1) ?: return
            val reply = buildMetadata(relatesTo).toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 200 OK\r\nContent-Type: application/soap+xml\r\nContent-Length: ${reply.size}\r\n" +
                "Connection: close\r\n\r\n"
            client.getOutputStream().apply {
                write(head.toByteArray(Charsets.US_ASCII))
                write(reply)
                flush()
            }
        } catch (_: IOException) {
            // The client went away.
        }
    }

    /** The body of a POST, by its Content-Length; null for anything else. */
    private fun readHttpBody(client: Socket): String? {
        val input = client.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0 || head.length > MAX_HEAD) return null
            head.append(byte.toChar())
        }
        if (!head.startsWith("POST ")) return null
        val length = CONTENT_LENGTH.find(head)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..MAX_BODY } ?: return null
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(body, read, length - read)
            if (count < 0) return null
            read += count
        }
        return String(body, Charsets.UTF_8)
    }

    // LLMNR: the address of [name], for Windows opening \\NAME.

    private fun startLlmnr() {
        val socket = joinGroup(LLMNR_PORT, LLMNR_GROUP)
        thread(isDaemon = true, name = "pcfiles-llmnr") { answerLlmnr(socket) }
    }

    private fun answerLlmnr(socket: MulticastSocket) {
        val buffer = ByteArray(PACKET_BYTES)
        while (isRunning) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: IOException) {
                break
            }
            val from = packet.socketAddress as? InetSocketAddress ?: continue
            val network = networkFor(from) ?: continue
            val address = network.ipv4?.let { InetAddress.getByName(it).address } ?: continue
            val reply = Llmnr.answer(buffer.copyOf(packet.length), name, address) ?: continue
            runCatching { socket.send(DatagramPacket(reply, reply.size, from)) }
        }
    }

    // Sockets.

    /** A socket on [port] in [group] on every private network's interface. */
    private fun joinGroup(port: Int, group: String): MulticastSocket {
        val socket = MulticastSocket(null)
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(port))
        val address = InetSocketAddress(InetAddress.getByName(group), port)
        networks.mapNotNull { NetworkInterface.getByName(it.iface) }.distinct().forEach { iface ->
            runCatching { socket.joinGroup(address, iface) }.onFailure { Log.w(TAG, "Cannot join $group on ${iface.name}", it) }
        }
        synchronized(sockets) { sockets += socket }
        return socket
    }

    private fun receive(socket: MulticastSocket, onText: (String, InetSocketAddress) -> Unit) {
        val buffer = ByteArray(PACKET_BYTES)
        while (isRunning) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
                val from = packet.socketAddress as? InetSocketAddress ?: continue
                onText(String(buffer, 0, packet.length, Charsets.UTF_8), from)
            } catch (_: SocketException) {
                break
            } catch (error: IOException) {
                Log.w(TAG, "Network discovery", error)
            }
        }
    }

    /** One copy per private network, each from its interface, each with its own address in it. */
    private fun sendToGroup(socket: MulticastSocket, build: (LanNetwork) -> String) {
        val group = InetSocketAddress(InetAddress.getByName(WSD_GROUP), WSD_PORT)
        networks.filter { it.ipv4 != null }.forEach { network ->
            val iface = NetworkInterface.getByName(network.iface) ?: return@forEach
            runCatching {
                socket.networkInterface = iface
                val bytes = build(network).toByteArray(Charsets.UTF_8)
                socket.send(DatagramPacket(bytes, bytes.size, group))
            }
        }
    }

    private fun networkFor(from: InetSocketAddress): LanNetwork? =
        from.address.address.takeIf { it.size == 4 }?.let { LanNetworks.networkFor(it, networks) }

    // The SOAP messages (WS-Discovery 2005/04, Devices Profile 2006/02, as Windows' Function Discovery speaks them).

    private val endpointAddress = "urn:uuid:$endpoint"

    private fun buildHello(): (LanNetwork) -> String = { network ->
        envelope(
            to = DISCOVERY_TO,
            action = "$WSD_NS/Hello",
            relatesTo = null,
            body = "<wsd:Hello>${endpointBlock(network)}</wsd:Hello>",
        )
    }

    private fun buildBye(): (LanNetwork) -> String = {
        envelope(
            to = DISCOVERY_TO,
            action = "$WSD_NS/Bye",
            relatesTo = null,
            body = "<wsd:Bye><wsa:EndpointReference><wsa:Address>$endpointAddress</wsa:Address></wsa:EndpointReference></wsd:Bye>",
        )
    }

    private fun buildMatch(matches: String, match: String, relatesTo: String, network: LanNetwork): String = envelope(
        to = ANONYMOUS,
        action = "$WSD_NS/$matches",
        relatesTo = relatesTo,
        body = "<wsd:$matches><wsd:$match>${endpointBlock(network)}</wsd:$match></wsd:$matches>",
    )

    private fun endpointBlock(network: LanNetwork): String =
        "<wsa:EndpointReference><wsa:Address>$endpointAddress</wsa:Address></wsa:EndpointReference>" +
            "<wsd:Types>wsdp:Device pub:Computer</wsd:Types>" +
            "<wsd:XAddrs>http://${network.ipv4}:$METADATA_PORT/$endpoint</wsd:XAddrs>" +
            "<wsd:MetadataVersion>1</wsd:MetadataVersion>"

    private fun buildMetadata(relatesTo: String): String {
        val safeName = escape(name)
        val body = "<wsx:Metadata>" +
            "<wsx:MetadataSection Dialect=\"$DEVPROF_NS/ThisDevice\"><wsdp:ThisDevice>" +
            "<wsdp:FriendlyName>$safeName</wsdp:FriendlyName><wsdp:FirmwareVersion>1.0</wsdp:FirmwareVersion>" +
            "<wsdp:SerialNumber>1</wsdp:SerialNumber></wsdp:ThisDevice></wsx:MetadataSection>" +
            "<wsx:MetadataSection Dialect=\"$DEVPROF_NS/ThisModel\"><wsdp:ThisModel>" +
            "<wsdp:Manufacturer>LineageOS</wsdp:Manufacturer><wsdp:ModelName>LineageOS for PCs</wsdp:ModelName>" +
            "<pnpx:DeviceCategory>Computers</pnpx:DeviceCategory></wsdp:ThisModel></wsx:MetadataSection>" +
            "<wsx:MetadataSection Dialect=\"$DEVPROF_NS/Relationship\">" +
            "<wsdp:Relationship Type=\"$DEVPROF_NS/host\"><wsdp:Host>" +
            "<wsa:EndpointReference><wsa:Address>$endpointAddress</wsa:Address></wsa:EndpointReference>" +
            "<wsdp:Types>pub:Computer</wsdp:Types><wsdp:ServiceId>$endpointAddress</wsdp:ServiceId>" +
            "<pub:Computer>$safeName/Workgroup:WORKGROUP</pub:Computer>" +
            "</wsdp:Host></wsdp:Relationship></wsx:MetadataSection>" +
            "</wsx:Metadata>"
        return envelope(ANONYMOUS, "$TRANSFER_NS/GetResponse", relatesTo, body, withSequence = false)
    }

    private fun envelope(to: String, action: String, relatesTo: String?, body: String, withSequence: Boolean = true): String {
        val related = relatesTo?.let { "<wsa:RelatesTo>${escape(it)}</wsa:RelatesTo>" }.orEmpty()
        val sequence = if (withSequence) {
            "<wsd:AppSequence InstanceId=\"$instanceId\" SequenceId=\"$sequenceId\" MessageNumber=\"${messageNumber.getAndIncrement()}\"/>"
        } else {
            ""
        }
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<soap:Envelope xmlns:soap=\"http://www.w3.org/2003/05/soap-envelope\" " +
            "xmlns:wsa=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" xmlns:wsd=\"$WSD_NS\" " +
            "xmlns:wsx=\"http://schemas.xmlsoap.org/ws/2004/09/mex\" xmlns:wsdp=\"$DEVPROF_NS\" " +
            "xmlns:pnpx=\"http://schemas.microsoft.com/windows/pnpx/2005/10\" " +
            "xmlns:pub=\"http://schemas.microsoft.com/windows/pub/2005/07\">" +
            "<soap:Header><wsa:To>$to</wsa:To><wsa:Action>$action</wsa:Action>" +
            "<wsa:MessageID>urn:uuid:${UUID.randomUUID()}</wsa:MessageID>$related$sequence</soap:Header>" +
            "<soap:Body>$body</soap:Body></soap:Envelope>"
    }

    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private companion object {
        const val TAG = "PcFiles"
        const val WSD_PORT = 3702
        const val WSD_GROUP = "239.255.255.250"
        const val METADATA_PORT = 5357
        const val LLMNR_PORT = 5355
        const val LLMNR_GROUP = "224.0.0.252"
        const val PACKET_BYTES = 65536
        const val HTTP_TIMEOUT_MS = 5000
        const val MAX_HEAD = 8192
        const val MAX_BODY = 65536
        const val WSD_NS = "http://schemas.xmlsoap.org/ws/2005/04/discovery"
        const val DEVPROF_NS = "http://schemas.xmlsoap.org/ws/2006/02/devprof"
        const val TRANSFER_NS = "http://schemas.xmlsoap.org/ws/2004/09/transfer"
        const val DISCOVERY_TO = "urn:schemas-xmlsoap-org:ws:2005:04:discovery"
        const val ANONYMOUS = "http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous"
        val ACTION = Regex("<(?:\\w+:)?Action[^>]*>\\s*([^<]+?)\\s*</(?:\\w+:)?Action>")
        val MESSAGE_ID = Regex("<(?:\\w+:)?MessageID[^>]*>\\s*([^<]+?)\\s*</(?:\\w+:)?MessageID>")
        val TYPES = Regex("<(?:\\w+:)?Types[^>]*>([^<]*)</(?:\\w+:)?Types>")
        val CONTENT_LENGTH = Regex("(?i)content-length:\\s*(\\d+)")
    }
}

/** LLMNR (RFC 4795): the answer to a query for our name's IPv4 address. */
object Llmnr {
    private const val HEADER = 12
    private const val TYPE_A = 1
    private const val TYPE_ANY = 255
    private const val CLASS_IN = 1
    private const val TTL_SECONDS = 30
    private const val FLAG_RESPONSE = 0x80
    private const val OPCODE_AND_FLAGS = 0x78

    /** Null for anything that is not a plain query for [name] (A or ANY). */
    fun answer(query: ByteArray, name: String, address: ByteArray): ByteArray? {
        if (query.size < HEADER + 5 || (query[2].toInt() and (FLAG_RESPONSE or OPCODE_AND_FLAGS)) != 0) return null
        if (count(query, 4) != 1 || count(query, 6) != 0 || count(query, 8) != 0) return null
        val (labels, end) = readName(query, HEADER) ?: return null
        if (end + 4 > query.size || !labels.joinToString(".").equals(name, ignoreCase = true)) return null
        val type = count(query, end)
        if ((type != TYPE_A && type != TYPE_ANY) || count(query, end + 2) != CLASS_IN) return null
        val question = query.copyOfRange(HEADER, end + 4)
        val header = byteArrayOf(query[0], query[1], FLAG_RESPONSE.toByte(), 0, 0, 1, 0, 1, 0, 0, 0, 0)
        val record = byteArrayOf(
            0xC0.toByte(), HEADER.toByte(), 0, TYPE_A.toByte(), 0, CLASS_IN.toByte(),
            0, 0, 0, TTL_SECONDS.toByte(), 0, address.size.toByte(),
        ) + address
        return header + question + record
    }

    private fun count(bytes: ByteArray, at: Int): Int = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)

    /** The labels of a name (no compression in a question) and where it ends. */
    private fun readName(bytes: ByteArray, start: Int): Pair<List<String>, Int>? {
        val labels = mutableListOf<String>()
        var at = start
        while (at < bytes.size) {
            val length = bytes[at].toInt() and 0xFF
            if (length == 0) return labels to at + 1
            if (length > 63 || at + 1 + length > bytes.size) return null
            labels += String(bytes, at + 1, length, Charsets.UTF_8)
            at += 1 + length
        }
        return null
    }
}
