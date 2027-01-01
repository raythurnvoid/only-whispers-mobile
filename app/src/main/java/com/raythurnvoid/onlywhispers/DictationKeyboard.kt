package com.raythurnvoid.onlywhispers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListPopupWindow
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import java.io.FileDescriptor
import java.io.PrintWriter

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
    private val connect: suspend (DictationKeyboard, Pairing, List<PairedLaptop>, () -> Boolean,
        suspend (PairedLaptop) -> ReceiveChannel<ByteArray>) -> String? = { keyboard, pairing, laptops, cancelled, start ->
            Laptop.keyboard(keyboard, pairing, laptops, cancelled, mark = keyboard::mark, start = start)
        }
    private var picker: ListPopupWindow? = null
    private var target: PairedLaptop? = null
    private var take = TakeSound()
    private var phoneOnly = false
    private var google: GoogleSpeech? = null
    /** maranza-type opened this keyboard for Google speech. */
    private var fromMaranza = false
    private var localGoogle = false
    private var consent: CompletableDeferred<Unit>? = null
    private var fieldId = 0
    private lateinit var computer: Button
    /** What the user sees. */
    private enum class Step { CHECKING, GOOGLE, ALLOW, STARTING, LISTENING, WRITING, PROBLEM }
    private var step = Step.CHECKING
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

    // Only elapsed times for this take, available through Android's protected IME dump.
    private val times = linkedMapOf<String, Long>()
    internal fun mark(stage: String) {
        times[stage] = SystemClock.elapsedRealtime()
    }

    override fun dump(fd: FileDescriptor, out: PrintWriter, args: Array<out String>?) {
        super.dump(fd, out, args)
        out.println("Keyboard elapsed ms: opened=$opened shown=$shown $times mic=${recorder?.requestedAt} first=${recorder?.firstAt}")
    }

    /** Android leaves this keyboard open when the user turns the screen off. It must not record then. */
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = goBack()
    }

    override fun onCreate() {
        setTheme(R.style.Keyboard)
        super.onCreate()
        PhoneSpeech.open(this)
        again = state().getBoolean(OPEN, false)
        state().edit().putBoolean(OPEN, true).apply()
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    override fun onCreateInputView(): View {
        val resume = picker != null && step != Step.LISTENING && step != Step.PROBLEM
        closePicker()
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
        computer.setOnClickListener { if (picker == null) openPicker() else picker?.dismiss() }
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
        if (resume) startWork(currentInputEditorInfo) else show(step)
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
            val computer = state().getString(COMPUTER, null)
            return showProblem(if (computer == null) getString(R.string.stopped)
                else getString(R.string.lost_look_for_text, computer), sayAgain = true)
        }
        // The tap on the microphone was long ago or in another app, so this is a tap on some field. Do not record.
        if (shown - opened > FRESH_MS || info.packageName != app) return goBack()
        startWork(info)
    }

    private fun startWork(info: EditorInfo?) {
        if (leaving) return
        if (info == null || info.packageName != app) return goBack()
        val previous = work
        previous?.cancel()
        fieldId = info.fieldId
        forgetComputer()
        closePicker()
        times.clear()
        mark("work")
        target = null
        take = TakeSound()
        phoneOnly = PhoneSpeech.phoneOnly
        google = null
        recorder = null
        show(Step.CHECKING)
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
            dictate()
        }
    }

    /** The focus moved while this keyboard is open: to another field, to nothing, or to another app. */
    private fun goOnIn(info: EditorInfo, restarting: Boolean) {
        val text = waitingText
        when {
            changedField(info) -> goBack()
            text != null -> finish(text)
            isPassword(info.inputType) -> {
                work?.cancel()
                showProblem(getString(R.string.no_password))
            }
            // A message is on the keyboard. The user taps a field to go on, so the normal keyboard comes back.
            // Right after turning the phone it is no tap.
            picker == null && step == Step.PROBLEM && !restarting && hasField() && SystemClock.elapsedRealtime() - viewSince > TURN_MS -> goBack()
        }
    }

    /**
     * The user closed the keyboard or left the app. The next tap on a field must open the normal keyboard.
     * But when another keyboard opens, some apps take the focus from their field and close the keyboard (HeliBoard
     * report 1772). Then come back and go on.
     */
    override fun onWindowHidden() {
        super.onWindowHidden()
        mark("hidden")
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
        if (shown > 0 && !leaving && (changedField(attribute) || isPassword(attribute.inputType))) {
            goOnIn(attribute, restarting)
            return
        }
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
            mark("reshow")
            requestShowSelf(0)
            delay(300)
        }
        if (!isInputViewShown) goBack()
    }

    /** Android gives this keyboard a connection to nowhere when no field has the focus. A text that goes there is lost. */
    private fun hasField() = currentInputConnection.let { it != null && it !== currentInputBinding?.connection }

    private fun changedField(info: EditorInfo) = info.packageName != app ||
        fieldId > 0 && info.fieldId > 0 && fieldId != info.fieldId

    /** Is still "open" when this app ended while the keyboard was open. */
    private fun state() = getSharedPreferences("keyboard", MODE_PRIVATE)

    /** No computer has the take any more. */
    private fun forgetComputer() = state().edit().remove(COMPUTER).apply()

    override fun onDestroy() {
        closePicker()
        // Android can also end this keyboard while it stays the chosen one. Then nobody taps the microphone before the next start.
        val chosen = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        if (chosen?.startsWith("$packageName/") != true) state().edit().putBoolean(OPEN, false).remove(COMPUTER).apply()
        unregisterReceiver(screenOff)
        scope.cancel()
        super.onDestroy()
    }

    private fun showComputer() {
        val target = target
        val current = laptops.find { it.keyboard }
        val enabled = !phoneOnly && laptops.isNotEmpty() && step != Step.WRITING && step != Step.STARTING && waitingText == null
        if (!enabled) closePicker()
        wave.visibility = if (step == Step.LISTENING || step == Step.WRITING) View.VISIBLE else View.INVISIBLE
        val isTaking = step in listOf(Step.STARTING, Step.LISTENING, Step.WRITING)
        val usingGoogle = google != null && isTaking
        // When a computer fails during a take, its name stays.
        val usingPhone = (take.isLocal && target == null && isTaking) || phoneOnly
        computer.visibility = if (usingGoogle || usingPhone || laptops.isNotEmpty()) View.VISIBLE else View.INVISIBLE
        computer.isEnabled = enabled
        computer.text = when {
            usingGoogle -> getString(if (localGoogle) R.string.google_local else R.string.google_regular)
            usingPhone -> getString(R.string.this_phone)
            target != null && step != Step.PROBLEM -> getString(R.string.using_computer, target.label)
            current != null && step == Step.CHECKING -> getString(R.string.current_computer, current.label)
            else -> getString(R.string.computers)
        }
        computer.contentDescription = if (enabled) getString(R.string.computer_button, computer.text) else computer.text
        val icon = if (picker != null) R.drawable.chevron_up else if (enabled) R.drawable.chevron_down else 0
        computer.setCompoundDrawablesRelativeWithIntrinsicBounds(if (usingGoogle || usingPhone) 0 else R.drawable.laptop, 0, icon, 0)
    }

    private fun closePicker() {
        val popup = picker
        picker = null
        popup?.dismiss()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && picker != null) {
            picker?.dismiss()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun openPicker() {
        val paused = step != Step.LISTENING && step != Step.PROBLEM
        // Also ends the wait of finish(): the list must not close by itself.
        if (step != Step.LISTENING) work?.cancel()
        val popup = ListPopupWindow(this).apply {
            // Put the list above the panel so Cancel stays within reach.
            val panel = computer.parent as View
            anchorView = panel
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            width = minOf(panel.width, (320 * resources.displayMetrics.density).toInt())
            horizontalOffset = (panel.width - width) / 2
        }
        picker = popup
        showComputer()
        var confirm: PairedLaptop? = null
        var since = 0L
        popup.setOnItemClickListener { _, view, index, _ ->
            if (!view.isEnabled || picker !== popup) return@setOnItemClickListener
            val restart = confirm
            if (restart != null) {
                if (index == 0) popup.dismiss()
                else if (SystemClock.elapsedRealtime() - since >= NEW_BUTTON_MS) choose(restart, restart = true)
                return@setOnItemClickListener
            }
            val pc = view.tag as? PairedLaptop ?: return@setOnItemClickListener
            if (step == Step.LISTENING && pc.id != target?.id) {
                confirm = pc
                since = SystemClock.elapsedRealtime()
                popup.setAdapter(ArrayAdapter(this, R.layout.computer_choice, R.id.computer_label,
                    listOf(getString(R.string.keep_recording), getString(R.string.restart_on, pc.label))))
                popup.show()
            } else choose(pc, restart = false)
        }
        val ready = ReadyService.current
        var unregisterBack: (() -> Unit)? = null
        val updates = scope.launch {
            ReadyService.choices.combine(ReadyService.status) { choices, status ->
                choices.ifEmpty {
                    val state = when (status) {
                        R.string.ready_offline -> ReadyComputers.State.DISCONNECTED
                        R.string.checking -> ReadyComputers.State.CHECKING
                        else -> ReadyComputers.State.REFUSED
                    }
                    pairing.laptops().map { ComputerChoice(it, state) }
                }
            }.takeWhile { picker === popup }.collect { rows ->
                confirm = null
                if (rows.isEmpty()) return@collect popup.dismiss()
                val labels = rows.map { (pc, state) ->
                    when (state) {
                        ReadyComputers.State.READY -> if (pc.keyboard) getString(R.string.current_computer, pc.label) else pc.label
                        ReadyComputers.State.CHECKING -> getString(R.string.computer_checking, pc.label)
                        ReadyComputers.State.DISCONNECTED -> getString(R.string.computer_disconnected, pc.label)
                        ReadyComputers.State.REFUSED -> getString(R.string.computer_refused, pc.label)
                    }
                }
                popup.setAdapter(object : ArrayAdapter<String>(this@DictationKeyboard, R.layout.computer_choice, R.id.computer_label, labels) {
                    override fun areAllItemsEnabled() = false
                    override fun isEnabled(position: Int) = rows[position].state == ReadyComputers.State.READY
                    override fun getView(position: Int, convert: View?, parent: ViewGroup) =
                        super.getView(position, convert, parent).apply {
                            isEnabled = isEnabled(position)
                            alpha = if (isEnabled) 1f else 0.65f
                            tag = rows[position].laptop
                        }
                })
                popup.show()
                ready?.picking?.value = true
                // Android can hide the keyboard before onKeyDown sees Back.
                if (Build.VERSION.SDK_INT >= 33 && unregisterBack == null) {
                    val dispatcher = window.onBackInvokedDispatcher
                    val back = OnBackInvokedCallback { popup.dismiss() }
                    dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, back)
                    unregisterBack = { dispatcher.unregisterOnBackInvokedCallback(back) }
                }
            }
        }
        popup.setOnDismissListener {
            unregisterBack?.invoke()
            ready?.picking?.value = false
            updates.cancel()
            if (picker === popup) {
                picker = null
                if (paused) startWork(currentInputEditorInfo) else showComputer()
            }
        }
    }

    private fun choose(laptop: PairedLaptop, restart: Boolean) {
        if (picker == null || leaving || restart && (step != Step.LISTENING || recorder?.isStopped == true)) return
        val info = currentInputEditorInfo ?: return
        if (changedField(info) || isPassword(info.inputType)) return
        if (ReadyService.current?.state(laptop.id) != ReadyComputers.State.READY || !pairing.select(laptop.id)) {
            Toast.makeText(this, R.string.choice_failed, Toast.LENGTH_SHORT).show()
            return
        }
        laptops = pairing.laptops()
        closePicker()
        if (!restart && step == Step.LISTENING) return show(step)
        cancelled = restart
        startWork(info)
    }

    private suspend fun dictate() {
        try {
            mark("pairing")
            laptops = pairing.laptops()
            show(Step.CHECKING)
            val afterSearch = VoiceService.hasJustSearched()
            if (afterSearch) fromMaranza = true
            // A computer can still answer after the search of maranza-type.
            val hasSearched = afterSearch &&
                laptops.none { ReadyService.current?.state(it.id) == ReadyComputers.State.READY }
            val text = coroutineScope {
                mark("route")
                try {
                    textFor(take, phoneOnly, computer = {
                        if (hasSearched) null else connect(this@DictationKeyboard, pairing, laptops, { cancelled }) { laptop ->
                            mark("visibleWait")
                            val hidden = !isInputViewShown
                            val checked = ReadyService.current
                            waitForKeyboard()
                            mark("visible")
                            if (checked != null && checked !== ReadyService.current) throw NoAnswerException()
                            target = if (hidden) laptop.current(pairing.laptops()) else laptop
                            state().edit().putString(COMPUTER, target?.label).apply()
                            record(this)
                        }
                    }, recordHere = {
                        waitForKeyboard()
                        record(this)
                    }, onLocal = ::forgetComputer)
                } catch (error: Exception) {
                    ensureActive()
                    // Google can only hear a new take.
                    if (phoneOnly || take.started) throw error
                    null
                } ?: googleSpeech()
            }
            currentCoroutineContext().ensureActive()
            if (text.isEmpty()) return goBack()
            if (finish(text)) return
            waitingText = text
            showProblem(getString(R.string.text_ready), R.drawable.check)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (google != null) {
                val message = (error as? SpeechProblem)?.messageId ?: R.string.google_failed
                return showProblem(getString(message), sayAgain = true)
            }
            val sign = if (error is NoAnswerException) R.drawable.laptop_off else R.drawable.alert
            showProblem(problemText(error), sign, canSayAgain(error))
        }
    }

    /** A quick focus change can hide the keyboard until Android shows it again. */
    private suspend fun waitForKeyboard() {
        if (!isInputViewShown) {
            asking?.join()
            if (!isInputViewShown) goBack()
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun googleSpeech(): String = coroutineScope {
        ensureActive()
        if (!Microphone.real) throw NoAnswerException()
        show(Step.GOOGLE)
        val service = GoogleSpeech(this@DictationKeyboard)
        google = service
        var timer: Job? = null
        // The computer list must also wait while Google has the microphone.
        PhoneSpeech.hold()
        try {
            service.recognize(
                allowOnline = {
                    if (!state().getBoolean(GoogleSpeech.ONLINE, false)) {
                        val answer = CompletableDeferred<Unit>()
                        consent = answer
                        show(Step.ALLOW)
                        answer.await()
                    }
                },
                starting = { local ->
                    waitForKeyboard()
                    localGoogle = local
                    wave.clear()
                    show(Step.STARTING)
                },
                ready = {
                    if (step == Step.STARTING) {
                        hear(0f, 0f)
                        timer = launch {
                            while (step == Step.LISTENING) {
                                showTime()
                                delay(100)
                            }
                        }
                    }
                },
                level = { if (step == Step.LISTENING) wave.add(it, it) },
                ended = { show(Step.WRITING) },
            )
        } finally {
            PhoneSpeech.release()
            consent = null
            timer?.cancel()
        }
    }

    /** Writes the text and goes back. Returns false when it wrote nothing. */
    private fun finish(text: String): Boolean {
        if (!write(text)) return false
        waitingText = null
        if (google?.isPart == true) {
            showProblem(getString(R.string.google_part))
            // Time to read it. goBack() and a new take end this wait.
            if (fromMaranza) work = scope.launch {
                delay(PART_MS)
                goBack()
            }
        } else goBack()
        return true
    }

    /** Writes nothing and returns false when no field of the app has the focus, or a password field. */
    private fun write(text: String): Boolean {
        val field = currentInputEditorInfo ?: return false
        if (!hasField() || changedField(field) || isPassword(field.inputType)) return false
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
        return current.start(scope, take)
    }

    /** The first sound says that the microphone is open. */
    private fun hear(first: Float, second: Float) {
        if (step == Step.STARTING) {
            listeningSince = SystemClock.elapsedRealtime()
            mark("cue")
            show(Step.LISTENING)
            stop.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        if (step == Step.LISTENING) wave.add(first, second)
    }

    private fun tapButton() {
        if (picker != null && step != Step.LISTENING) return
        // This tap was meant for the last button in this place.
        if (leaving || step != Step.LISTENING && SystemClock.elapsedRealtime() - buttonSince < NEW_BUTTON_MS) return
        stop.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        when (step) {
            Step.PROBLEM -> startWork(currentInputEditorInfo)
            Step.ALLOW -> {
                state().edit().putBoolean(GoogleSpeech.ONLINE, true).apply()
                consent?.complete(Unit)
            }
            Step.LISTENING -> {
                closePicker()
                if (google != null) {
                    show(Step.WRITING)
                    google?.stop()
                } else recorder?.stop()
            }
            else -> Unit
        }
    }

    /** The first line of [message] is the title. */
    private fun showProblem(message: String, sign: Int = R.drawable.alert, sayAgain: Boolean = false) {
        recorder?.stop()
        closePicker()
        // A finished text that still waits for a field is on the computer too.
        if (waitingText == null) forgetComputer()
        problem = message
        problemSign = sign
        canSayAgain = sayAgain
        show(Step.PROBLEM)
    }

    private fun show(next: Step) {
        val isProblem = next == Step.PROBLEM
        if (step != next) buttonSince = SystemClock.elapsedRealtime()
        step = next
        status.text = when (next) {
            Step.CHECKING -> getString(R.string.checking)
            Step.GOOGLE -> getString(R.string.checking_google)
            Step.ALLOW -> getString(R.string.google_prompt)
            Step.STARTING -> getString(R.string.starting)
            Step.LISTENING -> getString(R.string.listening)
            Step.WRITING -> getString(R.string.writing)
            Step.PROBLEM -> problem.substringBefore("\n").removeSuffix(".")
        }
        // The user speaks and does not touch the screen.
        status.keepScreenOn = !isProblem
        more.text = when (next) {
            Step.ALLOW -> getString(R.string.google_explain)
            Step.STARTING, Step.LISTENING, Step.WRITING ->
                if (google != null && !localGoogle) getString(R.string.google_online_note) else null
            Step.PROBLEM -> problem.substringAfter("\n", "")
            else -> null
        }
        more.show(more.text.isNotEmpty())
        sign.setImageResource(problemSign)
        sign.show(isProblem)
        wave.isWriting = next == Step.WRITING
        showComputer()
        time.visibility = if (next == Step.LISTENING) View.VISIBLE else View.INVISIBLE
        stop.setText(when (next) {
            Step.ALLOW -> R.string.google_allow
            Step.PROBLEM -> if (google != null) R.string.try_again else R.string.say_again
            else -> R.string.stop
        })
        stop.setCompoundDrawablesRelativeWithIntrinsicBounds(if (next == Step.LISTENING) R.drawable.stop else R.drawable.speak, 0, 0, 0)
        // Not GONE: then the text would move, and nothing may take the place of Stop for a second tap.
        stop.visibility = if (next == Step.LISTENING || next == Step.ALLOW || isProblem && canSayAgain) View.VISIBLE else View.INVISIBLE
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
        closePicker()
        work?.cancel()
        state().edit().putBoolean(OPEN, false).remove(COMPUTER).apply()
        if (!switchToPreviousInputMethod()) switchToNextInputMethod(false)
    }

    private companion object {
        const val FRESH_MS = 15_000L
        const val FOCUS_LOSS_MS = 3_000L
        const val SHOW_MS = 2_000L
        const val NEW_BUTTON_MS = 600L
        const val TURN_MS = 1_500L
        const val PART_MS = 4_000L
        const val OPEN = "open"
        /** The name of the computer that has the take. */
        const val COMPUTER = "computer"
    }
}
