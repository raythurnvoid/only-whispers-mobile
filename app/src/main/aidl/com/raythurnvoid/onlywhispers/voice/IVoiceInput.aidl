// SPDX-License-Identifier: MIT
package com.raythurnvoid.onlywhispers.voice;

import com.raythurnvoid.onlywhispers.voice.IVoiceInputCallback;
import android.os.Bundle;

/**
 * For the maranza-type keyboard. The keyboard records, Only Whispers sends the sound to the computer.
 * No call is oneway: Android could deliver a start before an earlier cancel.
 */
interface IVoiceInput {
    /** The keyboard is open: check the computers now, so a tap on the microphone finds one at once. */
    void prepare();
    /** Finds a computer. One of onListen, onNoComputer and onProblem follows. */
    void start(IVoiceInputCallback callback);
    /** The computer throws the sound and the text away. No more calls follow. */
    void cancel();
    /** Display names in priority order and a revision for this list. No pairing details. */
    Bundle computers();
    /** Positions in the list above, first choice first. Applies to the next dictation. */
    boolean setComputerOrder(String revision, in int[] order);
    /** Adds a word to the Dictionary of the paired computers, now or when one is reachable. False: not accepted. */
    boolean addWord(String word);
}
