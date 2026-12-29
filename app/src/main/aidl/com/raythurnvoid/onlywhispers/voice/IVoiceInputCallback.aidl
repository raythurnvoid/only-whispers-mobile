// SPDX-License-Identifier: MIT
package com.raythurnvoid.onlywhispers.voice;

import android.os.ParcelFileDescriptor;

oneway interface IVoiceInputCallback {
    /**
     * The computer waits for the sound: open the microphone now. Write 16 kHz, 16-bit, mono sound without a header.
     * Close the pipe to stop. Then onText or onProblem follows.
     */
    void onListen(in ParcelFileDescriptor sound, String computer);
    /** The text as the computer wrote it, without control characters. */
    void onText(String text);
    /** No computer answered. Nothing was recorded. */
    void onNoComputer();
    /** The first line of the message is the title. */
    void onProblem(String message, boolean canSayAgain);
}
