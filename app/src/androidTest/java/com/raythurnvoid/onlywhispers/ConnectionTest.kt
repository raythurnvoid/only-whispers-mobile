package com.raythurnvoid.onlywhispers

import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

/**
 * Runs on the phone against laptop-test. Ten seconds of made-up noise, no microphone.
 * Arguments: link (text of the QR code of the laptop), link2 (the same of a second laptop), runs.
 * Run "pair" first. It does not change the laptops that the app shows.
 */
@RunWith(AndroidJUnit4::class)
class ConnectionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val qrCode = readQrCode(arguments.getString("link")!!)!!
    private val laptop = qrCode.first
    private val runs = arguments.getString("runs", "10").toInt()

    /** The code of the QR code works once. */
    @Test
    fun pair() = runBlocking {
        val key = Pairing(context).phoneKey()
        report("pair", "name=" + Laptop.pair(context, key, laptop, qrCode.second).name)
        assertThrows(OldCodeException::class.java) { runBlocking { Laptop.pair(context, key, laptop, qrCode.second) } }
        assertThrows(OldCodeException::class.java) { runBlocking { Laptop.pair(context, key, laptop, "0".repeat(32)) } }
        Unit
    }

    /** The first laptop of the list is `link`. Argument expected: "second" when only `link2` runs. */
    @Test
    fun twoLaptops() = runBlocking {
        val second = readQrCode(arguments.getString("link2")!!)!!.first
        val laptops = listOf(laptop.copy(name = "first"), second.copy(name = "second"))
        repeat(runs) {
            val result = dictate(Pairing(context).phoneKey(), partMs = 0, *laptops.toTypedArray())
            report("twoLaptops", result)
            assertEquals(arguments.getString("expected", "first"), result.substringAfterLast(' '))
        }
    }

    /** No laptop runs. How long until the error? */
    @Test
    fun noLaptop() {
        val laptops = listOfNotNull(laptop, arguments.getString("link2")?.let { readQrCode(it)!!.first })
        repeat(runs) {
            val started = SystemClock.elapsedRealtime()
            assertThrows(NoAnswerException::class.java) {
                runBlocking { Laptop.connect(context, Pairing(context).phoneKey(), laptops) }
            }
            report("noLaptop", "laptops=${laptops.size} ms=${SystemClock.elapsedRealtime() - started}")
        }
    }

    /** All sound at once: how fast is the connection? */
    @Test
    fun allAtOnce() = measure("allAtOnce", partMs = 0)

    /** Sound at the speed of speech: how long is the wait after Stop? */
    @Test
    fun likeSpeech() = measure("likeSpeech", partMs = 100)

    /** The hotspot gave the laptop a new address: the saved address is wrong, but the phone finds the laptop. */
    @Test
    fun savedAddressIsWrong() = runBlocking {
        val address = EndpointAddr(laptop.address.id(), null, listOf("192.0.2.1:42158"))
        val wrong = PairedLaptop("", EndpointTicket.fromAddr(address).toString())
        repeat(runs) { report("savedAddressIsWrong", dictate(Pairing(context).phoneKey(), partMs = 0, wrong)) }
    }

    /** How long does the search take? */
    @Test
    fun find() = runBlocking {
        repeat(runs) {
            val started = SystemClock.elapsedRealtime()
            val found = LaptopFinder.find(listOf(laptop.id))
            report("find", "ms=${SystemClock.elapsedRealtime() - started}")
            assertTrue(found.isNotEmpty())
        }
    }

    /** Cancel after Stop. Start the laptop with --wait 3. Its log must show "cancelled" for each run, never "kept". */
    @Test
    fun cancel() = runBlocking {
        repeat(runs) {
            val connection = Laptop.connect(context, Pairing(context).phoneKey(), listOf(laptop))
            val sound = Channel<ByteArray>(Channel.UNLIMITED)
            repeat(10) { sound.send(Random.nextBytes(3_200)) }
            sound.close()
            val dictation = launch { connection.dictate(sound) }
            delay(500)
            dictation.cancelAndJoin()
            connection.close(cancelled = true)
        }
    }

    /** Each connection opens UDP ports. None may stay open after it, also when no laptop answers. */
    @Test
    fun closesItsPorts() = runBlocking {
        val key = Pairing(context).phoneKey()
        // The first connection also opens some sockets that iroh keeps.
        dictate(key, partMs = 0)
        delay(500)
        val before = openSockets()
        repeat(5) {
            dictate(key, partMs = 0)
            // Look soon: later Android can clean its memory, and that closes forgotten ports too.
            delay(500)
            assertEquals(before, openSockets())
        }
        val nobody = EndpointAddr(SecretKey.generate().public(), null, laptop.address.directAddresses())
        val unknown = PairedLaptop("unknown", EndpointTicket.fromAddr(nobody).toString())
        assertThrows(NoAnswerException::class.java) { runBlocking { Laptop.connect(context, key, listOf(unknown)) } }
        // Closing takes 3 seconds when nobody answered.
        delay(6_000)
        assertEquals(before, openSockets())
    }

    private fun openSockets() = File("/proc/self/fd").listFiles()!!.count {
        runCatching { Os.readlink(it.path) }.getOrDefault("").startsWith("socket:")
    }

    @Test
    fun unknownPhoneIsRefused() {
        assertThrows(UnknownPhoneException::class.java) {
            runBlocking { dictate(SecretKey.generate(), partMs = 0) }
        }
    }

    private fun measure(name: String, partMs: Long) = runBlocking {
        repeat(runs) { report(name, dictate(Pairing(context).phoneKey(), partMs)) }
    }

    private suspend fun dictate(key: SecretKey, partMs: Long, vararg laptops: PairedLaptop = arrayOf(laptop)): String {
        val started = SystemClock.elapsedRealtime()
        var ended = started
        val sound = Channel<ByteArray>(Channel.UNLIMITED)
        CoroutineScope(Dispatchers.Default).launch {
            repeat(100) {
                delay(partMs)
                sound.send(Random.nextBytes(3_200))
            }
            ended = SystemClock.elapsedRealtime()
            sound.close()
        }
        val connection = Laptop.connect(context, key, laptops.toList())
        try {
            val connected = SystemClock.elapsedRealtime()
            assertEquals("hello test", connection.dictate(sound))
            val answered = SystemClock.elapsedRealtime()
            return "connectMs=${connected - started} waitMs=${answered - ended} totalMs=${answered - started} path=${connection.path} ${connection.paired.name}"
        } finally {
            connection.close()
        }
    }

    private fun report(name: String, value: String) =
        instrumentation.sendStatus(0, Bundle().apply { putString(name, value) })
}
