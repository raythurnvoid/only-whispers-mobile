package com.raythurnvoid.onlywhispers

import android.os.SystemClock
import computer.iroh.Endpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One unlocked network. The service and the keyboard both run on the main thread. */
internal class ReadyComputers(val laptops: List<PairedLaptop>, private val report: (Int) -> Unit) {
    lateinit var endpoint: Endpoint
    private class Answer(val path: KeyboardPath?, val error: Exception? = null) {
        val time = SystemClock.elapsedRealtime()
        val fresh get() = SystemClock.elapsedRealtime() - time <= MAX_AGE_MS
    }

    private val answers = MutableStateFlow<Map<String, Answer>?>(emptyMap())
    private val speaking = MutableStateFlow(false)
    private val users = MutableStateFlow(0)

    fun invalidate() {
        answers.value = null
    }

    // Choosing or renaming a computer does not change its route.
    fun matches(paired: List<PairedLaptop>): Boolean = laptops.size == paired.size && laptops.all { old ->
        paired.any { old.copy(name = it.name, nickname = it.nickname, selected = it.selected) == it }
    }

    private fun update(id: String, answer: Answer) {
        answers.value = (answers.value ?: return) + (id to answer)
        showStatus()
    }

    private fun showStatus() {
        val results = answers.value?.values?.filter { it.fresh } ?: return
        report(when {
            results.any { it.path != null } -> R.string.computer_ready
            results.size == laptops.size -> R.string.none_ready
            else -> R.string.checking
        })
    }

    suspend fun refresh(check: suspend (PairedLaptop) -> KeyboardPath?) {
        try {
            speaking.collectLatest { busy ->
                if (!busy) coroutineScope {
                    showStatus()
                    for (pc in laptops) launch {
                        while (isActive) {
                            val previous = answers.value?.get(pc.id)
                            if (previous != null) delay(previous.time + REFRESH_MS - SystemClock.elapsedRealtime())
                            val result = try {
                                Answer(withTimeoutOrNull(12_000) { check(pc) })
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                Answer(null, error)
                            }
                            ensureActive()
                            update(pc.id, result)
                        }
                    }
                }
            }
        } finally {
            invalidate()
            // Stopping checks must not close the endpoint under a live recording.
            withContext(NonCancellable) { users.first { it == 0 } }
        }
    }

    suspend fun route(
        paired: List<PairedLaptop>,
        use: suspend (KeyboardPath, suspend () -> Unit) -> String?,
    ): String? {
        val ids = paired.sortedByDescending { it.selected }.map { it.id }.toMutableList()
        val deadline = SystemClock.elapsedRealtime() + Laptop.DIRECT_MS
        while (ids.isNotEmpty()) {
            // A pending preferred check must not hold up an already verified alternative.
            val results = withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                answers.map { map ->
                    if (map == null) throw NoAnswerException()
                    ids.map { id -> map[id]?.takeIf { it.fresh } }
                }.first { list -> null !in list || list.any { it?.path != null } || list.first()?.error != null }
            } ?: run {
                // A slow preferred computer must not turn another computer's refusal into Google speech.
                val latest = answers.value ?: throw NoAnswerException()
                ids.firstNotNullOfOrNull { latest[it]?.takeIf { it.fresh }?.error }?.let { throw it }
                return null
            }
            val first = results.filterNotNull().firstOrNull { it.error != null || it.path != null } ?: return null
            first.error?.let { throw it }
            val path = first.path ?: return null
            ids.remove(path.computer.id)
            // A computer may have gone away since its check. Bound only the new dial, never speech.
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return null
            val alternative = results.count { it == null || it.path != null } > 1
            val dial = KeyboardPath(path.computer, path.address, if (alternative) minOf(remaining, 1_000) else remaining)
            users.value++
            try {
                use(dial) {
                    if (answers.value == null) throw NoAnswerException()
                    speaking.value = true
                }?.let { return it }
                update(path.computer.id, Answer(null))
            } finally {
                speaking.value = false
                users.value--
            }
        }
        return null
    }

    private companion object {
        const val REFRESH_MS = 30_000L
        const val MAX_AGE_MS = 45_000L
    }
}
