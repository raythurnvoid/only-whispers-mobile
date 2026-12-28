package com.raythurnvoid.onlywhispers

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import computer.iroh.RecvStream
import computer.iroh.SendStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import java.nio.ByteBuffer
import java.util.UUID

internal fun operationId() = UUID.randomUUID().toString().replace("-", "")

internal fun JSONObject.stringOrNull(key: String) = if (isNull(key)) null else getString(key)
internal fun JSONObject.allowed(action: String): Boolean {
    val actions = optJSONArray("actions") ?: return false
    return (0 until actions.length()).any { actions.getString(it) == action }
}

internal fun spellings(value: String) = value.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }

internal fun validSpelling(value: String, batch: Boolean): Boolean {
    val words = if (batch) spellings(value) else listOf(value)
    return words.isNotEmpty() && words.all { word ->
        word.trim { it.isWhitespace() || it.code == 0xfeff }.isNotEmpty() && word.none {
            it == ',' || it.isISOControl() || it.code == 0x61c || it.code in 0x200e..0x200f ||
                it.code in 0x2028..0x202e || it.code in 0x2066..0x2069
        }
    }
}

internal fun JSONObject.view(expanded: Boolean) = put("discarded", expanded)
internal fun JSONObject.target(item: JSONObject) = put("row", item.getString("row")).put("rev", item.getString("rev"))

private const val MAX_FRAME = 256 * 1024

internal fun librarySize(header: ByteArray): Int {
    val size = ByteBuffer.wrap(header).int
    if (size !in 2..MAX_FRAME) throw NoAnswerException()
    return size
}

// JSONObject alone accepts duplicate keys and broken strings.
private fun JsonReader.value(depth: Int): Any {
    if (depth > 4) throw NoAnswerException()
    return when (peek()) {
        JsonToken.BEGIN_OBJECT -> JSONObject().also {
            beginObject()
            while (hasNext()) {
                val key = nextName()
                if (it.has(key)) throw NoAnswerException()
                it.put(key, value(depth + 1))
            }
            endObject()
        }
        JsonToken.BEGIN_ARRAY -> JSONArray().also {
            beginArray()
            while (hasNext()) it.put(value(depth + 1))
            endArray()
        }
        JsonToken.BOOLEAN -> nextBoolean()
        JsonToken.NUMBER -> nextLong()
        JsonToken.NULL -> { nextNull(); JSONObject.NULL }
        JsonToken.STRING -> nextString().also { it.encodeToByteArray(throwOnInvalidSequence = true) }
        else -> throw NoAnswerException()
    }
}

internal fun strictReply(bytes: ByteArray): JSONObject {
    val reader = JsonReader(StringReader(bytes.decodeToString(throwOnInvalidSequence = true)))
    val reply = reader.value(0) as? JSONObject ?: throw NoAnswerException()
    if (reader.peek() != JsonToken.END_DOCUMENT) throw NoAnswerException()
    return reply
}

internal fun libraryReply(bytes: ByteArray, n: Long): JSONObject {
    val reply = strictReply(bytes)
    if (reply.get("v") != 1L || reply.get("n") != n) throw NoAnswerException()
    when (reply.get("ok")) {
        true -> return reply
        false -> throw LaptopException(reply.getString("error"))
        else -> throw NoAnswerException()
    }
}

internal interface LibraryControl {
    val hello: JSONObject
    suspend fun call(op: String, fields: JSONObject = JSONObject(), block: ByteArray? = null): JSONObject
    suspend fun text(op: String, base: JSONObject, field: String, value: String): JSONObject
    suspend fun watch(): Nothing
    suspend fun close()
}

/** One foreground stream. Calls share its order, including a refresh during an edit. */
internal class Library private constructor(
    private val laptop: Laptop,
    private val send: SendStream,
    private val recv: RecvStream,
) : LibraryControl {
    override lateinit var hello: JSONObject
        private set
    private val turn = Mutex()
    private var sequence = 0L

    override suspend fun watch(): Nothing = laptop.watchLibrary()
    override suspend fun close() = laptop.close()

    private suspend fun exchange(op: String, fields: JSONObject, block: ByteArray? = null): JSONObject {
        val n = ++sequence
        val body = fields.put("v", 1).put("n", n).put("op", op).toString().encodeToByteArray(throwOnInvalidSequence = true)
        if (body.size > MAX_FRAME) throw LaptopException("too_large")
        return withTimeoutOrNull(if (block == null) 10000L else 30000L) {
            send.writeAll(ByteBuffer.allocate(body.size + 4).putInt(body.size).put(body).array())
            if (block != null) send.writeAll(block)
            val size = librarySize(recv.readExact(4u))
            libraryReply(recv.readExact(size.toUInt()), n)
        } ?: throw NoAnswerException()
    }

    override suspend fun call(op: String, fields: JSONObject, block: ByteArray?): JSONObject = try {
        withContext(Dispatchers.IO) { turn.withLock { exchange(op, fields, block) } }
    } catch (error: Exception) {
        throw laptop.libraryError(error)
    }

    suspend fun read(offset: Long, count: Int): ByteArray = turn.withLock {
        val header = exchange("audio.read", JSONObject().put("offset", offset.toString()).put("count", count.toString()))
        val length = header.getString("length").toInt()
        if (length !in 0..count) throw NoAnswerException()
        withTimeoutOrNull(10000L) { recv.readExact(length.toUInt()) } ?: throw NoAnswerException()
    }

    override suspend fun text(op: String, base: JSONObject, field: String, value: String): JSONObject = withContext(Dispatchers.IO) {
        val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
        if (bytes.size < MAX_FRAME) {
            val inline = if (field == "words") JSONArray(spellings(value))
                else value
            base.put(field, inline)
            if (base.toString().toByteArray().size < MAX_FRAME - 128) return@withContext call(op, base)
            base.remove(field)
        }
        val total = bytes.size.toString()
        val transfer = call("text.begin", JSONObject().put("action", op).put("field", field)
            .put("byteLength", total).put("base", base)).getString("transfer")
        var offset = 0
        while (offset < bytes.size) {
            val length = minOf(65536, bytes.size - offset)
            val meta = JSONObject().put("transfer", transfer).put("offset", offset.toString()).put("length", length.toString())
            val ack = call("text.part", meta, bytes.copyOfRange(offset, offset + length))
            offset += length
            if (ack.getString("offset") != offset.toString()) throw NoAnswerException()
        }
        call("text.finish", JSONObject().put("transfer", transfer).put("total", total))
    }

    companion object {
        suspend fun connect(
            context: Context,
            pairing: Pairing,
            candidates: List<PairedLaptop>,
            session: String? = null,
            connected: (PairedLaptop) -> Unit = {},
        ): Library {
            val laptop = Laptop.library(context, pairing, candidates)
            try {
                connected(laptop.paired)
                val (send, recv) = laptop.openStream()
                val library = Library(laptop, send, recv)
                val hello = library.call("hello", JSONObject().put("session", session))
                if (hello.getInt("version") != 1) throw LaptopException("unsupported")
                if (session != null && hello.getString("session") != session) throw NoAnswerException()
                pairing.rememberRoute(laptop.paired.id, Tailscale.endpoint(hello.opt("tailscale")))
                library.hello = hello
                return library
            } catch (error: Exception) {
                val failure = laptop.libraryError(error)
                laptop.close()
                throw failure
            }
        }
    }
}
