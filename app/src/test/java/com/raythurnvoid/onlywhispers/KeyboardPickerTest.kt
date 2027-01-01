package com.raythurnvoid.onlywhispers

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.ListPopupWindow
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CompletableFuture
import javax.crypto.spec.SecretKeySpec

// Exercise the real read, select and save paths with an in-memory test key.
@Implements(value = Pairing::class, isInAndroidSdk = false)
class TestKey {
    @Implementation fun storeKey(): java.security.Key = SecretKeySpec(ByteArray(16), "AES")
}

@Implements(value = Recorder::class, isInAndroidSdk = false)
internal class TestRecorder {
    @RealObject lateinit var recorder: Recorder
    private val sound = Channel<ByteArray>(Channel.UNLIMITED)
    private var take: TakeSound? = null
    @Implementation fun start(scope: CoroutineScope, take: TakeSound?): ReceiveChannel<ByteArray> {
        starts++
        last = this
        this.take = take
        take?.started = true
        ReflectionHelpers.getField<(Float, Float) -> Unit>(recorder, "onSound")(0f, 0f)
        return sound
    }
    @Implementation fun stop() {
        ReflectionHelpers.setField(recorder, "isStopped", true)
        take?.end()
        sound.close()
    }
    fun hear(part: ByteArray) {
        take?.add(part)
        sound.trySend(part)
    }
    fun fail() {
        ReflectionHelpers.setField(recorder, "isStopped", true)
        val error = MicrophoneException(IllegalStateException())
        take?.end(error)
        sound.close(error)
    }
    companion object {
        var starts = 0
        lateinit var last: TestRecorder
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], instrumentedPackages = ["com.raythurnvoid.onlywhispers"], shadows = [TestKey::class, TestRecorder::class])
class KeyboardPickerTest {
    private val controller = Robolectric.buildService(DictationKeyboard::class.java).create()
    private val keyboard = controller.get()
    private val view = keyboard.onCreateInputView()
    private val clock = shadowOf(Looper.getMainLooper())
    private val field = EditorInfo().apply { packageName = "notes"; fieldId = 1; inputType = InputType.TYPE_CLASS_TEXT }
    private val inserts = mutableListOf<String>()
    private var backs = 0
    private val pairing = Pairing(keyboard)
    private val state = keyboard.getSharedPreferences("keyboard", Context.MODE_PRIVATE)
    private val popup get() = ReflectionHelpers.getField<ListPopupWindow>(keyboard, "picker")
    private val list get() = popup.listView!!
    private val host = Robolectric.buildActivity(android.app.Activity::class.java).setup()
    private val service = Robolectric.buildService(ReadyService::class.java).create()
    private val status get() = view.findViewById<TextView>(R.id.status).text.toString()
    private val computer get() = view.findViewById<Button>(R.id.computer).text.toString()
    private val starts get() = TestRecorder.starts
    private val speech get() = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    private val checks = mutableListOf<CompletableDeferred<PairedLaptop?>>()
    private val discards = mutableListOf<Boolean>()

    private fun pc(name: String): PairedLaptop {
        val address = EndpointAddr(SecretKey.generate().public(), null, listOf("192.0.2.5:42158"))
        return PairedLaptop(name, EndpointTicket.fromAddr(address).toString())
    }

    private val studio = pc("Studio")
    private val office = pc("Office")

    private fun checksForMenu(check: suspend (PairedLaptop) -> KeyboardPath? = { KeyboardPath(it, it.address, 500) }) {
        host.get().setContentView(view)
        val prepare: suspend (Context, ReadyComputers) -> Unit = { _, computers -> computers.refresh(check) }
        ReflectionHelpers.setField(service.get(), "prepare", prepare)
        service.get().onStartCommand(Intent(), 0, 1)
        clock.idle()
    }

    private fun open(paired: Boolean = true) {
        TestRecorder.starts = 0
        // Android's side of the keyboard: count how often it goes back to the keyboard before.
        val type = Class.forName("com.android.internal.inputmethod.IInputMethodPrivilegedOperations")
        val android = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            if (method.name == "switchToPreviousInputMethod") backs++
            @Suppress("UNCHECKED_CAST")
            (args?.lastOrNull() as? CompletableFuture<Any?>)?.complete(if (method.name.startsWith("switchTo")) true else null)
            null
        }
        ReflectionHelpers.callInstanceMethod<Unit>(ReflectionHelpers.getField(keyboard, "mPrivOps"), "set",
            ReflectionHelpers.ClassParameter(type, android))
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO)
        if (paired) {
            pairing.add(studio)
            pairing.add(office)
        }
        val connection = object : BaseInputConnection(view, true) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean = inserts.add(text.toString())
        }
        ReflectionHelpers.setField(keyboard, "mInputEditorInfo", field)
        ReflectionHelpers.setField(keyboard, "mDecorViewVisible", true)
        ReflectionHelpers.setField(keyboard, "mStartedInputConnection", connection)
        val connect: suspend (Context, Pairing, List<PairedLaptop>, () -> Boolean,
            suspend (PairedLaptop) -> ReceiveChannel<ByteArray>) -> String? = { _, _, laptops, cancelled, start ->
            val winner = if (laptops.isEmpty()) null else CompletableDeferred<PairedLaptop?>().also(checks::add).await()
            if (winner == null) null else {
                val sound = start(winner)
                try {
                    for (part in sound) error("fake audio only")
                    "Finished"
                } finally {
                    discards += cancelled()
                }
            }
        }
        ReflectionHelpers.setField(keyboard, "connect", connect)
        keyboard.onStartInput(field, false)
        keyboard.onStartInputView(field, false)
        clock.idle()
    }

    private fun tap(id: Int) {
        val button = view.findViewById<Button>(id)
        assertEquals(View.VISIBLE, button.visibility)
        assertTrue(button.isEnabled)
        button.performClick()
        clock.idle()
    }

    private fun row(index: Int) {
        val item = list.adapter.getView(index, null, list)
        list.performItemClick(item, index, list.adapter.getItemId(index))
        clock.idle()
    }

    private fun finish(index: Int, winner: PairedLaptop?) {
        checks[index].complete(winner)
        clock.idle()
    }

    private fun waitForButton() = clock.idleFor(Duration.ofMillis(650))

    @Test fun pickSaveAndDismissBeforeAnyRecording() {
        open()
        checksForMenu()
        assertEquals("Checking…", status)
        assertEquals(View.INVISIBLE, view.findViewById<View>(R.id.wave).visibility)
        assertEquals(View.INVISIBLE, view.findViewById<View>(R.id.stop).visibility)
        tap(R.id.computer)
        finish(0, studio)
        assertEquals("no mic while picking", 0, starts)
        row(1)
        assertEquals("saved the tapped computer", office.id, pairing.laptops().single { it.selected }.id)
        tap(R.id.computer)
        tap(R.id.computer)
        finish(1, studio)
        assertEquals("old completion cannot start a mic", 0, starts)
        finish(2, office)
        assertEquals("Using Office", computer)
        assertEquals("Listening", status)
        assertEquals(1, starts)
        tap(R.id.stop)
        clock.idleFor(Duration.ofMillis(120))
        assertEquals("Stop works immediately", listOf("Finished"), inserts)
    }

    @Test fun fallbackSameChoiceKeepAndDiscard() {
        open()
        checksForMenu()
        finish(0, office)
        assertEquals(studio.id, pairing.laptops().single { it.selected }.id)
        tap(R.id.computer)
        row(1)
        assertEquals(office.id, pairing.laptops().single { it.selected }.id)
        assertEquals(1, starts)
        tap(R.id.computer)
        row(1)
        row(0)
        assertEquals("Using Office", computer)
        tap(R.id.computer)
        row(1)
        waitForButton()
        assertEquals("Office", state.getString("computer", null))
        row(1)
        assertEquals(listOf(true), discards)
        assertFalse("the discarded take has no computer", state.contains("computer"))
        assertEquals("no second mic during recheck", 1, starts)
        finish(1, studio)
        assertEquals(2, starts)
        assertEquals("Using Studio", computer)
        tap(R.id.cancel)
        assertEquals(listOf(true, true), discards)
        assertTrue(inserts.isEmpty())
    }

    @Test fun disconnectedAndPendingAreDisabledAndBackDoesNotEndSpeech() {
        open()
        val third = pc("Attic")
        pairing.add(third)
        val pending = CompletableDeferred<KeyboardPath?>()
        checksForMenu { when (it.id) {
            studio.id -> KeyboardPath(it, it.address, 500)
            third.id -> null
            else -> pending.await()
        } }
        finish(0, studio)
        val stop = view.findViewById<View>(R.id.stop)
        val bounds = listOf(view.height, stop.top, stop.bottom)
        tap(R.id.computer)
        assertEquals("popup keeps keyboard and Stop in place", bounds, listOf(view.height, stop.top, stop.bottom))
        assertEquals(listOf("Studio · Current", "Office · Checking…", "Attic · Disconnected"),
            (0 until list.count).map { list.getItemAtPosition(it) })
        for (index in 1..2) {
            assertFalse("only verified computers can be chosen", list.adapter.isEnabled(index))
            row(index)
            assertEquals(3, list.count)
        }
        pending.complete(KeyboardPath(office, office.address, 500))
        clock.idle()
        assertTrue("newly connected row updates while open", list.adapter.isEnabled(1))
        val menu = popup
        val keys = KeyEvent.DispatcherState()
        assertTrue(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK).dispatch(keyboard, keys, keyboard))
        KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK).dispatch(keyboard, keys, keyboard)
        assertFalse(menu.isShowing)
        assertEquals("Listening", status)
        assertTrue(discards.isEmpty())
        tap(R.id.computer)
        tap(R.id.stop)
        assertEquals(listOf("Finished"), inserts)
    }

    @Test fun windowBackDismissesOnlyTheListOrRestartQuestion() {
        ShadowApplication.setEnableOnBackInvokedCallback(true)
        open()
        checksForMenu()
        val connection = keyboard.currentInputConnection
        // The test keyboard window keeps its callbacks until Android attaches a host.
        val callbacks = ReflectionHelpers.getField<List<android.util.Pair<OnBackInvokedCallback, Int>>>(
            keyboard.window.onBackInvokedDispatcher, "mCallbacks")
        val original = callbacks.toList()
        fun dismissWithBack() {
            val menu = popup
            assertTrue(menu.isShowing)
            val back = callbacks.singleOrNull { it.second == OnBackInvokedDispatcher.PRIORITY_OVERLAY }
            assertNotNull("The keyboard window must handle Back while the list is open", back)
            back!!.first.onBackInvoked()
            clock.idle()
            assertFalse(menu.isShowing)
            assertEquals(original, callbacks)
            assertSame(connection, keyboard.currentInputConnection)
        }
        tap(R.id.computer)
        dismissWithBack()
        finish(0, studio)
        assertEquals("no mic until the new check answers", 0, starts)
        finish(1, studio)
        for (confirm in listOf(false, true)) {
            tap(R.id.computer)
            if (confirm) {
                row(1)
                assertEquals(keyboard.getString(R.string.keep_recording), list.getItemAtPosition(0))
            }
            dismissWithBack()
            assertEquals("Listening", status)
            assertEquals(2, checks.size)
            assertEquals(1, starts)
            assertTrue(discards.isEmpty())
            assertTrue(inserts.isEmpty())
        }
        tap(R.id.computer)
        tap(R.id.cancel)
        assertEquals(original, callbacks)
        assertEquals(listOf(true), discards)
    }

    @Test fun reconnectDuringLongSpeechAllowsConfirmedRestart() {
        open()
        val checked = mutableListOf<String>()
        var online = false
        checksForMenu {
            checked += it.name
            if (it.id == office.id && !online) null else KeyboardPath(it, it.address, 500)
        }
        val take = MainScope().launch {
            ReadyService.current!!.route(pairing.laptops()) { route, start ->
                start()
                checks[0].complete(route.computer)
                awaitCancellation()
            }
        }
        try {
            clock.idleFor(Duration.ofSeconds(46))
            assertEquals("no periodic check during speech", 2, checked.size)
            online = true
            tap(R.id.computer)
            assertEquals("refresh only the alternative", listOf("Office"), checked.drop(2))
            assertTrue("the live computer still shows ready", list.adapter.isEnabled(0))
            assertTrue(list.adapter.isEnabled(1))
            row(1)
            waitForButton()
            row(1)
            assertEquals(listOf(true), discards)
            take.cancel()
            finish(1, office)
            assertEquals("Using Office", computer)
            tap(R.id.cancel)
        } finally {
            take.cancel()
        }
    }

    private val routing = MainScope()
    private fun coldTap() = routing.async {
        Laptop.keyboard(keyboard, pairing, listOf(studio), { false }) { error("no mic without a probe") }
    }

    @Test fun coldStartFailureWakesTheTapImmediately() {
        pairing.add(studio)
        val tap = coldTap()
        clock.idle()
        assertFalse(tap.isCompleted)
        // Removing the pair stops the direct path before it opens a real endpoint.
        pairing.remove(studio.id)
        val checks = shadowOf(service.get())
        checks.setThrowInStartForeground(SecurityException())
        service.get().onStartCommand(Intent(), 0, 1)
        clock.idle()
        assertTrue(checks.isStoppedBySelf)
        assertTrue("release the tap as soon as foreground start fails", tap.isCompleted && !tap.isCancelled)
    }

    @Test fun coldStartIgnoresTheLastFailure() {
        ReadyService.status.value = R.string.ready_failed
        val tap = coldTap()
        clock.idle()
        assertFalse("wait for this start, not the last failure", tap.isCompleted)
    }

    @Test fun coldStartAndPendingProbeShareOneDeadline() {
        pairing.add(studio)
        val deadline = SystemClock.elapsedRealtime() + Laptop.DIRECT_MS
        val tap = coldTap()
        clock.idleFor(Duration.ofSeconds(2))
        checksForMenu { awaitCancellation() }
        val remaining = deadline - SystemClock.elapsedRealtime()
        clock.idleFor(Duration.ofMillis(remaining - 1))
        assertEquals(deadline - 1, SystemClock.elapsedRealtime())
        assertFalse("use the remaining time for a reply", tap.isCompleted)
        clock.idleFor(Duration.ofMillis(1))
        assertEquals(deadline, SystemClock.elapsedRealtime())
        assertTrue("startup and pending checks share three seconds", tap.isCompleted && !tap.isCancelled)
    }

    @Test fun aReadyPhoneModelShortensTheWait() {
        pairing.add(studio)
        checksForMenu { awaitCancellation() }
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.READY)
        try {
            val tap = coldTap()
            clock.idleFor(Duration.ofMillis(1_999))
            assertFalse("the computer has two seconds", tap.isCompleted)
            clock.idleFor(Duration.ofMillis(1))
            assertTrue("then the phone goes on", tap.isCompleted && !tap.isCancelled)
        } finally {
            PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.NONE)
        }
        val tap = coldTap()
        clock.idleFor(Duration.ofMillis(2_999))
        assertFalse("three seconds without the model", tap.isCompleted)
        clock.idleFor(Duration.ofMillis(1))
        assertTrue(tap.isCompleted && !tap.isCancelled)
    }

    @Test fun coldStartWithoutAReplyDoesNotSkipTheProbe() {
        pairing.add(studio)
        var failure: Throwable? = null
        coldTap().invokeOnCompletion { failure = it }
        clock.idleFor(Duration.ofMillis(Laptop.DIRECT_MS))
        assertTrue("no second check or speech before startup replies", failure is NoAnswerException)
    }

    @Test fun unavailableChecksDoNotLeaveThePickerWaiting() {
        open()
        host.get().setContentView(view)
        clock.idle()
        finish(0, studio)
        tap(R.id.computer)
        assertEquals(2, list.count)
        for (index in 0..1) {
            assertTrue("no background service", list.getItemAtPosition(index).toString().endsWith(" · Unavailable"))
            assertFalse(list.adapter.isEnabled(index))
        }
        tap(R.id.cancel)
    }

    @Test fun removedPairCannotBeSelected() {
        open()
        checksForMenu()
        tap(R.id.computer)
        val old = list.adapter.getView(0, null, list)
        pairing.add(pc("Third"))
        pairing.remove(studio.id)
        clock.idle()
        assertFalse(pairing.laptops().any { it.selected })
        list.performItemClick(old, 0, 0)
        assertFalse(pairing.laptops().any { it.selected || it.id == studio.id })
        assertFalse((0 until list.count).any { list.getItemAtPosition(it).toString().startsWith("Studio") })
        tap(R.id.cancel)
        finish(0, studio)
        assertEquals(0, starts)
    }

    @Suppress("DEPRECATION")
    private fun service(local: Boolean, system: Boolean = true) {
        val name = if (local) ComponentName("com.google.android.as", "com.google.android.apps.miphone.aiai.app.AiAiSpeechRecognitionService")
        else ComponentName("com.google.android.tts", "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService")
        val pm = shadowOf(keyboard.packageManager)
        val intent = Intent(RecognitionService.SERVICE_INTERFACE)
        val info = ServiceInfo().apply {
            packageName = name.packageName
            this.name = name.className
            exported = true
            applicationInfo = ApplicationInfo().apply {
                packageName = name.packageName
                flags = ApplicationInfo.FLAG_INSTALLED
                if (system) flags = flags or ApplicationInfo.FLAG_SYSTEM
            }
        }
        pm.addResolveInfoForIntentNoDefaults(intent, ResolveInfo().apply { serviceInfo = info })
        val actual = keyboard.packageManager.queryIntentServices(intent, 0).single { it.serviceInfo.name == name.className }
        assertEquals(system, actual.serviceInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
        if (local) ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
    }

    private fun supported(local: Boolean, language: String = "en-US") {
        val result = RecognitionSupport.Builder()
        if (local) result.addInstalledOnDeviceLanguage(language) else result.addOnlineLanguage(language)
        speech.triggerSupportResult(result.build())
        clock.idle()
    }

    private fun result(service: ShadowSpeechRecognizer) {
        service.triggerOnResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("One result")) })
    }

    @Test fun allOfflineUsesInstalledGoogleAndOnlyOneFinalText() {
        service(true)
        open()
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        finish(0, null)
        assertEquals("Checking Google speech…", status)
        assertNull(speech.lastRecognizerIntent)
        supported(true)
        assertNotNull(speech.lastRecognizerIntent)
        assertEquals("Google on device", computer)
        assertEquals("Starting…", status)
        speech.triggerOnReadyForSpeech(Bundle())
        assertEquals("Listening", status)
        tap(R.id.stop)
        assertEquals("Stop works immediately", "Writing…", status)
        result(speech)
        result(speech)
        clock.idle()
        assertEquals(listOf("One result"), inserts)
        assertTrue(speech.isDestroyed)
        assertEquals(0, starts)
    }

    private fun words(text: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

    /** Google ended early with some words, after maranza-type opened this keyboard. */
    private fun part() {
        service(true)
        maranzaFoundNothing()
        open(false)
        googleHears("Tomorrow morning")
        speech.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        clock.idle()
        assertEquals("the text comes at once", listOf("Tomorrow morning"), inserts)
        assertEquals("Google heard only part of this", status)
        assertEquals("time to read it", 0, backs)
    }

    private fun afterThePart(times: Int) {
        clock.idleFor(Duration.ofSeconds(20))
        assertEquals("the text comes once", listOf("Tomorrow morning"), inserts)
        assertEquals("the keyboard went back", times, backs)
    }

    @Test fun aPartStaysReadableAndThenGoesBack() {
        part()
        clock.idleFor(Duration.ofMillis(3_900))
        assertEquals("still readable", 0, backs)
        clock.idleFor(Duration.ofMillis(200))
        assertEquals("the wait ends", 1, backs)
        afterThePart(1)
    }

    @Test fun aPartWithoutMaranzaStays() {
        service(true)
        open(false)
        googleHears("Tomorrow morning")
        speech.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        afterThePart(0)
        assertEquals("Google heard only part of this", status)
        tap(R.id.cancel)
        afterThePart(1)
    }

    @Test fun keyboardButtonDuringAPartGoesBackOnce() {
        part()
        assertEquals("Keyboard", view.findViewById<Button>(R.id.cancel).text.toString())
        tap(R.id.cancel)
        assertEquals("at once", 1, backs)
        afterThePart(1)
    }

    @Test fun closingTheKeyboardDuringAPartGoesBackOnce() {
        part()
        clock.idleFor(Duration.ofMillis(2_500))
        ReflectionHelpers.setField(keyboard, "mDecorViewVisible", false)
        keyboard.onWindowHidden()
        clock.idle()
        assertEquals("at once", 1, backs)
        afterThePart(1)
    }

    @Test fun anotherFieldDuringAPartGoesBackOnce() {
        part()
        keyboard.onStartInput(EditorInfo().apply { packageName = "notes"; fieldId = 2; inputType = InputType.TYPE_CLASS_TEXT }, false)
        clock.idle()
        assertEquals("at once", 1, backs)
        afterThePart(1)
    }

    /** Many apps give their fields no id. */
    @Test fun aTapOnAFieldWithoutIdDuringAPartGoesBackOnce() {
        field.fieldId = 0
        part()
        clock.idleFor(Duration.ofMillis(1_600))
        keyboard.onStartInputView(field, true)
        assertEquals("the app only refreshed its field", 0, backs)
        val other = EditorInfo().apply { packageName = "notes"; inputType = InputType.TYPE_CLASS_TEXT }
        keyboard.onStartInput(other, false)
        keyboard.onStartInputView(other, false)
        clock.idle()
        assertEquals("at once", 1, backs)
        afterThePart(1)
    }

    @Test fun aNewTakeDuringAPartIsNotCut() {
        part()
        pairing.add(studio)
        pairing.add(office)
        checksForMenu()
        ReflectionHelpers.callInstanceMethod<Unit>(keyboard, "startWork", ReflectionHelpers.ClassParameter.from(EditorInfo::class.java, field))
        clock.idle()
        finish(0, studio)
        assertEquals("Listening", status)
        clock.idleFor(Duration.ofSeconds(20))
        assertEquals("the old wait does not end the new take", 0, backs)
        assertEquals("Listening", status)
        tap(R.id.cancel)
        assertEquals(1, backs)
    }

    @Test fun theComputerListDuringAPartStaysOpen() {
        part()
        pairing.add(studio)
        ReflectionHelpers.setField(keyboard, "laptops", pairing.laptops())
        checksForMenu()
        ReflectionHelpers.callInstanceMethod<Unit>(keyboard, "openPicker")
        clock.idleFor(Duration.ofSeconds(20))
        assertNotNull("the list does not close by itself", ReflectionHelpers.getField<ListPopupWindow?>(keyboard, "picker"))
        assertEquals(0, backs)
    }

    @Test fun aPartThatWaitedForAFieldIsWrittenOnce() {
        service(true)
        maranzaFoundNothing()
        open(false)
        googleHears("Tomorrow morning")
        val connection = keyboard.currentInputConnection
        ReflectionHelpers.setField(keyboard, "mStartedInputConnection", null)
        speech.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        clock.idle()
        assertEquals("Tap the field to add your text", status)
        ReflectionHelpers.setField(keyboard, "mStartedInputConnection", connection)
        repeat(2) { keyboard.onStartInputView(field, true) }
        assertEquals("Google heard only part of this", status)
        assertEquals("time to read it", 0, backs)
        afterThePart(1)
    }

    private fun googleHears(vararg texts: String) {
        supported(true)
        assertTrue("ask Google for its first words", speech.lastRecognizerIntent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
        speech.triggerOnReadyForSpeech(Bundle())
        for (text in texts) speech.triggerOnPartialResults(words(text))
        waitForButton()
    }

    @Test fun googleEndsWithAnErrorAfterItHeardWords() {
        service(true)
        open(false)
        googleHears("Tomorrow", "Tomorrow morning", "")
        tap(R.id.stop)
        assertEquals("nothing before the end", emptyList<String>(), inserts)
        speech.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        result(speech)
        clock.idle()
        assertEquals("the last words, once", listOf("Tomorrow morning"), inserts)
        assertEquals("the user must check it", "Google heard only part of this", status)
    }

    @Test fun googleTimeoutAfterWordsKeepsThePartialTextAndWarning() {
        service(true)
        open(false)
        googleHears("Tomorrow morning")
        speech.triggerOnError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        clock.idle()
        assertEquals(listOf("Tomorrow morning"), inserts)
        assertEquals("Google heard only part of this", status)
    }

    @Test fun googleEndsWithAnEmptyTextAfterItHeardWords() {
        service(true)
        open(false)
        googleHears("Tomorrow morning")
        tap(R.id.stop)
        speech.triggerOnResults(words(""))
        clock.idle()
        assertEquals(listOf("Tomorrow morning"), inserts)
        assertEquals("Google heard only part of this", status)
    }

    @Test fun aNormalGoogleTextGoesBackAtOnce() {
        service(true)
        open(false)
        googleHears("Tomorrow")
        tap(R.id.stop)
        speech.triggerOnResults(words("Tomorrow morning"))
        speech.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        clock.idle()
        assertEquals(listOf("Tomorrow morning"), inserts)
        assertEquals("nothing to check", 1, backs)
    }

    @Test fun wordsThatGoogleHeardAreGoneAfterCancel() {
        service(true)
        open(false)
        googleHears("Cancelled words")
        tap(R.id.cancel)
        speech.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        clock.idle()
        assertEquals(emptyList<String>(), inserts)
        assertEquals("no wait after Cancel", 1, backs)
    }

    @Test fun wordsOfAnOlderTakeAreNeverUsed() {
        service(true)
        open(false)
        googleHears("Old words")
        speech.triggerOnError(SpeechRecognizer.ERROR_AUDIO)
        clock.idle()
        assertEquals("other errors stay errors", "The microphone did not work", status)
        waitForButton()
        tap(R.id.stop)
        googleHears()
        speech.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        clock.idle()
        assertEquals("nothing from the take before", emptyList<String>(), inserts)
        assertEquals("no Retry for silence", 1, backs)
    }

    @Test fun googleSpeechTimeoutGoesBackWithoutWriting() {
        service(true)
        maranzaFoundNothing()
        open(false)
        googleHears()
        speech.triggerOnError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        clock.idle()
        assertTrue(inserts.isEmpty())
        assertEquals("no Retry for silence", 1, backs)
    }

    /** maranza-type searches first. Its service runs in the same process as this keyboard. */
    private fun maranzaFoundNothing() =
        ReflectionHelpers.setStaticField(VoiceService::class.java, "searchedAt", SystemClock.elapsedRealtime())

    @Test fun afterMaranzaTheSearchIsNotRepeated() {
        service(false)
        maranzaFoundNothing()
        clock.idleFor(Duration.ofMillis(2_500))
        open()
        assertTrue("no second search", checks.isEmpty())
        supported(false)
        assertEquals("consent comes first", "Use Google automatically?", status)
        assertNull("no online speech before consent", speech.lastRecognizerIntent)
        waitForButton()
        tap(R.id.stop)
        assertNotNull(speech.lastRecognizerIntent)
        assertEquals("Google speech", computer)
        assertEquals("Google has the only microphone", 0, starts)
        assertEquals("checks wait for Google", 1, PhoneSpeech.takes.value)
        speech.triggerOnError(SpeechRecognizer.ERROR_AUDIO)
        clock.idle()
        assertEquals("checks resume after Google", 0, PhoneSpeech.takes.value)
        waitForButton()
        tap(R.id.stop)
        assertEquals("Try again looks for a computer", 1, checks.size)
        tap(R.id.cancel)
    }

    @Test fun aComputerThatAnswersLateIsStillUsed() {
        service(false)
        pairing.add(studio)
        checksForMenu()
        maranzaFoundNothing()
        open(false)
        assertEquals("it uses the ready computer", 1, checks.size)
        assertNull("no Google", ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        tap(R.id.cancel)
    }

    @Test fun anOldSearchFromMaranzaDoesNotCount() {
        service(false)
        maranzaFoundNothing()
        clock.idleFor(Duration.ofMillis(3_100))
        open()
        assertEquals("it searches", 1, checks.size)
        tap(R.id.cancel)
    }

    @Test fun noPairsRequiresOnlineConsentOnce() {
        service(true)
        service(false)
        open(false)
        val device = speech
        supported(true, "it-IT")
        assertTrue(device.isDestroyed)
        supported(false)
        assertNull("no regular speech before consent", speech.lastRecognizerIntent)
        assertEquals("Use Google automatically?", status)
        waitForButton()
        tap(R.id.stop)
        assertNotNull(speech.lastRecognizerIntent)
        assertTrue(state.getBoolean(GoogleSpeech.ONLINE, false))
        speech.triggerOnError(SpeechRecognizer.ERROR_AUDIO)
        clock.idle()
        assertEquals("The microphone did not work", status)
        waitForButton()
        tap(R.id.stop)
        supported(true, "it-IT")
        supported(false)
        assertNotNull("automatic after opt-in", speech.lastRecognizerIntent)
        tap(R.id.cancel)
    }

    @Test fun savedGrantTriesDeviceBeforeAutomaticRegularGoogle() {
        state.edit().putBoolean(GoogleSpeech.ONLINE, true).commit()
        service(true)
        service(false)
        open()
        finish(0, null)
        val device = speech
        supported(true, "it-IT")
        assertTrue(device.isDestroyed)
        supported(false)
        assertEquals("Google speech", computer)
        assertNotNull("prior consent survives upgrade", speech.lastRecognizerIntent)
        assertEquals("May send speech online", view.findViewById<TextView>(R.id.more).text)
        assertEquals(0, starts)
        tap(R.id.cancel)
    }

    @Test fun aHeightThatAnOldVersionSavedIsUsed() {
        val normal = keyboard.keyboardHeight(0)
        keyboard.getSharedPreferences("height", Context.MODE_PRIVATE).edit().putInt("${Configuration.ORIENTATION_PORTRAIT}", 777).commit()
        assertNotEquals(777, normal)
        assertEquals(777, keyboard.onCreateInputView().minimumHeight)
    }

    @Test fun unrelatedProviderCannotStart() {
        service(false, system = false)
        open(false)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        assertEquals("Google speech unavailable", status)
        assertEquals("Set up speech in Only Whispers", view.findViewById<TextView>(R.id.more).text.toString())
    }

    @Test fun unsupportedLanguageNeverStarts() {
        service(true)
        open(false)
        supported(true, "it-IT")
        assertNull(speech.lastRecognizerIntent)
        assertEquals("Language unavailable", status)
    }

    @Test fun changingEditorDiscardsLateGoogleReply() {
        service(true)
        open(false)
        supported(true)
        field.fieldId = 2
        keyboard.onStartInput(field, false)
        result(speech)
        clock.idle()
        assertTrue("a different field cannot receive the result", inserts.isEmpty())
        assertTrue(speech.isDestroyed)
    }

    @Test fun pickerInterruptsGoogleSupportAndCancelsLateAnswers() {
        service(true)
        open()
        checksForMenu()
        finish(0, null)
        val old = speech
        tap(R.id.computer)
        assertTrue(old.isDestroyed)
        old.triggerSupportResult(RecognitionSupport.Builder().addInstalledOnDeviceLanguage("en-US").build())
        clock.idle()
        assertNull(old.lastRecognizerIntent)
        assertEquals(0, starts)
        row(0)
        finish(1, studio)
        assertEquals(1, starts)
        assertEquals("Using Studio", computer)
        tap(R.id.cancel)
    }

    @Test fun cancelConsentGrantsNothing() {
        service(false)
        open(false)
        supported(false)
        tap(R.id.cancel)
        assertNull(speech.lastRecognizerIntent)
        assertTrue(speech.isDestroyed)
        assertFalse(state.getBoolean(GoogleSpeech.ONLINE, false))
    }

    @Test fun hiddenDuringCheckWaitsForVisibleKeyboard() {
        open()
        ReflectionHelpers.setField(keyboard, "mDecorViewVisible", false)
        keyboard.onWindowHidden()
        finish(0, studio)
        assertEquals("no computer mic while hidden", 0, starts)
        ReflectionHelpers.setField(keyboard, "mDecorViewVisible", true)
        clock.idleFor(Duration.ofMillis(310))
        assertEquals(1, starts)
    }

    @Test fun routeLostWhileHiddenDoesNotStartWhenVisible() {
        open()
        val service = Robolectric.buildService(ReadyService::class.java).create()
        val prepare: suspend (Context, ReadyComputers) -> Unit = { _, _ -> kotlinx.coroutines.awaitCancellation() }
        ReflectionHelpers.setField(service.get(), "prepare", prepare)
        service.get().onStartCommand(Intent(), 0, 1)
        clock.idle()
        assertNotNull(ReadyService.current)
        ReflectionHelpers.setField(keyboard, "mDecorViewVisible", false)
        keyboard.onWindowHidden()
        finish(0, studio)
        service.destroy()
        ReflectionHelpers.setField(keyboard, "mDecorViewVisible", true)
        clock.idleFor(Duration.ofMillis(310))
        assertEquals("check the route again after waiting for visibility", 0, starts)
    }

    @Test fun unpairedWhileHiddenCannotStartRecording() {
        open()
        ReflectionHelpers.setField(keyboard, "mDecorViewVisible", false)
        keyboard.onWindowHidden()
        finish(0, studio)
        pairing.remove(studio.id)
        ReflectionHelpers.setField(keyboard, "mDecorViewVisible", true)
        clock.idleFor(Duration.ofMillis(310))
        assertEquals("check pairing again after waiting for visibility", 0, starts)
    }

    @Test fun hiddenDuringGoogleCheckNeverStartsAfterLeaving() {
        service(true)
        open(false)
        ReflectionHelpers.setField(keyboard, "mDecorViewVisible", false)
        keyboard.onWindowHidden()
        supported(true)
        assertNull("no Google mic while hidden", speech.lastRecognizerIntent)
        clock.idleFor(Duration.ofMillis(310))
        assertNull(speech.lastRecognizerIntent)
        assertTrue(speech.isDestroyed)
    }

    @Test fun missingGoogleCallbacksReleaseTheService() {
        service(true)
        open(false)
        for (stage in listOf("start", "end", "stop")) {
            supported(true)
            if (stage != "start") {
                speech.triggerOnReadyForSpeech(Bundle())
                waitForButton()
                if (stage == "end") speech.triggerOnEndOfSpeech() else tap(R.id.stop)
            }
            clock.idleFor(Duration.ofSeconds(if (stage == "start") 11 else 31))
            assertEquals("timeout after $stage", "Google speech failed", status)
            assertTrue(speech.isDestroyed)
            if (stage != "stop") {
                waitForButton()
                tap(R.id.stop)
            }
        }
    }

    @Test fun localLanguageRejectedBeforeReadyOffersRegularGoogle() {
        service(true)
        service(false)
        open(false)
        supported(true)
        val device = speech
        device.triggerOnError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
        clock.idle()
        assertTrue(device.isDestroyed)
        assertNotSame("try regular Google after language rejection", device, speech)
        speech.triggerSupportError(SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)
        clock.idle()
        assertEquals("Use Google automatically?", status)
        assertNull(speech.lastRecognizerIntent)
    }

    @Test fun localLanguageRejectedAfterReadyNeverSwitches() {
        service(true)
        service(false)
        open(false)
        supported(true)
        val device = speech
        device.triggerOnReadyForSpeech(Bundle())
        device.triggerOnError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
        clock.idle()
        assertSame(device, speech)
        assertEquals("Language unavailable", status)
    }

    @Test fun lateEndAfterCancellationKeepsPasswordWarning() {
        service(true)
        open(false)
        supported(true)
        speech.triggerOnReadyForSpeech(Bundle())
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        keyboard.onStartInput(field, false)
        speech.triggerOnEndOfSpeech()
        clock.idle()
        assertEquals("Not in password fields", status)
        assertTrue(speech.isDestroyed)
    }

    @Test fun naturalEndAndLateRepliesStayInTheOriginalApp() {
        service(true)
        open(false)
        supported(true)
        speech.triggerOnReadyForSpeech(Bundle())
        speech.triggerOnEndOfSpeech()
        assertEquals("Writing…", status)
        field.packageName = "another"
        keyboard.onStartInput(field, false)
        result(speech)
        clock.idle()
        assertTrue(speech.isDestroyed)
        assertTrue(inserts.isEmpty())
    }

    @Test fun waitingGoogleTextHasNoHomeClaim() {
        service(true)
        open(false)
        supported(true)
        val fieldConnection = keyboard.currentInputConnection
        ReflectionHelpers.setField(keyboard, "mStartedInputConnection", null)
        result(speech)
        clock.idle()
        assertEquals("Tap the field to add your text", status)
        assertFalse("Home" in view.findViewById<TextView>(R.id.more).text)
        assertTrue(inserts.isEmpty())
        ReflectionHelpers.setField(keyboard, "mStartedInputConnection", fieldConnection)
        keyboard.onStartInputView(field, false)
        keyboard.onStartInputView(field, false)
        assertEquals(listOf("One result"), inserts)
    }

    @Test fun passwordDuringProbeAndLateCompletionCannotStart() {
        open()
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        keyboard.onStartInput(field, false)
        finish(0, studio)
        assertEquals("Not in password fields", status)
        assertEquals(0, starts)
    }

    @After fun close() {
        routing.cancel()
        controller.destroy()
        service.destroy()
        host.pause().stop().destroy()
        clock.idle()
    }
}
