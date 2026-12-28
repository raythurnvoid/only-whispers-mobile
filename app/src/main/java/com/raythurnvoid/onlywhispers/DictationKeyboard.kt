package com.raythurnvoid.onlywhispers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Every app tells the keyboard the type of its field. An app that does not say "password" cannot be detected. */
internal fun isPassword(inputType: Int): Boolean {
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    return when (inputType and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT ->
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}

/**
 * The text as it goes into a field. It comes from another device, so only line breaks stay of all control characters. In a
 * terminal (a field without a class) a line break is the Enter key: it would run each line as a command.
 */
internal fun fieldText(text: String, inputType: Int): String {
    val clean = text.replace(CONTROL, "")
    return if (inputType and InputType.TYPE_MASK_CLASS == 0) clean.replace('\n', ' ') else clean
}

/** Control characters without the line break, and the signs that turn the direction of the text around. */
private val CONTROL = Regex("(?!\n)[\\p{Cc}\\x{202A}-\\x{202E}\\x{2066}-\\x{2069}]")

/** The voice keyboard. It records only while it is visible, writes the text into the field and goes back. */
class DictationKeyboard : InputMethodService() {
    private val scope = MainScope()
    /** Android makes this service new each time the user switches to this keyboard. */
    private val opened = SystemClock.elapsedRealtime()
    /** Android opened this keyboard again by itself: after a crash, an update or a restart of the phone. */
    private var again = false
    private var shown = 0L
    private var leaving = false
    private var cancelled = false
    private var work: Job? = null
    private var asking: Job? = null
    /** The app where the user tapped the microphone. The text goes only into a field of this app. */
    private var app: String? = null
    /** The finished text, while no field has the focus. */
    private var waitingText: String? = null
    private var recorder: Recorder? = null
    private val pairing by lazy { Pairing(this) }
    private var laptops = emptyList<PairedLaptop>()
    private var route = KeyboardRoute()
    private lateinit var computer: Button
    private lateinit var choices: ScrollView
    /** What the user sees. */
    private enum class Step { STARTING, LISTENING, WRITING, PROBLEM }
    private var step = Step.STARTING
    private var listeningSince = 0L
    private var problem = ""
    private var problemSign = 0
    private var canSayAgain = false
    /** Since then the view is there. It is a new one after turning the phone. */
    private var viewSince = 0L
    /** Since then the big button has its text. */
    private var buttonSince = 0L
    private lateinit var status: TextView
    private lateinit var more: TextView
    private lateinit var sign: ImageView
    private lateinit var time: TextView
    private lateinit var wave: Wave
    /** Also "Say it again". */
    private lateinit var stop: Button
    private lateinit var cancel: Button

    /** Android leaves this keyboard open when the user turns the screen off. It must not record then. */
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = goBack()
    }

    override fun onCreate() {
        setTheme(R.style.Keyboard)
        super.onCreate()
        again = state().getBoolean(OPEN, false)
        state().edit().putBoolean(OPEN, true).apply()
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    override fun onCreateInputView(): View {
        val view = layoutInflater.inflate(R.layout.keyboard, null)
        viewSince = SystemClock.elapsedRealtime()
        status = view.findViewById(R.id.status)
        more = view.findViewById(R.id.more)
        sign = view.findViewById(R.id.sign)
        time = view.findViewById(R.id.time)
        wave = view.findViewById(R.id.wave)
        stop = view.findViewById(R.id.stop)
        cancel = view.findViewById(R.id.cancel)
        computer = view.findViewById(R.id.computer)
        choices = view.findViewById(R.id.choices)
        computer.setOnClickListener {
            if (route.picking) route.resume() else route.pick()
            showComputer()
        }
        view.minimumHeight = keyboardHeight(0)
        view.setOnApplyWindowInsetsListener { _, insets ->
            view.onApplyWindowInsets(insets).also { view.minimumHeight = keyboardHeight(view.paddingBottom) }
        }
        stop.setOnClickListener { tapButton() }
        cancel.setOnClickListener {
            cancelled = true
            goBack()
        }
        // The user turned the phone: go on where it was.
        show(step)
        return view
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (leaving) return
        if (shown > 0) return goOnIn(info, restarting)
        shown = SystemClock.elapsedRealtime()
        // Nobody tapped the microphone, so do not record.
        if (again) {
            app = info.packageName
            return showProblem(getString(R.string.stopped), sayAgain = true)
        }
        // The tap on the microphone was long ago or in another app, so this is a tap on some field. Do not record.
        if (shown - opened > FRESH_MS || info.packageName != app) return goBack()
        startWork(info)
    }

    private fun startWork(info: EditorInfo) {
        val previous = work
        previous?.cancel()
        val problem = when {
            isPassword(info.inputType) -> R.string.no_password
            !Microphone.isAllowed(this) -> R.string.no_microphone
            else -> null
        }
        if (problem != null) return showProblem(getString(problem))
        work = scope.launch {
            // Wait for the old microphone to be released before starting a new take.
            previous?.join()
            cancelled = false
            route = KeyboardRoute()
            dictate()
        }
    }

    /** The focus moved while this keyboard is open: to another field, to nothing, or to another app. */
    private fun goOnIn(info: EditorInfo, restarting: Boolean) {
        val text = waitingText
        when {
            info.packageName != app -> goBack()
            text != null -> if (write(text)) goBack()
            isPassword(info.inputType) -> {
                work?.cancel()
                showProblem(getString(R.string.no_password))
            }
            // A message is on the keyboard. The user taps a field to go on, so the normal keyboard comes back.
            // Right after turning the phone it is no tap.
            work?.isActive != true && !restarting && hasField() && SystemClock.elapsedRealtime() - viewSince > TURN_MS -> goBack()
        }
    }

    /**
     * The user closed the keyboard or left the app. The next tap on a field must open the normal keyboard.
     * But when another keyboard opens, some apps take the focus from their field and close the keyboard (HeliBoard
     * report 1772). Then come back and go on.
     */
    override fun onWindowHidden() {
        super.onWindowHidden()
        val early = SystemClock.elapsedRealtime() - shown < FOCUS_LOSS_MS
        asking?.cancel()
        asking = scope.launch {
            // Some apps close the keyboard first and take the focus right after it.
            if (early) delay(300)
            if (isInputViewShown) return@launch
            if (!early || hasField()) goBack() else askToShow(SystemClock.elapsedRealtime() + SHOW_MS)
        }
    }

    /** The same, but the app closed the keyboard before this one was visible. */
    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        if (app == null) app = attribute.packageName
        if (shown > 0 || again) return
        asking?.cancel()
        if (!hasField()) asking = scope.launch { askToShow(opened + FOCUS_LOSS_MS) }
    }

    /**
     * Android forgets the question while it still closes a keyboard, so ask until this one is visible. It can also
     * refuse. Then go back: it must not record while the user does not see it.
     */
    private suspend fun askToShow(until: Long) {
        while (!isInputViewShown && currentInputEditorInfo?.packageName == app && SystemClock.elapsedRealtime() < until) {
            requestShowSelf(0)
            delay(300)
        }
        if (!isInputViewShown) goBack()
    }

    /** Android gives this keyboard a connection to nowhere when no field has the focus. A text that goes there is lost. */
    private fun hasField() = currentInputConnection.let { it != null && it !== currentInputBinding?.connection }

    /** Is still "open" when this app ended while the keyboard was open. */
    private fun state() = getSharedPreferences("keyboard", MODE_PRIVATE)

    override fun onDestroy() {
        // Android can also end this keyboard while it stays the chosen one. Then nobody taps the microphone before the next start.
        val chosen = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        if (chosen?.startsWith("$packageName/") != true) state().edit().putBoolean(OPEN, false).apply()
        unregisterReceiver(screenOff)
        scope.cancel()
        super.onDestroy()
    }

    private fun showComputer() {
        val target = route.destination
        val preferred = laptops.find { it.selected } ?: laptops.firstOrNull()
        val enabled = target == null || step != Step.WRITING
        if (!enabled || step == Step.PROBLEM) route.resume()
        val picking = route.picking
        choices.show(picking)
        computer.keepScreenOn = picking
        status.show(!picking)
        wave.show(!picking && step != Step.PROBLEM)
        computer.show(preferred != null && step != Step.PROBLEM)
        if (preferred == null || step == Step.PROBLEM) return
        computer.isEnabled = enabled
        computer.text = when {
            target != null -> getString(R.string.using_computer, target.label)
            picking -> getString(R.string.computers)
            else -> getString(R.string.trying_computer, preferred.label)
        }
        computer.contentDescription = if (enabled) getString(R.string.computer_button, (target ?: preferred).label) else computer.text
        val icon = if (picking) R.drawable.chevron_up else if (enabled) R.drawable.chevron_down else 0
        computer.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.laptop, 0, icon, 0)
        if (!picking) return
        val list = choices.findViewById<LinearLayout>(R.id.list)
        list.removeAllViews()
        choices.scrollTo(0, 0)
        fun row(label: String, confirm: Boolean = false, action: () -> Unit) {
            list.addView(Button(this, null, 0, R.style.Found).apply {
                text = label
                if (confirm) {
                    setCompoundDrawablesRelative(null, null, null, null)
                    gravity = android.view.Gravity.CENTER
                    textSize = 16f
                    includeFontPadding = false
                }
                setOnClickListener { action() }
            })
        }
        for (laptop in laptops.sortedBy { it.label }) {
            row(if (laptop.selected) getString(R.string.preferred_computer, laptop.label) else laptop.label) {
                if (target == null || laptop.id == target.id) {
                    choose(laptop, restart = false)
                } else {
                    list.removeAllViews()
                    choices.scrollTo(0, 0)
                    row(getString(R.string.keep_recording), confirm = true) {
                        route.resume()
                        showComputer()
                    }
                    val since = SystemClock.elapsedRealtime()
                    row(getString(R.string.restart_on, laptop.label), confirm = true) {
                        if (SystemClock.elapsedRealtime() - since >= NEW_BUTTON_MS) choose(laptop, restart = true)
                    }
                }
            }
        }
    }

    private fun choose(laptop: PairedLaptop, restart: Boolean) {
        if (!route.picking || leaving || restart && recorder?.isStopped != false) return
        val info = currentInputEditorInfo ?: return
        if (info.packageName != app || isPassword(info.inputType)) return
        if (!pairing.select(laptop.id)) {
            Toast.makeText(this, R.string.choice_failed, Toast.LENGTH_SHORT).show()
            return
        }
        laptops = pairing.laptops()
        route.resume()
        showComputer()
        if (restart) {
            cancelled = true
            show(Step.STARTING)
            computer.show(false)
            startWork(info)
        }
    }

    private suspend fun dictate() {
        laptops = pairing.laptops()
        if (laptops.isEmpty()) return showProblem(getString(R.string.not_paired))
        try {
            val text = coroutineScope {
                // The connection starts while the user speaks, so the wait after Stop is short.
                val sound = record(this)
                route.run {
                    val laptop = Laptop.connect(this@DictationKeyboard, pairing.phoneKey(), laptops)
                    try {
                        route.handOff(laptop.paired)
                        showComputer()
                        laptop.dictate(sound, pairing = pairing)
                    } finally {
                        laptop.close(cancelled)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (write(text)) return goBack()
            waitingText = text
            showProblem(getString(R.string.tap_field, route.destination!!.label), R.drawable.check)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val sign = if (error is NoAnswerException) R.drawable.laptop_off else R.drawable.alert
            showProblem(problemText(error), sign, canSayAgain(error))
        }
    }

    /** Writes nothing and returns false when no field of the app has the focus, or a password field. */
    private fun write(text: String): Boolean {
        val field = currentInputEditorInfo
        if (!hasField() || field.packageName != app || isPassword(field.inputType)) return false
        return currentInputConnection.commitText(fieldText(text, field.inputType), 1)
    }

    private fun record(scope: CoroutineScope): ReceiveChannel<ByteArray> {
        wave.clear()
        show(Step.STARTING)
        val current = Recorder { first, second -> scope.launch { hear(first, second) } }
        recorder = current
        scope.launch {
            while (!current.isStopped) {
                showTime()
                delay(100)
            }
            show(Step.WRITING)
        }
        return current.start(scope)
    }

    /** The first sound says that the microphone is open. */
    private fun hear(first: Float, second: Float) {
        if (step == Step.STARTING) {
            listeningSince = SystemClock.elapsedRealtime()
            show(Step.LISTENING)
            stop.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        if (step == Step.LISTENING) wave.add(first, second)
    }

    private fun tapButton() {
        // This tap was meant for the last button in this place.
        if (leaving || SystemClock.elapsedRealtime() - buttonSince < NEW_BUTTON_MS) return
        stop.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (step == Step.PROBLEM) startWork(currentInputEditorInfo) else recorder?.stop()
    }

    /** The first line of [message] is the title. */
    private fun showProblem(message: String, sign: Int = R.drawable.alert, sayAgain: Boolean = false) {
        recorder?.stop()
        problem = message
        problemSign = sign
        canSayAgain = sayAgain
        show(Step.PROBLEM)
    }

    private fun show(next: Step) {
        val isProblem = next == Step.PROBLEM
        if (isProblem != (step == Step.PROBLEM)) buttonSince = SystemClock.elapsedRealtime()
        step = next
        status.text = when (next) {
            Step.STARTING -> getString(R.string.starting)
            Step.LISTENING -> getString(R.string.listening)
            Step.WRITING -> getString(R.string.writing)
            Step.PROBLEM -> problem.substringBefore("\n").removeSuffix(".")
        }
        // The user speaks and does not touch the screen.
        status.keepScreenOn = !isProblem
        // "Say it again" stands on the button already.
        more.text = if (isProblem) problem.substringAfter("\n", "").takeIf { it != getString(R.string.say_again) + "." } else null
        more.visibility = if (more.text.isEmpty()) View.GONE else View.VISIBLE
        sign.setImageResource(problemSign)
        sign.visibility = if (isProblem) View.VISIBLE else View.GONE
        wave.isWriting = next == Step.WRITING
        showComputer()
        time.visibility = if (next == Step.LISTENING) View.VISIBLE else View.INVISIBLE
        stop.setText(if (isProblem) R.string.say_again else R.string.stop)
        stop.setCompoundDrawablesRelativeWithIntrinsicBounds(if (isProblem) R.drawable.speak else R.drawable.stop, 0, 0, 0)
        stop.isEnabled = next != Step.STARTING
        // Not GONE: then the text would move, and nothing may take the place of Stop for a second tap.
        stop.visibility = if (next == Step.WRITING || isProblem && !canSayAgain) View.INVISIBLE else View.VISIBLE
        cancel.setText(if (isProblem) R.string.back else R.string.cancel)
        cancel.setCompoundDrawablesRelativeWithIntrinsicBounds(if (isProblem) R.drawable.back else R.drawable.cancel, 0, 0, 0)
        showTime()
    }

    private fun showTime() {
        val seconds = if (step == Step.LISTENING) ((SystemClock.elapsedRealtime() - listeningSince) / 1000).toInt() else 0
        time.text = getString(R.string.time, seconds / 60, seconds % 60)
    }

    /** Works again at each call: the user must never be stuck in this keyboard. */
    private fun goBack() {
        leaving = true
        work?.cancel()
        state().edit().putBoolean(OPEN, false).apply()
        if (!switchToPreviousInputMethod()) switchToNextInputMethod(false)
    }

    private companion object {
        const val FRESH_MS = 15_000L
        const val FOCUS_LOSS_MS = 3_000L
        const val SHOW_MS = 2_000L
        const val NEW_BUTTON_MS = 600L
        const val TURN_MS = 1_500L
        const val OPEN = "open"
    }
}
