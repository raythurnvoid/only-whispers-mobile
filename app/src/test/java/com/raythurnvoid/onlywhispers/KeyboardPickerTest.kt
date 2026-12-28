package com.raythurnvoid.onlywhispers

import android.text.InputType
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeyboardPickerTest {
    private val keyboard = Robolectric.buildService(DictationKeyboard::class.java).create().get()

    private fun computer(name: String, preferred: Boolean): PairedLaptop {
        val address = EndpointAddr(SecretKey.generate().public(), null, listOf("192.0.2.5:42158"))
        return PairedLaptop(name, EndpointTicket.fromAddr(address).toString(), preferred)
    }

    @Test fun activeComputerAndPreferenceStayDistinctUntilDiscardIsConfirmed() {
        val studio = computer("Studio", true)
        val other = computer("Office", false)
        val route = ReflectionHelpers.getField<KeyboardRoute>(keyboard, "route")
        ReflectionHelpers.setField(keyboard, "laptops", listOf(other, studio))
        runBlocking { route.handOff(other) }
        val view = keyboard.onCreateInputView()
        val button = view.findViewById<Button>(R.id.computer)
        val list = view.findViewById<LinearLayout>(R.id.list)
        fun row(index: Int) = list.getChildAt(index) as Button
        assertEquals("Using Office", button.text)
        button.performClick()
        assertEquals("Office", row(0).text)
        assertEquals("Studio · Preferred", row(1).text)
        row(1).performClick()
        assertEquals("Discard and restart on Studio", row(1).text)
        assertEquals("Keep recording", row(0).text)
        row(0).performClick()
        assertFalse(route.picking)
        assertEquals(other, route.destination)
        assertEquals(View.GONE, view.findViewById<View>(R.id.choices).visibility)
    }

    @Test fun finishedTextNeedsTheOriginalAppAndANonPasswordField() {
        val view = keyboard.onCreateInputView()
        val field = EditorInfo().apply { packageName = "notes"; inputType = InputType.TYPE_CLASS_TEXT }
        val inserts = mutableListOf<String>()
        val connection = object : BaseInputConnection(view, true) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean = inserts.add(text.toString())
        }
        ReflectionHelpers.setField(keyboard, "app", "notes")
        ReflectionHelpers.setField(keyboard, "mInputEditorInfo", field)
        fun write() = ReflectionHelpers.callInstanceMethod<Boolean>(keyboard, "write",
            ReflectionHelpers.ClassParameter.from(String::class.java, "Finished"))
        assertFalse(write())
        ReflectionHelpers.setField(keyboard, "mStartedInputConnection", connection)
        field.packageName = "another"
        assertFalse(write())
        field.packageName = "notes"
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        assertFalse(write())
        field.inputType = InputType.TYPE_CLASS_TEXT
        assertTrue(write())
        assertEquals(listOf("Finished"), inserts)
    }
}
