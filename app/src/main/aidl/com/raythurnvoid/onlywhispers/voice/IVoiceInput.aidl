// SPDX-License-Identifier: MIT
package com.raythurnvoid.onlywhispers.voice;

import com.raythurnvoid.onlywhispers.voice.IVoiceInputCallback;

/** For the maranza-type keyboard. The keyboard records, Only Whispers sends the sound to the computer. */
interface IVoiceInput {
    /** The keyboard is open: check the computers now, so a tap on the microphone finds one at once. */
    oneway void prepare();
    /** Finds a computer. One of onListen, onNoComputer and onProblem follows. */
    void start(IVoiceInputCallback callback);
    /** The computer throws the sound and the text away. No more calls follow. */
    oneway void cancel();
}
