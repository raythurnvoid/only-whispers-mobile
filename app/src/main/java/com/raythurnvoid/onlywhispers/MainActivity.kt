package com.raythurnvoid.onlywhispers

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ImageSpan
import android.text.style.TextAppearanceSpan
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanIntentResult
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Home, the computer list and the setup page. */
class MainActivity : Activity() {
    private val scope = MainScope()
    private lateinit var pairing: Pairing
    private var scanning: Job? = null
    private var testing: Job? = null
    private var looking: Job? = null
    private var detail: Dialog? = null
    private lateinit var home: LibraryScreen
    private var pickerBinding: String? = null
    private var pickerComputer: PairedLaptop? = null
    private var picked: PickedFile? = null
    private var setup = false
    private var keyboardSetup = false
    private var pairingFromKeyboard = false
    private var listFromKeyboard = false
    private var phoneRow: View? = null
    /** The row under the finger. The list does not change until the finger lifts. */
    private var dragged: View? = null
    /** What the last search said, by the ID of the laptop. */
    private val isNear = mutableMapOf<String, Boolean>()

    private class Step(val name: Int, val why: Int, val picture: Int, val button: Int, val isDone: Boolean, val start: () -> Unit)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.main)
        // The try field can hold a text of the user. Keep it out of the list of recent apps.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        pairing = Pairing(this)
        PhoneSpeech.open(this)
        home = LibraryScreen(this, pairing, ::chooseComputer, ::pickFile, pairAgain = ::findLaptop) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD)
        }
        findViewById<View>(R.id.return_home).setOnClickListener { openHome() }
        findViewById<View>(R.id.keyboard_setup).setOnClickListener {
            keyboardSetup = true
            showResult("")
        }
        scope.launch {
            PhoneSpeech.state.collect { phoneRow?.let(::showPhone) }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                goBack()
            }
        }
        val practice = findViewById<TextView>(R.id.try_field)
        val open = findViewById<Button>(R.id.open_transcript)
        open.setOnClickListener { openTranscript(practice.text.toString()) }
        practice.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(text: Editable) {
                open.visibility = if (text.isNotEmpty()) View.VISIBLE else View.GONE
            }
            override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) {}
        })
        findViewById<View>(R.id.add).setOnClickListener { findLaptop() }
        findViewById<View>(R.id.page).setOnApplyWindowInsetsListener { page, insets ->
            if (Build.VERSION.SDK_INT >= 30) measureKeyboard(insets.getInsets(WindowInsets.Type.ime()).bottom)
            page.onApplyWindowInsets(insets)
        }
        if (savedInstanceState == null) openPairing(intent)
        else {
            pairingFromKeyboard = savedInstanceState.getBoolean("pairingFromKeyboard")
            listFromKeyboard = savedInstanceState.getBoolean("listFromKeyboard")
            setup = savedInstanceState.getBoolean("setup")
            keyboardSetup = savedInstanceState.getBoolean("keyboardSetup")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("pairingFromKeyboard", pairingFromKeyboard)
        outState.putBoolean("listFromKeyboard", listFromKeyboard)
        outState.putBoolean("setup", setup)
        outState.putBoolean("keyboardSetup", keyboardSetup)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openPairing(intent)
    }

    private fun openPairing(request: Intent) {
        val wasList = listFromKeyboard
        pairingFromKeyboard = request.action == "com.raythurnvoid.onlywhispers.PAIR"
        listFromKeyboard = false
        when {
            pairingFromKeyboard -> findLaptop()
            request.action == "com.raythurnvoid.onlywhispers.COMPUTERS" -> home.discardThen {
                listFromKeyboard = true
                keyboardSetup = false
                chooseComputer()
            }
            wasList -> openHome()
        }
    }

    /** The voice keyboard gets the height of the keyboard that the user opens in the try field. */
    private fun measureKeyboard(height: Int) {
        if (height <= 0 || isInMultiWindowMode || !findViewById<View>(R.id.try_field).hasFocus()) return
        val chosen = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        if (chosen?.startsWith("$packageName/") == false) saveKeyboardHeight(height)
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        startChecks()
        if (setup) chooseComputer() else if (home.chosen == null) openHome()
    }

    private fun startChecks() {
        if (Microphone.isAllowed(this) && pairing.laptops().isNotEmpty() &&
            getSystemService(InputMethodManager::class.java).enabledInputMethodList.any { it.packageName == packageName }) {
            ReadyService.start(this)
        }
    }

    private fun chooseComputer() {
        home.leave()
        setup = true
        findViewById<View>(R.id.library).show(false)
        findViewById<View>(R.id.setup).show(true)
        showPage()
        look()
    }

    private fun openHome(manual: Boolean = false) {
        val file = picked
        picked = null
        val source = pickerComputer
        pickerComputer = null
        setup = false
        showResult("")
        val laptops = pairing.laptops()
        val selected = source ?: laptops.find { it.selected }
        if (selected == null && laptops.isEmpty()) keyboardSetup = true
        if (selected == null || !localNetworkAllowed()) return chooseComputer()
        listFromKeyboard = false
        looking?.cancel()
        testing?.cancel()
        keyboardSetup = false
        findViewById<View>(R.id.setup).show(false)
        findViewById<View>(R.id.library).show(true)
        val others = if (manual || source != null) emptyList() else laptops.filterNot { it.selected }
        home.open(selected, file, others = others)
    }

    private fun pickFile(binding: String) {
        pickerBinding = binding
        pickerComputer = home.chosen
        home.leave()
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }, IMPORT)
        } catch (_: android.content.ActivityNotFoundException) {
            pickerBinding = null
            openHome()
            android.widget.Toast.makeText(this, R.string.import_read, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    // Android 13 and later use the callback registered in onCreate.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Android 10 to 12")
    override fun onBackPressed() = goBack()

    private fun goBack() {
        when {
            setup && keyboardSetup && (listFromKeyboard || pairing.laptops().isNotEmpty()) -> {
                keyboardSetup = false
                showResult("")
            }
            setup && listFromKeyboard -> finish()
            setup && localNetworkAllowed() && pairing.laptops().any { it.selected } -> openHome()
            setup || !home.back() -> finish()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RECORD) {
            home.recordPermission(allowed(Manifest.permission.RECORD_AUDIO))
            return
        }
        // After two refusals Android does not ask any more.
        showResult(if (PackageManager.PERMISSION_DENIED in grantResults) getString(R.string.refused) else "")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && ::home.isInitialized) home.stopPlaying()
    }

    /** A second finger must not tap or drag anything during a drag. */
    override fun dispatchTouchEvent(event: MotionEvent) =
        dragged != null && event.actionMasked == MotionEvent.ACTION_POINTER_DOWN || super.dispatchTouchEvent(event)

    /** The result is old when the user comes back. */
    override fun onStop() {
        dragged = null
        home.leave()
        scanning?.cancel()
        testing?.cancel()
        looking?.cancel()
        detail?.dismiss()
        showResult("")
        super.onStop()
    }

    internal fun openTranscript(value: String): TranscriptView {
        val dialog = Dialog(this, R.style.App)
        dialog.window!!.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setContentView(R.layout.transcript)
        val view = dialog.findViewById<TranscriptView>(R.id.transcript)
        view.fitsSystemWindows = true
        view.showText(value)
        view.findViewById<View>(R.id.back).setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { detail = null }
        detail = dialog
        dialog.show()
        return view
    }

    override fun onDestroy() {
        home.leave()
        scope.cancel()
        super.onDestroy()
    }

    /** What the big button does, in this order. */
    private fun steps(): List<Step> {
        if (keyboardSetup) {
            val keyboards = getSystemService(InputMethodManager::class.java).enabledInputMethodList
            return listOf(
                Step(R.string.step_keyboard, 0, R.drawable.keyboard, R.string.turn_on, keyboards.any { it.packageName == packageName }) {
                    startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                },
                Step(R.string.step_microphone, 0, R.drawable.speak, R.string.allow, Microphone.isAllowed(this)) {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 0)
                },
            )
        }
        return listOf(
            Step(R.string.step_network, R.string.why_network, R.drawable.wifi, R.string.allow, localNetworkAllowed()) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), 0)
            },
            Step(R.string.step_pair, R.string.why_pair, R.drawable.laptop, R.string.search, pairing.laptops().isNotEmpty()) { findLaptop() },
        )
    }

    private fun showPage() {
        if (!setup || dragged != null) return
        val steps = steps()
        val laptops = pairing.laptops()
        val chosen = laptops.find { it.selected }
        val next = steps.firstOrNull { !it.isDone }
        findViewById<TextView>(R.id.title).setText(when {
            keyboardSetup -> if (laptops.isEmpty()) R.string.setup_title else R.string.keyboard_setup
            laptops.isEmpty() -> R.string.pair_computer
            else -> R.string.choose_computer
        })
        val list = findViewById<LinearLayout>(R.id.list)
        list.removeAllViews()
        val isOne = next != null && !keyboardSetup
        findViewById<View>(R.id.one).show(isOne)
        findViewById<View>(R.id.add).show(!keyboardSetup && laptops.isNotEmpty() && localNetworkAllowed())
        findViewById<View>(R.id.keyboard_setup).show(!keyboardSetup)
        findViewById<View>(R.id.return_home).show(chosen != null && localNetworkAllowed())
        findViewById<View>(R.id.main).show(keyboardSetup || next != null || chosen != null)
        when {
            keyboardSetup -> {
                steps.forEachIndexed { i, step ->
                    list.addView(stepRow(list).also {
                        showStep(it, i + 1, step.name, null, step.isDone, step == next)
                    })
                }
                list.addView(stepRow(list).also { showComputers(it, laptops) })
                list.addView(stepRow(list).also(::showPhone))
            }
            next != null -> showOne(next)
            else -> showLaptops(list, laptops)
        }
        if (next != null) return button(next.button, next.start)
        if (keyboardSetup) return button(R.string.start_dictating, ::startDictating)
        if (chosen == null) return
        val isTested = findViewById<View>(R.id.try_field).visibility == View.VISIBLE
        button(if (isTested) R.string.test_again else R.string.test) {
            if (testing?.isActive != true) testing = scope.launch { test() }
        }
    }

    private fun button(text: Int, action: () -> Unit) = findViewById<Button>(R.id.main).run {
        val isPlain = text == R.string.test || text == R.string.test_again
        setBackgroundResource(if (isPlain) R.drawable.stone_button else R.drawable.primary_button)
        if (isPlain) setTextColor(getColor(R.color.ink)) else setTextColor(0xfffffaf3.toInt())
        setText(text)
        setOnClickListener { action() }
    }

    private fun startDictating() {
        val field = findViewById<EditText>(R.id.try_field)
        if (field.visibility != View.VISIBLE) {
            val chosen = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            showResult(if (chosen?.startsWith("$packageName/") == true) "" else getString(R.string.switch_keyboard))
            field.show(true)
        }
        field.requestFocus()
        getSystemService(InputMethodManager::class.java).showSoftInput(field, 0)
    }

    private fun showComputers(row: View, laptops: List<PairedLaptop>) {
        val name = if (laptops.size > 1) R.string.computers else R.string.step_computer
        val names = laptops.voiceOrder().joinToString { it.label }.ifEmpty { getString(R.string.why_computer) }
        showStep(row, 3, name, names, laptops.isNotEmpty())
        if (laptops.isEmpty()) return action(row, name, R.string.search) { findLaptop() }
        action(row, name, R.string.edit_text) {
            keyboardSetup = false
            showResult("")
        }
    }

    private fun showPhone(row: View) {
        phoneRow = row
        val (step, percent) = PhoneSpeech.state.value
        val name = R.string.step_phone
        val state = when (step) {
            PhoneSpeech.Step.NONE -> getString(R.string.phone_optional)
            PhoneSpeech.Step.DOWNLOADING -> getString(R.string.phone_downloading, percent)
            PhoneSpeech.Step.TESTING -> getString(R.string.phone_testing)
            PhoneSpeech.Step.READY -> null
            PhoneSpeech.Step.TOO_SLOW -> getString(R.string.phone_slow)
            PhoneSpeech.Step.STOPPED -> getString(R.string.phone_stopped)
            PhoneSpeech.Step.FULL -> getString(R.string.not_saved)
        }
        showStep(row, 4, name, state, step == PhoneSpeech.Step.READY)
        // TalkBack reads each new state, but not each percent.
        row.findViewById<View>(R.id.name).accessibilityLiveRegion =
            if (step == PhoneSpeech.Step.DOWNLOADING) View.ACCESSIBILITY_LIVE_REGION_NONE else View.ACCESSIBILITY_LIVE_REGION_POLITE
        row.findViewById<ProgressBar>(R.id.progress).run {
            show(step == PhoneSpeech.Step.DOWNLOADING)
            progress = percent
        }
        when (step) {
            PhoneSpeech.Step.DOWNLOADING, PhoneSpeech.Step.TESTING -> row.findViewById<View>(R.id.action).show(false)
            PhoneSpeech.Step.READY -> action(row, name, R.string.phone_remove) { PhoneSpeech.remove() }
            else -> action(row, name, if (step == PhoneSpeech.Step.NONE) R.string.phone_download else R.string.try_again) {
                PhoneSpeech.download(this)
            }
        }
    }

    private fun action(row: View, name: Int, text: Int, start: () -> Unit) = row.findViewById<Button>(R.id.action).run {
        show(true)
        setText(text)
        contentDescription = getString(R.string.step_action, getString(text), getString(name))
        setOnClickListener { start() }
    }

    private fun showStep(row: View, number: Int, name: Int, why: String?, isDone: Boolean, isNext: Boolean = false) {
        row.findViewById<TextView>(R.id.number).run {
            val (color, disc) = when {
                isDone -> R.color.laurel to R.color.paper
                isNext -> R.color.tab_ink to R.color.tab_stone
                else -> R.color.muted_ink to R.color.paper
            }
            text = if (isDone) "✓" else "$number"
            setTextColor(getColor(color))
            backgroundTintList = getColorStateList(disc)
        }
        row.findViewById<TextView>(R.id.name).run {
            text = if (why != null) twoLines(getString(name), why) else getString(name)
            if (isNext) setTextColor(getColor(R.color.ink))
            contentDescription = if (isDone) getString(R.string.done, text) else null
        }
    }

    private fun stepRow(list: LinearLayout) = layoutInflater.inflate(R.layout.step, list, false)

    private fun showOne(step: Step) {
        findViewById<ImageView>(R.id.picture).run {
            setImageResource(step.picture)
            backgroundTintList = getColorStateList(R.color.tab_stone)
        }
        findViewById<TextView>(R.id.name).run {
            show(step.name != R.string.step_pair)
            setText(step.name)
        }
        findViewById<TextView>(R.id.state).run {
            val state = getString(step.why)
            // TalkBack reads it at each change, also when it is the same.
            if (text.toString() != state) text = state
        }
    }

    @SuppressLint("AccessibilityFocus")
    private fun showLaptops(list: LinearLayout, laptops: List<PairedLaptop>) {
        val order = laptops.voiceOrder()
        val ids = order.map { it.id }
        for ((index, laptop) in order.withIndex()) {
            val row = layoutInflater.inflate(R.layout.laptop, list, false)
            row.findViewById<RadioButton>(R.id.status_space).text =
                twoLines(laptop.label, state(laptop, nearby = false), R.drawable.away)
            row.findViewById<RadioButton>(R.id.name).run {
                text = twoLines(laptop.label, state(laptop), sign(laptop))
                isChecked = laptop.selected
                setOnClickListener {
                    if (pairing.select(laptop.id)) openHome(manual = true) else showResult(getString(R.string.choice_failed))
                }
                for ((text, to) in listOf(R.string.move_up to index - 1, R.string.move_down to index + 1)) {
                    if (to in ids.indices) ViewCompat.addAccessibilityAction(this, getString(text)) { _, _ ->
                        move(ids, index, to)
                        // The rows are new. Without this, a screen reader loses the computer that the user moves.
                        list.getChildAt(to).findViewById<View>(R.id.name)
                            .performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
                        true
                    }
                }
            }
            row.findViewById<View>(R.id.drag).show(ids.size > 1)
            letDrag(row, list, ids, index)
            menu(row.findViewById(R.id.menu), laptop)
            list.addView(row)
        }
    }

    private fun move(ids: List<String>, from: Int, to: Int) {
        val moved = ids.toMutableList().apply { add(to, removeAt(from)) }
        // The saved list can be newer than the page. A computer that is new in it goes last.
        val order = pairing.laptops().voiceOrder()
        val next = order.indices.sortedBy { i -> moved.indexOf(order[i].id).let { if (it < 0) ids.size else it } }
        showResult(if (pairing.setVoiceOrder(order, next.toIntArray())) "" else getString(R.string.choice_failed))
    }

    /** The row follows the finger and the others make room. */
    @SuppressLint("ClickableViewAccessibility")
    private fun letDrag(row: View, list: LinearLayout, ids: List<String>, from: Int) {
        val page = findViewById<ScrollView>(R.id.setup)
        var to = from
        var start = 0f
        var finger = 0f
        fun follow() {
            row.translationY = (finger + page.scrollY - start).coerceIn(-row.top.toFloat(), (list.height - row.bottom).toFloat())
            // Another row stays above this one while its middle is free.
            val next = ids.indices.count { i ->
                val other = list.getChildAt(i)
                i != from && (other.top + other.bottom) / 2 < row.y + if (i > from) row.height else 0
            }
            if (next == to) return
            to = next
            for (i in ids.indices) if (i != from) list.getChildAt(i).animate().setDuration(150).translationY(when (i) {
                in from..to -> -row.height.toFloat()
                in to..from -> row.height.toFloat()
                else -> 0f
            })
        }
        fun scroll() {
            if (dragged !== row) return
            val top = IntArray(2).also(row::getLocationInWindow)[1] - IntArray(2).also(page::getLocationInWindow)[1]
            val hidden = minOf(top, 0) + maxOf(top + row.height - page.height, 0)
            val step = page.height / 100
            page.scrollBy(0, hidden.coerceIn(-step, step))
            follow()
            row.postOnAnimation(::scroll)
        }
        row.findViewById<View>(R.id.drag).setOnTouchListener { _, event ->
            finger = event.rawY
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                dragged = row
                start = finger + page.scrollY
                row.parent.requestDisallowInterceptTouchEvent(true)
                row.setBackgroundResource(R.drawable.stone_panel)
                row.translationZ = row.height / 10f
                scroll()
            } else if (dragged === row) {
                if (event.actionMasked == MotionEvent.ACTION_MOVE) follow()
                else {
                    dragged = null
                    // Android cancels the touch when it takes it for itself.
                    if (event.actionMasked == MotionEvent.ACTION_UP && to != from) move(ids, from, to) else showPage()
                }
            }
            true
        }
    }

    private fun sign(laptop: PairedLaptop) = when (isNear[laptop.id]) {
        true -> R.drawable.here
        false -> R.drawable.away
        null -> 0
    }

    private fun state(laptop: PairedLaptop, nearby: Boolean? = isNear[laptop.id]) = getString(
        when (nearby) {
            true -> R.string.is_near
            false -> if (laptop.tailscale != null) R.string.not_near_vpn else R.string.not_near
            null -> if (laptop.address.relayUrl() == null) R.string.looking else R.string.laptop_office
        },
    )

    private fun menu(button: View, laptop: PairedLaptop) {
        button.visibility = View.VISIBLE
        button.contentDescription = getString(R.string.menu, laptop.label)
        button.setOnClickListener {
            PopupMenu(this, button).run {
                menu.add(R.string.nickname).setOnMenuItemClickListener {
                    val field = EditText(this@MainActivity, null, 0, R.style.PrivateField).apply {
                        setText(laptop.nickname)
                        hint = laptop.name
                    }
                    detail = AlertDialog.Builder(this@MainActivity).setTitle(R.string.nickname).setView(field)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.save) { _, _ ->
                            if (pairing.rename(laptop.id, field.text.toString())) showPage()
                            else showResult(getString(R.string.choice_failed))
                        }.create().apply {
                            setOnDismissListener { detail = null }
                            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                            show()
                        }
                    true
                }
                menu.add(R.string.remove).setOnMenuItemClickListener {
                    askToRemove(laptop)
                    true
                }
                show()
            }
        }
    }

    /** The first line is bigger. */
    private fun twoLines(first: String, second: String, sign: Int = 0): CharSequence = SpannableStringBuilder().apply {
        append(first, TextAppearanceSpan(this@MainActivity, R.style.Reading), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        append("\n")
        if (sign != 0) append(" ", ImageSpan(this@MainActivity, sign, ImageSpan.ALIGN_BASELINE), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE).append("  ")
        append(second)
    }

    /** Asks each laptop if it is near. With a relay it can work from everywhere, so there the answer says nothing. */
    private fun look() {
        looking?.cancel()
        if (!localNetworkAllowed()) return
        looking = scope.launch {
            for (laptop in pairing.laptops().filter { it.address.relayUrl() == null }) launch {
                isNear[laptop.id] = LaptopFinder.find(listOf(laptop.id)).isNotEmpty()
                showPage()
            }
        }
    }

    private fun findLaptop() {
        setup = true
        startActivityForResult(Intent(this, NearActivity::class.java), NEAR)
    }

    private fun askToRemove(laptop: PairedLaptop) {
        detail = AlertDialog.Builder(this)
            .setMessage(getString(R.string.remove_laptop, laptop.label))
            .setPositiveButton(R.string.remove) { _, _ ->
                testing?.cancel()
                val isRemoved = pairing.remove(laptop.id)
                if (pairing.laptops().isEmpty() && !listFromKeyboard) keyboardSetup = true
                showResult(if (isRemoved) "" else getString(R.string.choice_failed))
            }
            .setNegativeButton(R.string.cancel, null)
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setOnDismissListener { detail = null }
                show()
            }
    }

    private fun showResult(text: String, isGood: Boolean = false) {
        findViewById<TextView>(R.id.result).run {
            this.text = text
            setTextColor(getColor(if (isGood) R.color.laurel else R.color.ink))
            setCompoundDrawablesRelativeWithIntrinsicBounds(if (isGood) R.drawable.check else 0, 0, 0, 0)
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        findViewById<View>(R.id.try_field).visibility = if (isGood) View.VISIBLE else View.GONE
        if (!isGood) findViewById<TextView>(R.id.try_field).text = ""
        showPage()
    }

    private fun allowed(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun scan() {
        val options = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("")
            .setTimeout(120_000L)
            .setBeepEnabled(false)
            .setOrientationLocked(false)
            // Its text says "restart the device".
            .addExtra(Intents.Scan.SHOW_MISSING_CAMERA_PERMISSION_DIALOG, false)
        startActivityForResult(options.createScanIntent(this), SCAN)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == IMPORT) {
            val binding = pickerBinding
            pickerBinding = null
            val uri = data?.data
            if (binding != null && resultCode == RESULT_OK && uri != null && uri.scheme == "content") {
                picked = PickedFile(binding, uri)
            }
            return
        }
        if (requestCode == NEAR) {
            if (pairingFromKeyboard && resultCode != NearActivity.SCAN) {
                if (resultCode == RESULT_OK) startChecks()
                data?.getStringExtra(NearActivity.TEXT)?.let { android.widget.Toast.makeText(this, it, android.widget.Toast.LENGTH_SHORT).show() }
                return finish()
            }
            if (resultCode == RESULT_OK && !keyboardSetup && !listFromKeyboard && pairing.laptops().size == 1) {
                setup = false // onResume opens the first computer.
            } else data?.getStringExtra(NearActivity.TEXT)?.let { showResult(it) }
            if (resultCode == NearActivity.SCAN) scan()
        }
        if (requestCode != SCAN) return
        if (data?.getBooleanExtra(Intents.Scan.MISSING_CAMERA_PERMISSION, false) == true)
            return showResult(getString(R.string.no_camera))
        // Null when the user went back.
        val qrCode = ScanIntentResult.parseActivityResult(resultCode, data).contents
        if (qrCode == null) {
            if (pairingFromKeyboard) finish()
            return
        }
        scanning = scope.launch { pair(qrCode) }
    }

    private suspend fun pair(qrCode: String) {
        val (scanned, code) = readQrCode(qrCode) ?: return showResult(getString(R.string.wrong_qr_code))
        showResult(getString(R.string.pairing))
        try {
            val laptop = Laptop.pair(this, pairing.phoneKey(), scanned, code)
            pairing.add(laptop)
            startChecks()
            if (pairingFromKeyboard) return finish()
            if (!keyboardSetup && !listFromKeyboard && pairing.laptops().size == 1) {
                openHome()
            } else {
                showResult(getString(R.string.paired, laptop.name))
                look()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            showResult(problemText(error))
        }
    }

    /** New laptops can check both routes without sending sound. */
    private suspend fun test() {
        showResult(getString(R.string.testing))
        try {
            val started = SystemClock.elapsedRealtime()
            val chosen = pairing.laptops().firstOrNull { it.selected } ?: return
            val routes = Laptop.checkRoutes(this, pairing, chosen)
            if (routes != null) {
                val (local, vpn) = routes
                isNear[chosen.id] = local
                val message = when {
                    local && vpn -> R.string.test_both
                    vpn -> R.string.test_vpn
                    else -> R.string.test_local
                }
                return showResult(getString(message), isGood = true)
            }
            val laptop = Laptop.connect(this, pairing.phoneKey(), listOf(chosen))
            try {
                val sound = Channel<ByteArray>(1).apply { trySend(ByteArray(Laptop.SAMPLE_RATE * 2)); close() }
                try {
                    laptop.dictate(sound, test = true)
                } catch (error: LaptopException) {
                    if (error.code != "no_speech") throw error
                }
                val seconds = (SystemClock.elapsedRealtime() - started) / 1000f
                pairing.putFirst(laptop.paired.id)
                isNear[laptop.paired.id] = true
                showResult(getString(R.string.test_result, seconds), isGood = true)
            } finally {
                laptop.close()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (error !is NoAnswerException) {
                showResult(problemText(error))
                return look()
            }
            pairing.laptops().find { it.selected }?.let { isNear[it.id] = false }
            showResult(getString(R.string.offline))
        }
    }

    private companion object {
        const val SCAN = 1
        const val NEAR = 2
        const val RECORD = 3
        const val IMPORT = 4
    }
}
