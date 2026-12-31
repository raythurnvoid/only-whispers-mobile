package com.raythurnvoid.onlywhispers

import android.content.pm.ApplicationInfo
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.widget.EditText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DailyUseTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private val passwordTypes = listOf(
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
    )

    @Test
    fun passwordFieldsAreDetected() {
        for (type in passwordTypes) {
            assertTrue(isPassword(type))
            assertTrue(isPassword(type or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS))
        }
    }

    @Test
    fun otherFieldsAreNotPasswords() {
        for (type in listOf(
            InputType.TYPE_NULL,
            InputType.TYPE_CLASS_TEXT,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
            InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_PHONE,
        )) assertFalse("type $type", isPassword(type))
    }

    /** The text comes from another device. In a terminal a line break would run the line as a command. */
    @Test
    fun onlyLineBreaksStayOfTheControlCharacters() {
        val signs = listOf(0x00, 0x03, 0x08, 0x09, 0x0d, 0x1b, 0x7f, 0x9b, 0x202e, 0x2066).joinToString("") { it.toChar().toString() }
        val normal = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        assertEquals("one\ntwo", fieldText("one$signs\ntwo", normal))
        // The second one: Termux with "enforce-char-based-input".
        val terminals = listOf(InputType.TYPE_NULL, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        for (type in terminals) assertEquals("one two", fieldText("one$signs\ntwo", type))
        // Accents, emoji of several parts, and words that are written from right to left.
        for (text in listOf("perché così", "👩‍💻 👍🏽", "שלום", "“a – b”")) assertEquals(text, fieldText(text, normal))
    }

    /** Android hides the text of exactly these types in its own fields, so no type is missing in our list. */
    @Test
    fun androidHidesTheSameTypes() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for (kind in 1..4) for (variation in 0..15) {
                val type = kind or (variation shl 4)
                val hidden = EditText(context).apply { inputType = type }.transformationMethod is PasswordTransformationMethod
                if (hidden) assertTrue("type $type", isPassword(type))
            }
        }
    }

    @Test
    fun androidMakesNoBackup() {
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
    }

    @Test
    fun eachProblemHasItsOwnText() {
        val texts = listOf(
            NoAnswerException(),
            UnknownPhoneException("Home"),
            OldCodeException(),
            NotSavedException(),
            LostSoundException(),
            MicrophoneException(Exception()),
            LaptopException("no_speech"),
            LaptopException("busy"),
            LaptopException("something new"),
            NoTextException("My laptop", connectionLost = true, laptopHasSound = true),
            NoTextException("My laptop", connectionLost = true, laptopHasSound = false),
            NoConnectionException("Home"),
        ).map { context.problemText(it) }
        assertEquals(texts.size, texts.toSet().size)
        assertEquals("Your text is on My laptop", texts[9])
        assertEquals("Check My laptop for your text", texts[10])
        val slow = NoTextException("My laptop", connectionLost = false, laptopHasSound = true)
        assertEquals("a slow laptop has the same text", texts[10], context.problemText(slow))
        // The message of an error can hold an address.
        assertFalse(context.problemText(Exception("192.0.2.1")).contains("192"))
    }
}
