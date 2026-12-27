package com.raythurnvoid.onlywhispers

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

/** The random number of one side in "Pairing nearby" (CONTRACT.md): 16 random bytes as small hex letters. */
internal val RANDOM = Regex("[0-9a-f]{32}")

@OptIn(ExperimentalStdlibApi::class)
internal fun newRandom(): String = ByteArray(16).also(SecureRandom()::nextBytes).toHexString()

/** Hides the random number until the laptop has sent its own. */
@OptIn(ExperimentalStdlibApi::class)
internal fun commitOf(random: String): String = sha256(random).toHexString()

/**
 * The 6 digits on both screens. They hold the IDs of both devices, so with somebody in the middle each side has other
 * digits. The IDs must come from the connection, never from a message.
 */
internal fun pairingDigits(phoneId: String, laptopId: String, phoneRandom: String, laptopRandom: String): String {
    val hash = sha256("only-whispers/pair-near/1 $phoneId $laptopId $phoneRandom $laptopRandom")
    return (ByteBuffer.wrap(hash).int.toUInt() % 1_000_000u).toString().padStart(6, '0')
}

private fun sha256(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
