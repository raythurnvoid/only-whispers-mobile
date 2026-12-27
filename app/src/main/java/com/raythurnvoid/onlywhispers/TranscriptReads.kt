package com.raythurnvoid.onlywhispers

internal data class TranscriptPart(val value: String, val rev: String, val previous: String?, val next: String?)

// A late read or Copy must never replace a newer screen or clipboard action.
internal class TranscriptReads(private val write: (String) -> CopyResult) {
    private var request = 0
    var page = 0
        private set

    // Paging and refresh replace a list request, never the selected row or its Copy.
    fun load(): Int = ++page

    fun leave() {
        page++
        request++
    }

    fun copy(text: CharSequence, start: Int = 0, end: Int = text.length): CopyResult {
        request++
        return copyText(text, start, end, write)
    }

    suspend fun <T> read(fetch: suspend () -> T): T? {
        page++
        return current(++request, fetch)
    }

    private suspend fun <T> current(id: Int, fetch: suspend () -> T): T? = try {
        fetch().takeIf { id == request }
    } catch (error: LaptopException) {
        if (id == request || (error.code != "stale" && error.code != "gone")) throw error
        null
    }

    // Always start at the beginning, even if Copy was pressed on the last section.
    suspend fun whole(
        shown: TranscriptPart,
        field: String,
        fetch: suspend (String, String?) -> TranscriptPart,
    ): CopyResult? {
        val id = ++request
        var token: String? = null
        val text = StringBuilder()
        do {
            val part = if (token == null && shown.previous == null) shown
                else current(id) { fetch(field, token) } ?: return null
            if (part.rev != shown.rev) return CopyResult.Failed
            text.append(part.value)
            if (text.length >= MAX_CLIP_UNITS) return CopyResult.TooLong
            token = part.next
        } while (token != null)
        return copyText(text, write = write)
    }
}
