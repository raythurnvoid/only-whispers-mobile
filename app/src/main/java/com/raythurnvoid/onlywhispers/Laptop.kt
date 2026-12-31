package com.raythurnvoid.onlywhispers

import android.content.Context
import android.os.Build
import android.os.SystemClock
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointOptions
import computer.iroh.IrohAndroid
import computer.iroh.IrohException
import computer.iroh.RecvStream
import computer.iroh.RelayConfig
import computer.iroh.RelayMap
import computer.iroh.RelayMode
import computer.iroh.SecretKey
import computer.iroh.SendStream
import computer.iroh.presetMinimal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.nio.ByteBuffer

/** No paired laptop can be reached, or it stopped answering. */
class NoAnswerException : Exception()

/** The laptop answered the search, but not the connection. */
class NoConnectionException(val laptop: String) : Exception()

/** The laptop does not know the key of this phone. */
class UnknownPhoneException(val laptop: String) : Exception()

/** The code of the QR code is wrong, too old or was used already. */
class OldCodeException : Exception()

/** Pairing nearby ended without a pairing: the laptop refused it, or sent something wrong. */
class NotPairedException : Exception()

/** The user said that the digits are not the same. */
class OtherDigitsException : Exception()

/** The connection was lost while pairing nearby. */
class LostPairingException : Exception()

/** The connection was lost before the user tapped Stop, so the laptop makes no text. */
class LostSoundException : Exception()

/** The user tapped Stop, but the text did not come. If the laptop has all the sound, it keeps the text. */
class NoTextException(val laptop: String, val connectionLost: Boolean, val laptopHasSound: Boolean) : Exception()

/** The laptop could not make a text from the sound. */
class LaptopException(val code: String) : Exception(code)

internal fun libraryFailure(reason: String?, name: String, error: Exception): Exception = when {
    error is CancellationException -> error
    reason?.contains("unknown device") == true -> UnknownPhoneException(name)
    reason?.contains("too many") == true -> LaptopException("busy")
    else -> error
}

/** An open connection to a paired laptop. The message contract is in CONTRACT.md. */
class Laptop private constructor(
    val paired: PairedLaptop,
    private val endpoint: Endpoint?,
    private val connection: Connection,
) {
    /** iroh keeps its UDP ports open until all these objects are closed. */
    private val objects = listOfNotNull<AutoCloseable>(connection, endpoint).toMutableList()

    /** "direct" on the same network, "relay" when a server between the devices passes the data on. */
    val path: String
        get() = connection.paths().firstOrNull { it.isSelected }?.let { if (it.isRelay) "relay" else "direct" } ?: "none"

    /** Sends the sound while it is recorded. The text comes after the end of the sound. */
    suspend fun dictate(sound: ReceiveChannel<ByteArray>, test: Boolean = false): String =
        dictate({ sound }, test, null)

    private suspend fun dictate(sound: suspend () -> ReceiveChannel<ByteArray>, test: Boolean, pairing: Pairing?): String {
        val reply = sendSound(sound, test = test)
        if (reply.has("error")) throw LaptopException(reply.getString("error"))
        val text = reply.getString("text")
        pairing?.rememberRoute(paired.id, Tailscale.endpoint(reply.opt("tailscale")))
        return text
    }

    internal suspend fun sendSound(
        sound: suspend () -> ReceiveChannel<ByteArray>,
        take: String? = null,
        test: Boolean = false,
        onStop: () -> Unit = {},
    ): JSONObject = try {
        val (send, recv) = openStream()
        send.sendMessage(soundHeader(take, test))
        for (part in sound()) send.writeAll(part)
        send.finish()
        onStop()
        val reply = recv.reply(REPLY_MS, take) ?: throw NoTextException(
            paired.name,
            connectionLost = connection.closeReason() != null,
            // Not when the laptop closed the connection itself, because then it stops working on the text.
            laptopHasSound = connection.closeReason().let { it == null || it.contains("timed out") } && send.hasAllSound(),
        )
        reply
    } catch (error: Exception) {
        if (connection.closeReason()?.contains("unknown device") == true) throw UnknownPhoneException(paired.name)
        if (connection.closeReason()?.contains("too many") == true) throw LaptopException("busy")
        if (error is IrohException && connection.closeReason() != null) throw LostSoundException()
        throw error
    }

    /** Did the laptop confirm everything that was sent? This works also when the connection is lost. */
    private suspend fun SendStream.hasAllSound(): Boolean = try {
        withTimeoutOrNull(1_000) { stopped() == null } ?: false
    } catch (_: IrohException) {
        false
    }

    private suspend fun sendCode(code: String): PairedLaptop = try {
        val (send, recv) = openStream()
        send.sendMessage(JSONObject().put("code", code).put("name", Build.MODEL))
        send.finish()
        val reply = recv.reply(PAIR_MS) ?: throw NoAnswerException()
        paired.copy(name = cleanName(reply.getString("name")), tailscale = Tailscale.endpoint(reply.opt("tailscale")))
    } catch (error: Exception) {
        if (connection.closeReason()?.contains("code not valid") == true) throw OldCodeException()
        throw error
    }

    /**
     * Pairing nearby. The order protects from somebody in the middle: the phone shows its random number only after the
     * laptop sent its own, but it cannot change it any more. [isSame] shows the digits and returns the answer of the user.
     */
    private suspend fun compare(phoneId: String, isSame: suspend (String) -> Boolean): PairedLaptop = try {
        val (send, recv) = openStream()
        val random = newRandom()
        send.sendMessage(JSONObject().put("commit", commitOf(random)))
        val other = whileOpen { recv.message(PAIR_MS) }.getString("random")
        if (!RANDOM.matches(other)) throw NotPairedException()
        send.sendMessage(JSONObject().put("random", random))
        val digits = pairingDigits(phoneId, connection.remoteId().toString(), random, other)
        if (!whileOpen { isSame(digits) }) throw OtherDigitsException()
        send.sendMessage(JSONObject().put("name", Build.MODEL))
        val reply = whileOpen { recv.message(COMPARE_MS) }
        val laptop = PairedLaptop(cleanName(reply.getString("name")), reply.getString("ticket"),
            tailscale = Tailscale.endpoint(reply.opt("tailscale")))
        if (laptop.id != connection.remoteId().toString()) throw NotPairedException()
        laptop
    } catch (error: Exception) {
        throw when {
            error is CancellationException || error is OtherDigitsException -> error
            connection.closeReason() == null || connection.closeReason()!!.contains("not paired") -> NotPairedException()
            else -> LostPairingException()
        }
    }

    /**
     * Stops the work at once when the connection ends. Also when the laptop opens a stream: a stranger could fill the
     * memory of the phone with it.
     */
    private suspend fun <T> whileOpen(work: suspend () -> T): T = coroutineScope {
        val watches = listOf(
            launch {
                connection.closed()
                throw LostPairingException()
            },
            launch {
                objects += connection.acceptBi()
                throw NotPairedException()
            },
            launch {
                objects += connection.acceptUni()
                throw NotPairedException()
            },
        )
        work().also { watches.forEach { it.cancel() } }
    }

    internal suspend fun checkVersion(route: Boolean = false): JSONObject {
        val (send, recv) = openStream()
        send.sendMessage(JSONObject().put("v", 1).put("op", if (route) "routeInfo" else "libraryInfo"))
        send.finish()
        val reply = recv.reply(PAIR_MS)
        when {
            connection.closeReason()?.contains("unknown device") == true -> throw UnknownPhoneException(paired.name)
            connection.closeReason()?.contains("too many") == true || reply?.optString("error") == "busy" ->
                throw LaptopException("busy")
            reply?.optString("error") == "failed" -> throw LaptopException("update")
            reply?.optJSONArray("library")?.optInt(0) == 1 -> return reply
            else -> throw NoAnswerException()
        }
    }

    internal fun libraryError(error: Exception) = libraryFailure(connection.closeReason(), paired.name, error)

    internal suspend fun watchLibrary(): Nothing = try {
        whileOpen { kotlinx.coroutines.awaitCancellation() }
    } catch (error: Exception) {
        throw libraryError(error)
    }

    internal suspend fun openStream(): Pair<SendStream, RecvStream> {
        val stream = connection.openBi().also(objects::add)
        return Pair(stream.send().also(objects::add), stream.recv().also(objects::add))
    }

    private suspend fun SendStream.sendMessage(message: JSONObject) {
        val bytes = message.toString().toByteArray()
        writeAll(ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).array())
    }

    /** One message of several on the same stream. */
    private suspend fun RecvStream.message(timeMs: Long): JSONObject = withTimeoutOrNull(timeMs) {
        val size = ByteBuffer.wrap(readExact(4u)).int
        if (size !in 0..MAX_MESSAGE) throw NotPairedException()
        JSONObject(String(readExact(size.toUInt())))
    } ?: throw NotPairedException()

    /** Null when the connection ends or the time is over. */
    private suspend fun RecvStream.reply(timeMs: Long, take: String? = null): JSONObject? = try {
        if (take == null) withTimeoutOrNull(timeMs) { readToEnd(MAX_REPLY) }?.let { JSONObject(String(it)) }
        else withContext(Dispatchers.Default) { takeReply(take, ::readExact, ::readToEnd) }
    } catch (_: IrohException) {
        null
    }

    /** After a cancel the laptop throws the text away. It keeps the text when the connection only ends. */
    suspend fun close(cancelled: Boolean = false) = if (cancelled) end(1, "cancelled") else end(0, "")

    private suspend fun end(code: Long, reason: String) = withContext(NonCancellable) {
        connection.close(code, reason.toByteArray())
        endpoint?.shutdown()
        objects.forEach { it.close() }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        internal const val DIRECT_MS = 3_000L
        internal const val SHORT_MS = 2_000L
        internal const val RELAY_MS = 8_000L
        // Pairing nearby tries only once. With weak Wi-Fi the first packets can get lost.
        private const val NEAR_MS = 8_000L
        private const val PAIR_MS = 10_000L
        // On a slow laptop the cleanup of the text alone can take 30 seconds.
        private const val REPLY_MS = 120_000L
        private const val MAX_REPLY = 1_000_000u
        private const val MAX_MESSAGE = 4_096
        // The laptop ends the comparison after 120 seconds. It must always be the first.
        private const val COMPARE_MS = 130_000L
        private const val DICTATION = "only-whispers/dictation/1"
        private const val PAIRING = "only-whispers/pair/1"
        private const val PAIRING_NEAR = "only-whispers/pair-near/1"

        internal fun soundHeader(take: String?, test: Boolean) = JSONObject()
            .put("v", 1)
            .put("audio", "pcm_s16le")
            .put("rate", SAMPLE_RATE)
            .put("channels", 1)
            .put("language", "auto").apply {
                if (test) put("test", true)
                if (take != null) put("origin", "app").put("id", take).put("replyParts", 1)
            }

        /** The old answer starts with '{'. A part starts with a four-byte size. */
        internal suspend fun takeReply(
            id: String,
            read: suspend (UInt) -> ByteArray,
            end: suspend (UInt) -> ByteArray,
        ): JSONObject {
            var header = withTimeoutOrNull(REPLY_MS) { read(4u) } ?: throw NoAnswerException()
            if (header[0] == '{'.code.toByte()) {
                val rest = withTimeoutOrNull(REPLY_MS) { end(MAX_REPLY - 4u) } ?: throw NoAnswerException()
                val reply = strictReply(header + rest)
                if (reply.has("n") || reply.has("last")) throw NoAnswerException()
                if (!reply.has("error") && (reply.opt("id") != id || reply.opt("text") !is String)) throw NoAnswerException()
                return reply
            }
            val text = StringBuilder()
            var n = 0L
            while (true) {
                val size = librarySize(header)
                val part = strictReply(withTimeoutOrNull(30_000L) { read(size.toUInt()) } ?: throw NoAnswerException())
                val value = part.opt("text") as? String ?: throw NoAnswerException()
                if (part.opt("id") != id || part.opt("n") != n || value.isEmpty()) throw NoAnswerException()
                text.append(value)
                when (part.opt("last")) {
                    true -> {
                        val stored = part.opt("stored") as? Boolean ?: throw NoAnswerException()
                        if (part.opt("language") != "en" || part.length() != (if (stored) 6 else 7)) throw NoAnswerException()
                        if (!stored && part.opt("saveReason") !in listOf("history_off", "not_ready", "failed")) throw NoAnswerException()
                        if (withTimeoutOrNull(30_000L) { end(1u).isEmpty() } != true) throw NoAnswerException()
                        part.remove("n")
                        part.remove("last")
                        return part.put("text", text.toString())
                    }
                    false -> if (part.length() != 4) throw NoAnswerException()
                    else -> throw NoAnswerException()
                }
                n++
                header = withTimeoutOrNull(30_000L) { read(4u) } ?: throw NoAnswerException()
            }
        }

        /** Connects to the first laptop of the list that works. */
        suspend fun connect(context: Context, phoneKey: SecretKey, laptops: List<PairedLaptop>): Laptop =
            connect(context, phoneKey, laptops, DICTATION)

        private suspend fun keyboardEndpoint(context: Context, pairing: Pairing, laptops: List<PairedLaptop>): Endpoint {
            IrohAndroid.installAndroidContext(context.applicationContext)
            val relays = RelayMap.empty()
            laptops.mapNotNull { it.address.relayUrl() }.distinct().forEach { relays.insert(RelayConfig(it)) }
            return bind(pairing.phoneKey(), relays)
        }

        private suspend fun Endpoint.dial(path: KeyboardPath): Laptop? = try {
            val link = withTimeoutOrNull(path.timeout) { connect(path.address, DICTATION.toByteArray()) }
            link?.let { Laptop(path.computer, null, it) }
        } catch (_: IrohException) {
            null
        }

        private suspend fun Endpoint.probe(path: KeyboardPath): Boolean {
            val check = dial(path) ?: return false
            try {
                check.checkVersion()
                return true
            } catch (error: Exception) {
                // Desktop 0.1.80 understands dictation but rejects libraryInfo.
                return when (val reason = check.libraryError(error)) {
                    is LaptopException -> if (reason.code == "update") true else throw reason
                    is IrohException, is NoAnswerException -> false
                    else -> throw reason
                }
            } finally {
                check.close()
            }
        }

        internal suspend fun prepare(context: Context, ready: ReadyComputers) {
            val endpoint = keyboardEndpoint(context, Pairing(context), ready.laptops)
            try {
                ready.endpoint = endpoint
                ready.refresh { pc ->
                    keyboardRoute(listOf(pc), LaptopFinder::find, { Tailscale.available(context, it) },
                        { endpoint.probe(it) }) { path, _ -> path }
                }
            } finally {
                shutdown(endpoint)
            }
        }

        /** The receiver allows one stream. Even a ready computer needs a new connection. */
        internal suspend fun keyboard(
            context: Context,
            pairing: Pairing,
            laptops: List<PairedLaptop>,
            cancelled: () -> Boolean,
            useVoiceOrder: Boolean = false,
            mark: (String) -> Unit = {},
            start: suspend (PairedLaptop) -> ReceiveChannel<ByteArray>,
        ): String? {
            if (laptops.isEmpty()) return null
            suspend fun Endpoint.speak(path: KeyboardPath, stopChecks: suspend () -> Unit): String? {
                mark("dial")
                val laptop = dial(path) ?: return null
                mark("connected")
                var started = false
                try {
                    currentCoroutineContext().ensureActive()
                    path.computer.current(pairing.laptops())
                    mark("stream")
                    return laptop.dictate({
                        mark("header")
                        currentCoroutineContext().ensureActive()
                        stopChecks()
                        val current = path.computer.current(pairing.laptops())
                        started = true
                        start(current)
                    }, false, pairing)
                } catch (error: Exception) {
                    if (started || error !is LostSoundException && error !is IrohException) throw error
                    return null
                } finally {
                    laptop.close(cancelled = cancelled() || !started)
                }
            }
            // With a speech model on this phone the user need not wait so long for a computer.
            val deadline = SystemClock.elapsedRealtime() + if (PhoneSpeech.isReady) SHORT_MS else DIRECT_MS
            val saved = if (ReadyService.start(context)) {
                // A failed start allows a direct check. A pending start may still open the same connection.
                withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                    ReadyService.status.first { it != 0 }
                } ?: throw NoAnswerException()
                pairing.laptops()
            } else laptops
            val ready = ReadyService.computers(saved)
            if (ready != null) return ready.route(saved, deadline, useVoiceOrder) { path, stop -> ready.endpoint.speak(path, stop) }
            if (ReadyService.status.value == R.string.ready_offline) return null
            if (ReadyService.status.value == R.string.ready_paused) throw NoAnswerException()
            if (saved.isEmpty()) return null
            val endpoint = keyboardEndpoint(context, pairing, saved)
            try {
                return keyboardRoute(saved, LaptopFinder::find, { Tailscale.available(context, it) },
                    { endpoint.probe(it) }, useVoiceOrder) { path, stop -> endpoint.speak(path, stop) }
            } finally {
                shutdown(endpoint)
            }
        }

        internal suspend fun library(context: Context, pairing: Pairing, candidates: List<PairedLaptop>): Laptop {
            val key = pairing.phoneKey()
            val saved = pairing.laptops()
            val target = candidates.first().current(saved)
            val laptops = listOf(target) + candidates.drop(1).mapNotNull { candidate -> saved.find { it.id == candidate.id } }
            try {
                return connect(context, key, laptops, "only-whispers/library/1")
            } catch (error: Exception) {
                if (error !is NoConnectionException && error !is NoAnswerException) throw error
                // Check the requested computer for an old version only after trying all library routes.
                val probe = connect(context, key, listOf(target))
                try {
                    probe.checkVersion()
                    throw NoAnswerException()
                } finally {
                    probe.close()
                }
            }
        }

        /** Shows the laptop the code of its QR code. Returns the laptop with its name. */
        suspend fun pair(context: Context, phoneKey: SecretKey, laptop: PairedLaptop, code: String): PairedLaptop {
            val connection = connect(context, phoneKey, listOf(laptop), PAIRING)
            try {
                return connection.sendCode(code)
            } finally {
                connection.close()
            }
        }

        /**
         * Pairs with a laptop from the open search, only on the same network. [isSame] shows the 6 digits and returns
         * the answer of the user. [save] saves the laptop. Only then the laptop hears that it worked.
         */
        suspend fun pairNear(
            context: Context,
            phoneKey: SecretKey,
            laptop: PairedLaptop,
            isSame: suspend (String) -> Boolean,
            save: (PairedLaptop) -> Unit,
        ) {
            IrohAndroid.installAndroidContext(context.applicationContext)
            val connection = open(phoneKey, laptop, laptop.address, NEAR_MS, PAIRING_NEAR) ?: throw NoAnswerException()
            var saved = false
            try {
                save(connection.compare(phoneKey.public().toString(), isSame))
                saved = true
            } finally {
                if (saved) connection.end(0, "paired") else connection.close(cancelled = true)
            }
        }

        private suspend fun connect(
            context: Context,
            phoneKey: SecretKey,
            laptops: List<PairedLaptop>,
            protocol: String,
        ): Laptop {
            IrohAndroid.installAndroidContext(context.applicationContext)
            return tryRoutes(laptops, LaptopFinder::find, protocol == PAIRING, { Tailscale.available(context, it) }) { laptop, address, time, silence ->
                open(phoneKey, laptop, address, time, protocol, silence)
            }
        }

        // Only a connection attempt can fall back. Once a stream is open, a
        // missing reply must never repeat an action or send sound again.
        internal suspend fun <T : Any> tryRoutes(
            laptops: List<PairedLaptop>,
            find: suspend (List<String>) -> Map<String, String>,
            pairing: Boolean,
            vpn: (String) -> Boolean,
            attempt: suspend (PairedLaptop, EndpointAddr, Long, () -> Unit) -> T?,
        ): T {
            var silent: String? = null
            val ordered = laptops.sortedByDescending { it.selected }
            val ids = ordered.map { it.id }
            var found = find(ids)
            var early = ids.first() in found
            for ((index, laptop) in ordered.withIndex()) {
                // Discovery can finish early when the first laptop replies but then fails to connect.
                if (early && laptop.id !in found) {
                    val more = find(ids.drop(index))
                    early = laptop.id in more
                    found = found + more
                }
                val address = found[laptop.id]
                if (address != null) {
                    // Keep the search result separate. iroh can get stuck with several working addresses.
                    val direct = EndpointAddr(laptop.address.id(), null, listOf(address))
                    val onSilence = { if (silent == null && laptop.name != "") silent = laptop.name }
                    attempt(laptop, direct, DIRECT_MS, onSilence)?.let { return it }
                }
                val addresses = laptop.address.directAddresses().filterNot { Tailscale.shared(it.substringBefore(':')) }
                val relay = laptop.address.relayUrl()?.takeUnless { pairing }
                if (addresses.isNotEmpty() || relay != null) {
                    val saved = EndpointAddr(laptop.address.id(), relay, addresses)
                    attempt(laptop, saved, if (relay == null) DIRECT_MS else RELAY_MS) {}?.let { return it }
                }
                if (pairing) continue
                val endpoint = laptop.tailscale ?: continue
                if (!vpn(endpoint)) continue
                val remote = EndpointAddr(laptop.address.id(), null, listOf(endpoint))
                attempt(laptop, remote, RELAY_MS) {}?.let { return it }
            }
            throw silent?.let { NoConnectionException(it) } ?: NoAnswerException()
        }

        // This is the explicit connection check, never a background probe.
        // The receiver reports where the first packet of each connection arrived.
        internal suspend fun checkRoutes(context: Context, pairing: Pairing, chosen: PairedLaptop): Pair<Boolean, Boolean>? {
            val key = pairing.phoneKey()
            val laptop = connect(context, key, listOf(chosen))
            val reply = try {
                laptop.checkVersion(route = true)
            } catch (error: LaptopException) {
                // Only an explicit rejection from an older peer can use the legacy check.
                if (error.code == "update" && chosen.tailscale == null) return null
                throw error
            } finally {
                laptop.close()
            }
            val route = reply.optString("route")
            val target = Tailscale.endpoint(reply.opt("tailscale"))
            pairing.rememberRoute(chosen.id, target)
            if (route == "tailscale") return false to true
            if (route != "local") throw NoAnswerException()
            if (target == null || !Tailscale.available(context, target)) return true to false
            val address = EndpointAddr(chosen.address.id(), null, listOf(target))
            val probe = open(key, chosen, address, RELAY_MS, DICTATION) ?: return true to false
            return try {
                true to (probe.checkVersion(route = true).optString("route") == "tailscale")
            } catch (_: NoAnswerException) {
                true to false
            } finally {
                probe.close()
            }
        }

        /** Null when it does not work in time. [onSilence] runs only when nobody answers, not when the laptop refuses. */
        private suspend fun open(
            phoneKey: SecretKey,
            laptop: PairedLaptop,
            address: EndpointAddr,
            timeMs: Long,
            protocol: String,
            onSilence: () -> Unit = {},
        ): Laptop? {
            val relays = RelayMap.empty()
            address.relayUrl()?.let { relays.insert(RelayConfig(it)) }
            val endpoint = bind(phoneKey, relays)
            var connection: Connection? = null
            try {
                connection = withTimeout(timeMs) { endpoint.connect(address, protocol.toByteArray()) }
                return Laptop(laptop, endpoint, connection)
            } catch (_: TimeoutCancellationException) {
                onSilence()
                return null
            } catch (_: IrohException) {
                return null
            } finally {
                if (connection == null) shutdown(endpoint)
            }
        }

        private suspend fun bind(phoneKey: SecretKey, relays: RelayMap) = Endpoint.bind(
            EndpointOptions(
                preset = presetMinimal(),
                secretKey = phoneKey.toBytes(),
                relayMode = if (relays.isEmpty()) RelayMode.disabled() else RelayMode.custom(relays),
            ),
        )

        // This takes 3 seconds when nobody answers. Do not wait for it.
        private fun shutdown(endpoint: Endpoint) {
            CoroutineScope(Dispatchers.IO).launch { endpoint.use { it.shutdown() } }
        }
    }
}
