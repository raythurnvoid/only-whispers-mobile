package com.raythurnvoid.onlywhispers

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.InputStream

internal data class PickedFile(val binding: String, val uri: Uri)

internal suspend fun ContentResolver.sizeOf(uri: Uri): Long? = withContext(Dispatchers.IO) {
    // Some document providers cannot give a size. Never ask for a path or a name.
    query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
        val column = it.getColumnIndex(OpenableColumns.SIZE)
        if (it.moveToFirst() && column >= 0 && !it.isNull(column)) it.getLong(column).takeIf { n -> n >= 0 }
        else null
    }
}

internal suspend fun sendFile(
    input: InputStream,
    size: Long?,
    budget: Long,
    cancelled: () -> Boolean = { false },
    send: suspend (Long, ByteArray) -> Long,
): Long {
    var offset = 0L
    val buffer = ByteArray(65536)
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = runInterruptible(Dispatchers.IO) { input.read(buffer) }
        if (cancelled()) throw LaptopException("cancelled")
        if (count < 0) break
        if (count == 0 || count > budget - offset || size != null && count > size - offset) {
            throw LaptopException("invalid")
        }
        val next = send(offset, if (count == buffer.size) buffer else buffer.copyOf(count))
        if (next != offset + count) throw NoAnswerException()
        offset = next
    }
    if (offset == 0L || size != null && offset != size) throw LaptopException("invalid")
    return offset
}

internal suspend fun Library.upload(
    resolver: ContentResolver,
    file: Uri,
    size: Long?,
    operation: String,
    budget: Long,
    cancelled: () -> Boolean,
    progress: (Long) -> Unit,
) {
    val input = runInterruptible(Dispatchers.IO) { resolver.openInputStream(file) } ?: throw LaptopException("bad_media")
    val total = input.use {
        sendFile(it, size, budget, cancelled) { offset, bytes ->
            val meta = JSONObject().put("operation", operation).put("offset", offset.toString())
                .put("length", bytes.size.toString())
            val next = call("import.part", meta, bytes).getString("offset").toLong()
            progress(next)
            next
        }
    }
    currentCoroutineContext().ensureActive()
    if (cancelled()) throw LaptopException("cancelled")
    call("import.finish", JSONObject().put("operation", operation).put("total", total.toString()))
}
