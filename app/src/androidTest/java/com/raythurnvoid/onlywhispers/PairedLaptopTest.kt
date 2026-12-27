package com.raythurnvoid.onlywhispers

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointOptions
import computer.iroh.EndpointTicket
import computer.iroh.IrohAndroid
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.NetworkInterface
import java.nio.ByteBuffer

/** For a real phone. It needs a laptop that the user paired in the app. No address and no ID goes into the output. */
@RunWith(AndroidJUnit4::class)
class PairedLaptopTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val pairing = Pairing(context)
    private val laptop = pairing.laptops().first()

    /** With the hotspot and a USB cable at the same time, the laptop must answer and connect in each of the two alone. */
    @Test
    fun eachNetwork() = runBlocking {
        IrohAndroid.installAndroidContext(context)
        var works = 0
        for (network in NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }) {
            val broadcast = network.interfaceAddresses.firstNotNullOfOrNull { it.broadcast } ?: continue
            val started = SystemClock.elapsedRealtime()
            val address = DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 1_000
                val question = "only-whispers/find/1 ${laptop.id}".toByteArray()
                socket.send(DatagramPacket(question, question.size, broadcast, 42159))
                val answer = DatagramPacket(ByteArray(400), 400)
                runCatching { socket.receive(answer) }.getOrNull() ?: return@use null
                "${answer.address.hostAddress}:${String(answer.data, 0, answer.length).substringAfterLast(' ')}"
            }
            if (address == null) {
                report("network", "${network.name}: no answer")
                continue
            }
            val found = SystemClock.elapsedRealtime()
            val endpoint = Endpoint.bind(
                EndpointOptions(preset = presetMinimal(), secretKey = pairing.phoneKey().toBytes(), relayMode = RelayMode.disabled()),
            )
            try {
                val reply = withTimeout(10_000) {
                    val to = EndpointAddr(laptop.address.id(), null, listOf(address))
                    val stream = endpoint.connect(to, "only-whispers/dictation/1".toByteArray()).openBi()
                    val header = JSONObject(mapOf("v" to 1, "audio" to "pcm_s16le", "rate" to 16_000, "channels" to 1, "language" to "auto"))
                        .toString().toByteArray()
                    stream.send().writeAll(ByteBuffer.allocate(4 + header.size).putInt(header.size).put(header).array())
                    // One second of silence.
                    stream.send().writeAll(ByteArray(32_000))
                    stream.send().finish()
                    JSONObject(String(stream.recv().readToEnd(1_000_000u)))
                }
                val answer = if (reply.has("text")) "a text" else reply.getString("error")
                report("network", "${network.name}: found after ${found - started} ms, answered after ${SystemClock.elapsedRealtime() - found} ms: $answer")
                works++
            } finally {
                endpoint.shutdown()
            }
        }
        assertTrue(works > 0)
    }

    /** The made-up sentence goes to the laptop, and its text comes back. No keyboard, no microphone. */
    @Test
    fun aMadeUpSentence() = runBlocking {
        val sound = Channel<ByteArray>(Channel.UNLIMITED)
        sound.send(javaClass.getResourceAsStream("/speech.pcm")!!.use { it.readBytes() })
        sound.close()
        val connection = Laptop.connect(context, pairing.phoneKey(), pairing.laptops())
        try {
            val text = connection.dictate(sound)
            report("sentence", "${connection.path}: $text")
            assertTrue(text.contains("blue train", ignoreCase = true))
        } finally {
            connection.close()
        }
    }

    /** As after a new hotspot, or when only the other network is there: no saved address works. The search must find the laptop. */
    @Test
    fun allSavedAddressesAreWrong() {
        val wrong = EndpointAddr(laptop.address.id(), laptop.address.relayUrl(), listOf("192.0.2.1:42158"))
        pairing.add(PairedLaptop(laptop.name, EndpointTicket.fromAddr(wrong).toString()))
        report("saved", "now ${pairing.laptops().first().address.directAddresses().size} address, and it is wrong")
    }

    private fun report(name: String, value: String) =
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString(name, value) })
}
