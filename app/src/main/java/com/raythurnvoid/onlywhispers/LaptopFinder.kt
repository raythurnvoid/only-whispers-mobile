package com.raythurnvoid.onlywhispers

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointTicket
import computer.iroh.IrohException
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Asks every device on the hotspot or Wi-Fi of this phone: "are you the laptop with this ID?".
 * The answers are not trusted. They are only addresses to try, and iroh checks the key of the laptop there.
 */
object LaptopFinder {
    private const val FIND_PORT = 42159
    private const val TRIES = 4
    private const val TRY_MS = 250L
    private const val NEW_MS = 1_000L
    private const val MAX_NEW = 10
    private val ANSWER = Regex("only-whispers/here/1 ([0-9a-f]{64}) (42158|4216[0-7])")
    private val NEW_ANSWER = Regex("only-whispers/here-new/1 ([0-9a-f]{64}) (42158|4216[0-7]) (.+)")

    /**
     * The addresses of the laptops with these IDs. It ends when the first one answers.
     * If only others answer, it waits the full second for the first one.
     */
    suspend fun find(ids: List<String>): Map<String, String> = withContext(Dispatchers.IO) {
        val found = mutableMapOf<String, String>()
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                val networks = localNetworks()
                repeat(TRIES) {
                    ensureActive()
                    // Only mobile data, or the user did not allow the local network.
                    if (ids.count { ask(socket, "only-whispers/find/1 $it", networks) } == 0) return@withContext found
                    val end = SystemClock.elapsedRealtime() + TRY_MS
                    while (ids.first() !in found) {
                        val (answer, address) = answer(socket, end, ANSWER) ?: break
                        val (id, port) = answer.destructured
                        if (id in ids) found[id] = "$address:$port"
                    }
                    if (ids.first() in found) return@withContext found
                }
            }
        } catch (_: IOException) {
        }
        found
    }

    /**
     * The laptops that show "Pair a phone" now. It asks once per second, until nobody collects it any more.
     * A laptop keeps its place in the list, so that no other one can move under the finger of the user. It also keeps
     * its address while that one answers: with the hotspot and a USB cable the same laptop answers from two networks.
     */
    fun findNew(): Flow<List<PairedLaptop>> = flow {
        val found = linkedMapOf<String, PairedLaptop>()
        while (true) {
            val end = SystemClock.elapsedRealtime() + NEW_MS
            val answers = mutableListOf<PairedLaptop>()
            try {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    ask(socket, "only-whispers/find-new/1", localNetworks())
                    while (true) {
                        val (answer, address) = answer(socket, end, NEW_ANSWER) ?: break
                        val (id, port, name) = answer.destructured
                        answers += newLaptop(id, "$address:$port", name) ?: continue
                    }
                }
            } catch (_: IOException) {
            }
            for (laptop in answers) if (found[laptop.id] !in answers && (laptop.id in found || found.size < MAX_NEW)) found[laptop.id] = laptop
            emit(found.values.toList())
            // No network.
            delay(end - SystemClock.elapsedRealtime())
        }
    }.flowOn(Dispatchers.IO)

    /** Null when it is not the ID of a device. */
    private fun newLaptop(id: String, address: String, name: String): PairedLaptop? = try {
        val laptop = EndpointAddr(EndpointId.fromString(id), null, listOf(address))
        PairedLaptop(cleanName(name), EndpointTicket.fromAddr(laptop).toString())
    } catch (_: IrohException) {
        null
    }

    /** False when nothing was sent. */
    private fun ask(socket: DatagramSocket, question: String, networks: List<InetAddress>): Boolean {
        val bytes = question.toByteArray()
        return networks.count { network ->
            try {
                socket.send(DatagramPacket(bytes, bytes.size, network, FIND_PORT))
                true
            } catch (_: IOException) {
                false
            }
        } > 0
    }

    /** The next answer and the address of its sender. Null when the time is over. */
    private fun answer(socket: DatagramSocket, end: Long, pattern: Regex): Pair<MatchResult, String>? {
        val packet = DatagramPacket(ByteArray(400), 400)
        while (true) {
            val left = end - SystemClock.elapsedRealtime()
            if (left <= 0) return null
            socket.soTimeout = left.toInt()
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                return null
            }
            val answer = pattern.matchEntire(String(packet.data, 0, packet.length)) ?: continue
            val address = packet.address.hostAddress ?: continue
            if (!Tailscale.shared(address)) return answer to address
        }
    }

    /** The broadcast addresses. Mobile data has none, so nothing is sent to the internet. */
    private fun localNetworks(): List<InetAddress> =
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .flatMap { it.interfaceAddresses }
            .filterNot { Tailscale.shared(it.address.hostAddress.orEmpty()) }
            .mapNotNull { it.broadcast }
}
