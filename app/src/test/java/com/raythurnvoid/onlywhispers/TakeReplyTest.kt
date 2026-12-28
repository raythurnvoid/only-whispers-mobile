package com.raythurnvoid.onlywhispers

import android.os.Looper
import android.text.Selection
import android.text.Spannable
import android.view.View
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class TakeReplyTest {
    private val id = "a".repeat(32)

    private fun read(bytes: ByteArray, cancelAtEnd: Boolean = false): JSONObject = runBlocking {
        val input = ByteArrayInputStream(bytes)
        Laptop.takeReply(id, { size ->
            if (input.available() < size.toInt()) throw NoAnswerException()
            input.readNBytes(size.toInt())
        }, { limit ->
            if (cancelAtEnd) throw CancellationException()
            if (input.available() > limit.toInt()) throw NoAnswerException()
            input.readBytes()
        })
    }

    private fun part(n: Int, text: String, last: Boolean = false) =
        JSONObject().put("id", id).put("n", n).put("text", text).put("last", last).apply {
            if (last) put("language", "en").put("stored", true)
        }

    private fun frame(part: JSONObject): ByteArray {
        val bytes = part.toString().encodeToByteArray()
        return ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).array()
    }

    @Test fun onlyAppTakesAskForParts() {
        val keyboard = """{"v":1,"audio":"pcm_s16le","rate":16000,"channels":1,"language":"auto"}"""
        assertEquals(keyboard, Laptop.soundHeader(null, false).toString())
        assertEquals(JSONObject(keyboard).put("test", true).toString(), Laptop.soundHeader(null, true).toString())
        val app = Laptop.soundHeader(id, false)
        assertEquals("app", app.getString("origin"))
        assertEquals(id, app.getString("id"))
        assertEquals("ask for parts", 1, app.optInt("replyParts"))
    }

    @Test fun oldReplyFitsExactlyAndOneByteMoreArrivesInParts() {
        val reply = JSONObject().put("id", id).put("language", "en").put("stored", true).put("text", "")
        val text = "🌜漢" + "x".repeat(1_000_000 - reply.toString().length - 7)
        val old = reply.put("text", text).toString().encodeToByteArray()
        assertEquals(1_000_000, old.size)
        assertEquals(text, read(old).getString("text"))
        assertThrows(NoAnswerException::class.java) { read(old + 32.toByte()) }
        val error = read("""{"error":"too_large"}""".encodeToByteArray())
        assertEquals("too_large", error.getString("error"))
        val longer = text + "!"
        assertEquals(1_000_001, reply.put("text", longer).toString().encodeToByteArray().size)
        val parts = longer.chunked(200_000)
        val wire = parts.mapIndexed { n, piece -> frame(part(n, piece, n == parts.lastIndex)) }.reduce(ByteArray::plus)
        val result = read(wire)
        assertTrue(result.getBoolean("stored"))
        assertTrue("complete text beyond the old limit", longer == result.getString("text"))
    }

    @Test fun onlyACompleteOrderedReplyForThisTakeCanBeShown() {
        val start = frame(part(0, "One"))
        val last = frame(part(1, "two", true))
        for (invalid in listOf(
            part(0, "one").toString().encodeToByteArray(), start, start + last.dropLast(1).toByteArray(),
            start + start + last, last,
            start + frame(part(2, "three", true)), start + frame(part(1, "two", true).put("id", "other")),
            start + frame(part(1, "", true)), start + frame(part(1, "two", true).put("stored", false)),
            start + frame(part(1, "two", true).put("error", "failed")),
            start + last + start,
            frame(part(0, "one").put("stored", true)) + last, ByteBuffer.allocate(4).putInt(262145).array(),
        )) {
            assertThrows(NoAnswerException::class.java) { read(invalid) }
        }
        assertThrows("require a clean end", NoAnswerException::class.java) { read(start + last + 0.toByte()) }
        assertThrows(CancellationException::class.java) { read(start + last, cancelAtEnd = true) }
        assertEquals("Onetwo", read(start + last).getString("text"))
    }

    @Test fun historyOffShowsOneSelectableResultWithoutHomeAccess() {
        val first = "x".repeat(180_000)
        val wire = frame(part(0, first)) + frame(part(1, first)) + frame(part(2, first)) +
            frame(part(3, "🌜漢\n", true).put("stored", false).put("saveReason", "history_off"))
        val result = read(wire)
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val session = object : LibraryControl {
            override val hello = JSONObject("""{"actions":["record"],"retention":"off"}""")
            override suspend fun watch(): Nothing = awaitCancellation()
            override suspend fun close() {}
            override suspend fun call(op: String, fields: JSONObject, block: ByteArray?): JSONObject = error(op)
            override suspend fun text(op: String, base: JSONObject, field: String, value: String): JSONObject = error(op)
        }
        val screen = LibraryScreen(activity, Pairing(activity), {}, {}, { _, _ -> session }) {}
        screen.open(PairedLaptop("Studio", "", selected = true))
        shadowOf(Looper.getMainLooper()).idle()
        screen.afterRecording(result, id)
        val passage = activity.findViewById<TranscriptText>(R.id.passage)
        assertEquals(first.repeat(3) + "🌜漢\n", passage.text.toString())
        assertEquals(activity.getString(R.string.history_off), activity.findViewById<TextView>(R.id.detail_note).text)
        var copied = "prior"
        passage.reads = TranscriptReads { copied = it; CopyResult.Copied }
        activity.findViewById<View>(R.id.copy_text).performClick()
        assertEquals("prior", copied)
        assertEquals(activity.getString(R.string.copy_shorter), activity.findViewById<TextView>(R.id.copy_result).text)
        Selection.setSelection(passage.text as Spannable, passage.length() - 5, passage.length())
        passage.onTextContextMenuItem(android.R.id.copy)
        assertEquals("x🌜漢\n", copied)
        screen.leave()
    }
}
