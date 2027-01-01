package com.raythurnvoid.onlywhispers

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

internal class ModelUnavailableException : Exception()

/** What the user reads when a connection or a dictation does not work. It says what to do next. The first line is the title. */
fun Context.problemText(error: Exception): String = when (error) {
    is MicrophoneException -> getString(R.string.microphone_failed)
    is NoConnectionException -> getString(R.string.no_connection, error.laptop)
    is UnknownPhoneException -> getString(R.string.unknown_phone, error.laptop)
    is OldCodeException -> getString(R.string.old_code)
    is NotSavedException -> getString(R.string.not_saved)
    is NotPairedException -> getString(R.string.not_paired_now)
    is OtherDigitsException -> getString(R.string.other_digits)
    is LostPairingException -> getString(R.string.lost_pairing)
    is LostSoundException -> getString(R.string.lost_say_again)
    is NoTextException -> getString(
        if (error.connectionLost && error.laptopHasSound) R.string.lost_text_is_there else R.string.lost_look_for_text,
        error.laptop,
    )
    is ModelUnavailableException -> getString(R.string.model_unavailable)
    is PhoneSpeechException -> getString(R.string.failed)
    is LaptopException -> when (error.code) {
        "no_speech" -> getString(R.string.no_speech)
        "busy" -> getString(R.string.busy)
        else -> getString(R.string.failed)
    }
    else -> getString(if (localNetworkAllowed()) R.string.no_answer else R.string.no_network)
}

/** False when the user must do something else first, or when the text is there already. */
fun Context.canSayAgain(error: Exception): Boolean = when (error) {
    is UnknownPhoneException, is ModelUnavailableException -> false
    // These need no computer, so no network either.
    is MicrophoneException, is PhoneSpeechException -> true
    is NoTextException -> !error.connectionLost || !error.laptopHasSound
    else -> localNetworkAllowed()
}

/** Only Android 17 and newer ask for the local network. */
fun Context.localNetworkAllowed(): Boolean = Build.VERSION.SDK_INT < 37 ||
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
