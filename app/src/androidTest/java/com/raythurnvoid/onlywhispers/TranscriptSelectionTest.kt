package com.raythurnvoid.onlywhispers

import android.content.ClipData
import android.text.Selection
import android.text.Spannable
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TranscriptSelectionTest {
    @Test
    fun selectCopyRefuseAndRecoverOnAnIsolatedPhone() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assertEquals("com.raythurnvoid.onlywhispers.isolated", instrumentation.targetContext.packageName)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var detail: TranscriptView
            val sentence = "Café 🌻."
            val full = "Start. $sentence End."
            scenario.onActivity { activity ->
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                detail = activity.layoutInflater.inflate(R.layout.transcript, content, false) as TranscriptView
                content.addView(detail)
                detail.showText(full)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                var clipboard = ClipData.newPlainText("Test", "Unchanged")
                fun contents() = clipboard.getItemAt(0).text.toString()
                val passage = detail.findViewById<TextView>(R.id.passage)
                (passage as TranscriptText).reads = TranscriptReads { value ->
                    activity.prepareClip(value) { clip, _ -> clipboard = clip; true }
                }
                val result = detail.findViewById<TextView>(R.id.copy_result)
                val button = detail.findViewById<TextView>(R.id.copy_text)
                assertTrue(passage.isTextSelectable)
                assertFalse(passage.isSaveEnabled)
                assertEquals("Unchanged", contents())
                Selection.setSelection(passage.text as Spannable, 7, 7 + sentence.length)
                detail.showText(full)
                assertEquals(7, passage.selectionStart)
                assertTrue(passage.onTextContextMenuItem(android.R.id.copy))
                assertEquals(sentence, contents())
                assertTrue(clipboard.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
                button.performClick()
                assertEquals(full, contents())
                val long = "Small. " + "x".repeat(530000)
                detail.showText(long)
                button.performClick()
                assertEquals(activity.getString(R.string.copy_shorter), result.text)
                assertEquals(full, contents())
                Selection.setSelection(passage.text as Spannable, 7, long.length)
                passage.onTextContextMenuItem(android.R.id.copy)
                assertEquals(full, contents())
                assertEquals(long, passage.text.toString())
                Selection.setSelection(passage.text as Spannable, 0, 6)
                passage.onTextContextMenuItem(android.R.id.copy)
                assertEquals("Small.", contents())
            }
        }
    }
}
