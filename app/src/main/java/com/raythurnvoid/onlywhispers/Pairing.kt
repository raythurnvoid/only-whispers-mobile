package com.raythurnvoid.onlywhispers

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import computer.iroh.IrohException
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** The ticket holds the ID, the relay and the addresses of the laptop. */
data class PairedLaptop(
    val name: String,
    private val ticket: String,
    val selected: Boolean = false,
    val nickname: String = "",
    val tailscale: String? = null,
    val keyboard: Boolean = selected,
    val voiceRank: Int? = null,
) {
    val address: EndpointAddr by lazy { EndpointTicket.fromString(ticket).endpointAddr() }
    val id: String by lazy { address.id().toString() }
    val label: String get() = nickname.ifEmpty { name }

    // Home can stay open while a hello or keyboard reply updates this route.
    fun current(list: List<PairedLaptop>): PairedLaptop =
        list.firstOrNull { it.id == id } ?: throw UnknownPhoneException(name)

    fun toJson(): JSONObject = JSONObject().put("name", name).put("ticket", ticket)
        .put("selected", selected).put("keyboard", keyboard).put("nickname", nickname).put("tailscale", tailscale)
        .put("voiceRank", voiceRank)

    companion object {
        internal fun fromJson(item: JSONObject, first: Boolean) = PairedLaptop(
            item.getString("name"), item.getString("ticket"), item.optBoolean("selected", first),
            item.optString("nickname"), Tailscale.endpoint(item.opt("tailscale")),
            item.optBoolean("keyboard", item.optBoolean("selected", first)),
            item.optInt("voiceRank", -1).takeIf { it >= 0 },
        )
    }
}

// Until the user picks a priority in Maranza, keep the current keyboard choice.
internal fun List<PairedLaptop>.voiceOrder() = if (any { it.voiceRank != null })
    sortedBy { it.voiceRank ?: Int.MAX_VALUE } else sortedByDescending { it.keyboard }

/** The laptop and the one-time code in a QR code, or null when it is not a QR code of Only Whispers. */
fun readQrCode(text: String): Pair<PairedLaptop, String>? {
    val (ticket, code) = QR_CODE.matchEntire(text)?.destructured ?: return null
    return try {
        EndpointTicket.fromString(ticket)
        PairedLaptop("", ticket) to code
    } catch (_: IrohException) {
        null
    }
}

private val QR_CODE = Regex("onlywhispers://pair#([a-z0-9]+)\\.([0-9a-f]{32})")

/** The name comes from another device. */
fun cleanName(name: String): String = name.replace(Regex("\\p{C}"), "").trim().take(60).ifEmpty { "Laptop" }

/** The phone could not write the laptop or its own key. */
class NotSavedException : Exception()

/** The key of this phone and the paired laptops. Android's key store encrypts both. */
class Pairing(context: Context) {
    private val saved = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)

    /** The laptop knows the phone by the public half of this key. It is made once and never leaves the phone. */
    fun phoneKey(): SecretKey {
        read("phone")?.let { return SecretKey.fromBytes(it) }
        return SecretKey.generate().also { if (!write("phone", it.toBytes())) throw NotSavedException() }
    }

    /** A manual choice sets both. Automatic keyboard changes leave Home alone. */
    fun laptops(): List<PairedLaptop> {
        val list = JSONArray(String(read("laptops") ?: return emptyList()))
        return List(list.length()) { index ->
            val item = list.getJSONObject(index)
            // Lists from before Home had no selection. Preserve their order on first use.
            PairedLaptop.fromJson(item, index == 0)
        }
    }

    /** A laptop that is in the list already gets its new name and addresses. */
    fun add(laptop: PairedLaptop) = synchronized(saved) {
        val list = laptops()
        val old = list.find { it.id == laptop.id }
        val rank = old?.voiceRank ?: list.mapNotNull { it.voiceRank }.maxOrNull()?.plus(1)
        val fresh = laptop.copy(selected = list.isEmpty() || old?.selected == true, voiceRank = rank,
            keyboard = list.isEmpty() || old?.keyboard == true, nickname = old?.nickname.orEmpty())
        if (!save(listOf(fresh) + list.filter { it.id != laptop.id })) throw NotSavedException()
    }

    // The keyboard and Home can learn a route while the user changes the list.
    // Always update the current entry. Never restore a removed laptop.
    fun rememberRoute(id: String, route: String?) = synchronized(saved) {
        if (route == null) return
        val list = laptops()
        val laptop = list.find { it.id == id } ?: return
        if (laptop.tailscale != route) save(list.map { if (it === laptop) it.copy(tailscale = route) else it })
    }

    internal fun setVoiceOrder(expected: List<PairedLaptop>, order: IntArray): Boolean = synchronized(saved) {
        val saved = laptops()
        val current = saved.voiceOrder()
        if (order.sorted() != current.indices.toList() || expected.size != current.size) return false
        if (current.indices.any { current[it].id != expected[it].id || current[it].label != expected[it].label }) return false
        val ranks = order.mapIndexed { rank, index -> current[index].id to rank }.toMap()
        save(saved.map { it.copy(voiceRank = ranks.getValue(it.id)) })
    }

    fun select(id: String, automatic: Boolean = false): Boolean = synchronized(saved) {
        val list = laptops()
        if (list.none { it.id == id }) return false
        if (automatic) return save(list.map { it.copy(keyboard = it.id == id) })
        val chosen = list.map { it.copy(selected = it.id == id, keyboard = it.id == id) }.sortedByDescending { it.selected }
        if (!save(chosen)) return false
        // Selecting the same computer again also supersedes earlier checks.
        ReadyService.current?.changed(chosen, manual = true)
        true
    }

    fun rename(id: String, nickname: String): Boolean = synchronized(saved) {
        save(laptops().map { if (it.id == id) it.copy(nickname = if (nickname.isBlank()) "" else cleanName(nickname)) else it })
    }

    fun remove(id: String): Boolean = synchronized(saved) {
        val remaining = laptops().filter { it.id != id }
        save(if (remaining.size == 1) listOf(remaining.first().copy(selected = true, keyboard = true)) else remaining)
            .also { removed -> if (removed) changeWords { it.remove(id) } }
    }

    /** Words from maranza-type that this computer does not have yet. */
    internal fun words(laptop: PairedLaptop): List<String> {
        val words = JSONObject(String(read("words") ?: return emptyList())).optJSONArray(laptop.id) ?: return emptyList()
        return List(words.length()) { words.getString(it) }
    }

    /** Keeps the word for every paired computer. */
    internal fun addWord(word: String): Boolean = synchronized(saved) {
        val laptops = laptops()
        if (laptops.isEmpty() || !validSpelling(word, batch = false)) return false
        changeWords { all -> for (laptop in laptops) all.put(laptop.id, JSONArray((words(laptop) + word).distinct())) }
    }

    internal fun removeWords(laptop: PairedLaptop, sent: List<String>) = synchronized(saved) {
        val left = words(laptop) - sent.toSet()
        changeWords { if (left.isEmpty()) it.remove(laptop.id) else it.put(laptop.id, JSONArray(left)) }
    }

    private fun changeWords(change: (JSONObject) -> Unit): Boolean =
        write("words", JSONObject(read("words")?.let(::String) ?: "{}").also(change).toString().toByteArray())

    private fun save(laptops: List<PairedLaptop>): Boolean =
        write("laptops", JSONArray(laptops.map { it.toJson() }).toString().toByteArray())

    private fun read(name: String): ByteArray? {
        val bytes = Base64.decode(saved.getString(name, null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, storeKey(), GCMParameterSpec(128, bytes, 0, 12))
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }

    /** False when the phone cannot write, for example because its storage is full. */
    private fun write(name: String, value: ByteArray): Boolean {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, storeKey())
        val bytes = cipher.iv + cipher.doFinal(value)
        val old = saved.getString(name, null)
        return saved.edit().putString(name, Base64.encodeToString(bytes, Base64.NO_WRAP)).commit().also { written ->
            // Android keeps the new value in memory until the app ends. Take it back, so that the list shows what is saved.
            if (!written) saved.edit().putString(name, old).commit()
        }
    }

    private fun storeKey(): java.security.Key {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey("pairing", null)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder("pairing", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }
}
