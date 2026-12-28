package com.raythurnvoid.onlywhispers

import computer.iroh.EndpointAddr
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.supervisorScope

internal class KeyboardPath(val computer: PairedLaptop, val address: EndpointAddr, val timeout: Long)

/** A check never holds an open stream. Only the chosen computer gets a dictation. */
internal suspend fun keyboardRoute(
    laptops: List<PairedLaptop>,
    find: suspend (List<String>) -> Map<String, String>,
    vpn: (String) -> Boolean,
    probe: suspend (KeyboardPath) -> Boolean,
    use: suspend (KeyboardPath, suspend () -> Unit) -> String?,
): String? = supervisorScope {
    val ordered = laptops.sortedByDescending { it.selected }
    val ids = ordered.map { it.id }
    val found = find(ids)

    // Keep a nearby answer separate. Skip all other work on a normal nearby success.
    suspend fun nearby(laptop: PairedLaptop, address: String): KeyboardPath? {
        val direct = EndpointAddr(laptop.address.id(), null, listOf(address))
        return KeyboardPath(laptop, direct, Laptop.DIRECT_MS).takeIf { probe(it) }
    }
    val first = found[ids.first()]
    if (first != null) {
        val path = nearby(ordered.first(), first)
        if (path != null) {
            val text = use(path) {}
            if (text != null) return@supervisorScope text
        }
    }

    // Discovery ends early when the first computer answers. Find any missing alternatives.
    val missing = ids.filterNot(found::containsKey)
    val more = if (first != null && missing.isNotEmpty()) async { find(missing) } else null
    val checks = ordered.mapIndexed { index, laptop ->
        async {
            if (index != 0) {
                val answer = found[laptop.id] ?: more?.await()?.get(laptop.id)
                if (answer != null) nearby(laptop, answer)?.let { return@async it }
            }
            // One authenticated dial for this peer. Let iroh try the saved IPs together.
            val address = laptop.address
            val direct = address.directAddresses().filterNot { Tailscale.shared(it.substringBefore(':')) }
            val remote = laptop.tailscale?.takeIf(vpn)
            val addresses = direct + listOfNotNull(remote)
            val relay = address.relayUrl()
            if (addresses.isEmpty() && relay == null) return@async null
            val time = if (remote != null || relay != null) Laptop.RELAY_MS else Laptop.DIRECT_MS
            KeyboardPath(laptop, EndpointAddr(address.id(), relay, addresses), time).takeIf { probe(it) }
        }
    }
    fun stopChecks() {
        more?.cancel()
        checks.forEach { it.cancel() }
    }
    try {
        // A faster alternative cannot beat an explicit choice, including over a VPN.
        for (check in checks) {
            val path = check.await() ?: continue
            ensureActive()
            use(path) {
                stopChecks()
                checks.joinAll()
                more?.join()
            }?.let { return@supervisorScope it }
        }
        null
    } finally {
        stopChecks()
    }
}
