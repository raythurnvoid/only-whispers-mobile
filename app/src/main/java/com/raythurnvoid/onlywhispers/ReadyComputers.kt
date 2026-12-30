package com.raythurnvoid.onlywhispers

import android.os.SystemClock
import computer.iroh.Endpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class ComputerChoice(val laptop: PairedLaptop, val state: ReadyComputers.State)

/** One unlocked network. The service and the keyboard both run on the main thread. */
internal class ReadyComputers(private var paired: List<PairedLaptop>, private val report: ReadyComputers.(Int) -> Unit) {
    val laptops get() = paired
    private var selection = 0
    lateinit var endpoint: Endpoint
    private class Answer(val path: KeyboardPath?, val error: Exception? = null) {
        val time = SystemClock.elapsedRealtime()
        val fresh get() = SystemClock.elapsedRealtime() - time <= MAX_AGE_MS
    }

    private val answers = MutableStateFlow<Map<String, Answer>?>(emptyMap())
    private val speaking = MutableStateFlow<String?>(null)
    val picking = MutableStateFlow(false)
    private val users = MutableStateFlow(0)

    fun invalidate() {
        answers.value = null
    }

    // Choosing or renaming a computer does not change its route.
    fun matches(paired: List<PairedLaptop>): Boolean = laptops.size == paired.size && laptops.all { old ->
        paired.any { old.copy(name = it.name, nickname = it.nickname, selected = it.selected, keyboard = it.keyboard, voiceRank = it.voiceRank) == it }
    }

    fun changed(list: List<PairedLaptop>, manual: Boolean = false) {
        if (!manual && paired == list) return
        val current = list.find { it.keyboard }
        if (manual || current?.id != paired.find { it.keyboard }?.id) {
            selection++
            // A new choice in Home deserves a fresh check, not an earlier failure.
            if (current != null && state(current.id) != State.READY) answers.value = answers.value?.minus(current.id)
        }
        paired = list
        showStatus()
    }

    /** maranza-type opened. When no computer was ready, an old failure must not answer the next tap. */
    fun recheck() {
        if (laptops.any { state(it.id) == State.READY } || answers.value == null) return
        answers.value = emptyMap()
        showStatus()
    }

    enum class State { READY, CHECKING, REFUSED, DISCONNECTED }

    fun laptopsForMenu() = paired.map { ComputerChoice(it, state(it.id)) }
        .sortedWith(compareBy({ it.state }, { !it.laptop.keyboard }, { it.laptop.label }))

    fun state(id: String): State {
        if (speaking.value == id) return State.READY
        val result = answers.value?.get(id)?.takeIf { it.fresh } ?: return State.CHECKING
        return when {
            result.path != null -> State.READY
            result.error != null -> State.REFUSED
            else -> State.DISCONNECTED
        }
    }

    // Keep the first successful reply first across refreshes. A pending check is not a loss.
    fun replacement(): String? {
        val current = paired.find { it.keyboard }
        if (current != null && state(current.id) != State.DISCONNECTED) return null
        return answers.value?.keys?.firstOrNull { state(it) == State.READY }
    }

    private fun update(id: String, answer: Answer) {
        val old = answers.value ?: return
        val ordered = if (state(id) == State.READY) old else old - id
        answers.value = ordered + (id to answer)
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
            // While recording, check other computers only when the list is open.
            val checks = speaking.combine(picking) { id, open -> id to (id != null && open) }
            checks.distinctUntilChanged().collectLatest { (live, open) ->
                if (live == null || open) coroutineScope {
                    showStatus()
                    for (pc in laptops) if (pc.id != live) launch {
                        while (isActive) {
                            val previous = answers.value?.get(pc.id)
                            if (previous != null) {
                                withTimeoutOrNull(previous.time + REFRESH_MS - SystemClock.elapsedRealtime()) {
                                    answers.first { it?.get(pc.id) !== previous }
                                }
                            }
                            if (answers.value == null) return@launch
                            val before = selection
                            val result = try {
                                Answer(withTimeoutOrNull(12_000) { check(pc) })
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                Answer(null, error)
                            }
                            ensureActive()
                            if (before != selection && paired.any { it.keyboard && it.id == pc.id }) continue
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
        deadline: Long = SystemClock.elapsedRealtime() + Laptop.DIRECT_MS,
        useVoiceOrder: Boolean = false,
        use: suspend (KeyboardPath, suspend () -> Unit) -> String?,
    ): String? {
        val ids = paired.map { it.id }.toMutableSet()
        while (ids.isNotEmpty()) {
            // A pending check must not hold up an already verified alternative.
            val results = withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                answers.map { map ->
                    if (map == null) throw NoAnswerException()
                    val order = linkedSetOf<String>()
                    if (useVoiceOrder && paired.any { it.voiceRank != null }) {
                        paired.voiceOrder().mapTo(order) { it.id }
                    } else {
                        paired.firstOrNull { it.keyboard }?.let { order += it.id }
                        order += map.keys
                        order += ids
                    }
                    order.filter { it in ids }.map { id -> map[id]?.takeIf { it.fresh } }
                }.first { list -> null !in list || list.any { it?.path != null } || list.first()?.error != null }
            } ?: run {
                // A slow computer must not turn another computer's refusal into Google speech.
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
                    speaking.value = path.computer.id
                }?.let { return it }
                // A short dial is not a full check. Recheck before changing the saved choice.
                val latest = answers.value
                if (latest?.get(path.computer.id) === first) {
                    answers.value = latest - path.computer.id
                    showStatus()
                }
            } finally {
                speaking.value = null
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
