package com.raythurnvoid.onlywhispers

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.text.style.TextAppearanceSpan
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanIntentResult
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Home and Inference. */
class MainActivity : Activity() {
    private val scope = MainScope()
    private lateinit var pairing: Pairing
    private var scanning: Job? = null
    private var detail: Dialog? = null
    private lateinit var home: LibraryScreen
    private var pickerBinding: String? = null
    private var pickerComputer: PairedLaptop? = null
    private var picked: PickedFile? = null
    private var setup = false
    private var pairingFromKeyboard = false
    private var listFromKeyboard = false
    private var local: Dialog? = null
    private var askingLocal = false
    /** The row under the finger. The list does not change until the finger lifts. */
    private var dragged: View? = null
    private val checkRoute: suspend (Context, Pairing, PairedLaptop) -> Boolean = Laptop.Companion::checkRoute
    /** The tests of the open page, by the ID of the computer. */
    private val tests = mutableMapOf<String, Job>()
    /** The text of the last test, by the ID of the computer. */
    private val states = mutableMapOf<String, Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.main)
        // Home shows texts of the user. Keep them out of the list of recent apps.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        pairing = Pairing(this)
        PhoneSpeech.open(this)
        home = LibraryScreen(this, pairing, ::chooseComputer, ::pickFile, pairAgain = ::findLaptop, recordHere = ::recordHere) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD)
        }
        findViewById<View>(R.id.return_home).setOnClickListener { openHome() }
        findViewById<RadioButton>(R.id.automatic).text = twoLines(getString(R.string.automatic), getString(R.string.automatic_hint))
        val row = findViewById<View>(R.id.phone_model)
        findViewById<RadioGroup>(R.id.method).run {
            check(if (PhoneSpeech.phoneOnly) R.id.phone_only else R.id.automatic)
            setOnCheckedChangeListener { _, id ->
                PhoneSpeech.phoneOnly = id == R.id.phone_only
                showPhone(row)
            }
        }
        scope.launch {
            PhoneSpeech.state.collect { showPhone(row) }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                goBack()
            }
        }
        setup = !PhoneSpeech.phoneOnly && (pairing.laptops().isEmpty() || !localNetworkAllowed())
        if (savedInstanceState == null) openPairing(intent)
        else {
            pairingFromKeyboard = savedInstanceState.getBoolean("pairingFromKeyboard")
            listFromKeyboard = savedInstanceState.getBoolean("listFromKeyboard")
            setup = savedInstanceState.getBoolean("setup")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("pairingFromKeyboard", pairingFromKeyboard)
        outState.putBoolean("listFromKeyboard", listFromKeyboard)
        outState.putBoolean("setup", setup)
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
                chooseComputer()
            }
            wasList -> openHome()
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        startChecks()
        if (setup) chooseComputer() else if (home.chosen == null) openHome()
    }

    private fun startChecks() {
        if (pairing.laptops().isNotEmpty()) ReadyService.start(this)
    }

    private fun chooseComputer() {
        local?.dismiss()
        home.leave()
        setup = true
        findViewById<View>(R.id.library).show(false)
        findViewById<View>(R.id.setup).show(true)
        showPage()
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
        listFromKeyboard = false
        testAll(emptyList())
        findViewById<View>(R.id.setup).show(false)
        findViewById<View>(R.id.library).show(true)
        if (selected == null || !localNetworkAllowed()) return home.withoutComputer()
        val others = if (manual || source != null) emptyList() else laptops.filterNot { it.selected }
        home.open(selected, file, others = others)
    }

    /** A local take is independent of the computer library, even when it disconnects. */
    private fun recordHere() {
        if (!PhoneSpeech.isReady) return chooseComputer()
        if (!Microphone.isAllowed(this)) {
            askingLocal = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), LOCAL_RECORD)
            return
        }
        val dialog = object : Dialog(this, R.style.App) {
            override fun cancel() {
                if (findViewById<View>(R.id.finish_take) == null) return super.cancel()
                detail = AlertDialog.Builder(context)
                    .setMessage(getString(R.string.discard_take, getString(R.string.this_phone)))
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.discard) { _, _ -> dismiss() }
                    .show()
            }
        }
        local = dialog
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setContentView(R.layout.take)
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        val view = dialog.window!!.decorView
        val take = PhoneRecording(this, pairing, null, view)
        view.findViewById<View>(R.id.cancel_take).setOnClickListener { dialog.cancel() }
        val job = scope.launch {
            val text = try {
                take.run()?.getString("text").orEmpty()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                dialog.dismiss()
                if (!PhoneSpeech.isReady) chooseComputer()
                Toast.makeText(this@MainActivity, problemText(error), Toast.LENGTH_LONG).show()
                return@launch
            }
            if (!dialog.isShowing) return@launch
            detail?.dismiss()
            dialog.setContentView(R.layout.transcript)
            dialog.findViewById<Button>(R.id.back)!!.run {
                setText(R.string.home)
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.back, 0, 0, 0)
                setOnClickListener { dialog.dismiss() }
            }
            dialog.findViewById<TextView>(R.id.detail_note)!!.run {
                setText(if (text.isEmpty()) R.string.local_empty else R.string.local_result)
                show(true)
            }
            dialog.findViewById<View>(R.id.copy_text)!!.show(text.isNotEmpty())
            dialog.findViewById<TranscriptView>(R.id.transcript)!!.showText(text)
        }
        dialog.setOnDismissListener {
            job.cancel()
            if (local === dialog) {
                detail?.dismiss()
                local = null
            }
        }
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
            setup && listFromKeyboard -> finish()
            setup && (PhoneSpeech.phoneOnly || pairing.laptops().any { it.selected }) -> openHome()
            setup || !home.back() -> finish()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == LOCAL_RECORD) {
            if (!askingLocal) return
            askingLocal = false
            if (!setup && PhoneSpeech.phoneOnly && Microphone.isAllowed(this)) recordHere()
            else Toast.makeText(this, R.string.refused, Toast.LENGTH_LONG).show()
            return
        }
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
        if (local?.findViewById<View>(R.id.finish_take) != null) local?.dismiss()
        detail?.dismiss()
        showResult("")
        testAll(emptyList())
        super.onStop()
    }

    override fun onDestroy() {
        local?.dismiss()
        home.leave()
        scope.cancel()
        super.onDestroy()
    }

    private fun showPage() {
        if (!setup || dragged != null) return
        val laptops = pairing.laptops()
        val allowed = localNetworkAllowed()
        val list = findViewById<LinearLayout>(R.id.list)
        list.removeAllViews()
        findViewById<View>(R.id.computer_list).show(laptops.isNotEmpty())
        findViewById<TextView>(R.id.state).setText(when {
            !allowed -> R.string.step_network
            laptops.isEmpty() -> R.string.why_pair
            else -> R.string.library_hint
        })
        findViewById<Button>(R.id.add).run {
            setText(when {
                !allowed -> R.string.allow
                laptops.isEmpty() -> R.string.search
                else -> R.string.add
            })
            setOnClickListener {
                if (allowed) findLaptop() else requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), 0)
            }
        }
        testAll(if (allowed) laptops else emptyList())
        showLaptops(list, laptops)
    }

    private fun showPhone(row: View) {
        val (step, percent) = PhoneSpeech.state.value
        val name = R.string.step_phone
        val hint = if (step == PhoneSpeech.Step.NONE) R.string.needs_model else R.string.local_hint
        findViewById<RadioButton>(R.id.phone_only).text = twoLines(getString(R.string.this_phone), getString(hint))
        val state = when (step) {
            PhoneSpeech.Step.NONE -> getString(if (PhoneSpeech.phoneOnly) R.string.phone_required else R.string.phone_optional)
            PhoneSpeech.Step.DOWNLOADING -> getString(R.string.phone_downloading, percent)
            PhoneSpeech.Step.TESTING -> getString(R.string.phone_testing)
            PhoneSpeech.Step.READY -> getString(R.string.model_ready)
            PhoneSpeech.Step.TOO_SLOW -> getString(R.string.phone_slow)
            PhoneSpeech.Step.STOPPED -> getString(R.string.phone_stopped)
            PhoneSpeech.Step.FULL -> getString(R.string.not_saved)
        }
        row.findViewById<TextView>(R.id.number).text = if (step == PhoneSpeech.Step.READY) "✓" else "↓"
        row.findViewById<TextView>(R.id.name).text = twoLines(getString(name), state)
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

    @SuppressLint("AccessibilityFocus")
    private fun showLaptops(list: LinearLayout, laptops: List<PairedLaptop>) {
        val order = laptops.voiceOrder()
        val ids = order.map { it.id }
        for ((index, laptop) in order.withIndex()) {
            val row = layoutInflater.inflate(R.layout.laptop, list, false)
            row.findViewById<RadioButton>(R.id.status_space).text =
                twoLines(laptop.label, getString(R.string.over_tailscale), R.drawable.away)
            row.findViewById<RadioButton>(R.id.name).run {
                isEnabled = localNetworkAllowed()
                val state = if (isEnabled) states[laptop.id] else R.string.not_connected
                text = twoLines(laptop.label, getString(state ?: R.string.looking), when (state) {
                    null -> 0
                    R.string.not_connected, R.string.pair_action -> R.drawable.away
                    else -> R.drawable.here
                })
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
        val page = findViewById<ComputerList>(R.id.computer_list)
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
        val visible = Rect()
        val location = IntArray(2)
        fun scroll() {
            if (dragged !== row) return
            // A tall row can cross the edge while the finger is still in the middle.
            page.getGlobalVisibleRect(visible)
            val edge = minOf(row.height / 4, visible.height() / 4)
            val step = maxOf(row.height / 24, 1)
            when {
                finger < visible.top + edge -> page.scrollBy(0, -step)
                finger > visible.bottom - edge -> page.scrollBy(0, step)
            }
            follow()
            row.postOnAnimation(::scroll)
        }
        row.findViewById<View>(R.id.drag).setOnTouchListener { handle, event ->
            // Use the window coordinates of the visible panel, including in split screen.
            handle.getLocationInWindow(location)
            finger = location[1] + event.y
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

    /** Starts and stops tests, so that only these computers have one. */
    private fun testAll(laptops: List<PairedLaptop>) {
        for (id in tests.keys - laptops.map { it.id }.toSet()) forget(id)
        for (laptop in laptops) tests.getOrPut(laptop.id) { scope.launch { test(laptop.id) } }
    }

    private fun forget(id: String) {
        tests.remove(id)?.cancel()
        states.remove(id)
    }

    /** Tests a computer until it answers, but never during a dictation. It sends no sound and changes no choice. */
    private suspend fun test(id: String) = PhoneSpeech.takes.map { it == 0 }.distinctUntilChanged().collectLatest { isFree ->
        while (isFree && (states[id] ?: R.string.not_connected) == R.string.not_connected) {
            val laptop = pairing.laptops().find { it.id == id } ?: return@collectLatest
            val state = try {
                if (checkRoute(this, pairing, laptop)) R.string.is_near else R.string.over_tailscale
            } catch (error: CancellationException) {
                throw error
            } catch (_: UnknownPhoneException) {
                R.string.pair_action
            } catch (_: LaptopException) {
                // It is busy or has an old version, but it answered.
                R.string.connected
            } catch (_: Exception) {
                R.string.not_connected
            }
            // Closing a connection can finish after the page or the test has stopped.
            currentCoroutineContext().ensureActive()
            // The same state again must not draw the page: TalkBack would lose its place.
            if (states.put(id, state) != state) showPage()
            delay(RETRY_MS)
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
                val isRemoved = pairing.remove(laptop.id)
                showResult(if (isRemoved) "" else getString(R.string.choice_failed))
            }
            .setNegativeButton(R.string.cancel, null)
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setOnDismissListener { detail = null }
                show()
            }
    }

    private fun showResult(text: String) {
        findViewById<TextView>(R.id.result).run {
            this.text = text
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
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
            data?.getStringExtra(NearActivity.TEXT)?.let { showResult(it) }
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
            // Its last test can be older than this pairing.
            forget(laptop.id)
            startChecks()
            if (pairingFromKeyboard) return finish()
            showResult(getString(R.string.paired, laptop.name))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            showResult(problemText(error))
        }
    }

    private companion object {
        const val SCAN = 1
        const val NEAR = 2
        const val RECORD = 3
        const val IMPORT = 4
        const val LOCAL_RECORD = 5
        const val RETRY_MS = 5_000L
    }
}
