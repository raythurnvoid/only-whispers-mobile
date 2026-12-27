package com.raythurnvoid.onlywhispers

import android.content.ContextWrapper
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** What the phone saves. It uses its own file, so the real pairing stays. */
@RunWith(AndroidJUnit4::class)
class PairingTest {
    private val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("pairing-test", mode)
    }
    private val pairing = Pairing(context)
    private val home = laptop("Home")
    private val work = laptop("Work")

    private fun laptop(name: String, key: SecretKey = SecretKey.generate(), relay: String? = null) = PairedLaptop(
        name,
        EndpointTicket.fromAddr(EndpointAddr(key.public(), relay, listOf("192.0.2.1:42158"))).toString(),
    )

    private fun names() = Pairing(context).laptops().map { it.name }

    @After
    fun clear() {
        context.deleteSharedPreferences("pairing-test")
    }

    @Test
    fun theLastUsedLaptopIsFirst() {
        assertEquals(emptyList<String>(), names())
        pairing.add(home)
        pairing.add(work)
        assertEquals(listOf("Work", "Home"), names())
        pairing.putFirst(home.id)
        assertEquals(listOf("Home", "Work"), names())
        pairing.remove(home.id)
        assertEquals(listOf("Work"), names())
        // The user can remove a laptop while it still writes.
        pairing.putFirst(home.id)
        assertEquals(listOf("Work"), names())
    }

    @Test
    fun theSameLaptopIsNeverThereTwice() {
        val key = SecretKey.generate()
        pairing.add(laptop("Old name", key))
        pairing.add(work)
        pairing.add(laptop("New name", key, "https://relay.example"))
        assertEquals(listOf("New name", "Work"), names())
        assertEquals("https://relay.example/", pairing.laptops().first().address.relayUrl())
    }

    @Test
    fun theFileOnThePhoneIsEncrypted() {
        pairing.add(home)
        pairing.phoneKey()
        val saved = context.getSharedPreferences("", 0).all.values.map { String(Base64.decode(it as String, Base64.NO_WRAP)) }
        assertEquals(2, saved.size)
        assertFalse(saved.any { it.contains("Home") || it.contains("ticket") })
    }

    @Test
    fun otherQrCodesAreRefused() {
        val ticket = home.toJson().getString("ticket")
        val code = "0123456789abcdef".repeat(2)
        val (laptop, found) = readQrCode("onlywhispers://pair#$ticket.$code")!!
        assertEquals(home.id, laptop.id)
        assertEquals(code, found)
        for (other in listOf("", "https://example.com", "onlywhispers://pair#$ticket", "onlywhispers://pair#abc.$code", "x$ticket.$code"))
            assertNull(other, readQrCode(other))
    }

    @Test
    fun aNameFromAnotherDeviceIsCutAndCleaned() {
        assertEquals("ab", cleanName("a\u0000\u202eb\n"))
        assertEquals(60, cleanName("c".repeat(100)).length)
        assertEquals("Laptop", cleanName(" "))
    }
}
