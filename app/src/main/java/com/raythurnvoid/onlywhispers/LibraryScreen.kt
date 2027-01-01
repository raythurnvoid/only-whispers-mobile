package com.raythurnvoid.onlywhispers

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.widget.AbsListView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.json.JSONObject

/** All private views belong to one visible session on one computer. */
internal class LibraryScreen(
    private val activity: Activity,
    private val pairing: Pairing,
    private val choose: () -> Unit,
    private val pickFile: (String) -> Unit,
    private val connect: suspend (List<PairedLaptop>, (PairedLaptop) -> Unit) -> LibraryControl = { candidates, connected ->
        Library.connect(activity, pairing, candidates, connected = connected)
    },
    private val pairAgain: () -> Unit = choose,
    private val recordHere: () -> Unit = {},
    private val askForMicrophone: () -> Unit,
) {
    private val root = activity.findViewById<View>(R.id.library)
    private val body = root.findViewById<FrameLayout>(R.id.body)
    private val browse = root.findViewById<View>(R.id.browse)
    private val computer = root.findViewById<Button>(R.id.computer)
    private val heading = root.findViewById<TextView>(R.id.heading)
    private val list = root.findViewById<ListView>(R.id.items)
    private val day = root.findViewById<TextView>(R.id.day)
    private val notice = root.findViewById<TextView>(R.id.notice)
    private val reconnect = root.findViewById<Button>(R.id.reconnect)
    private val record = root.findViewById<Button>(R.id.record)
    private val create = root.findViewById<Button>(R.id.new_text)
    private val query = root.findViewById<EditText>(R.id.query)
    private val addWords = root.findViewById<Button>(R.id.add_words)
    private val newer = root.findViewById<Button>(R.id.newer)
    private val rows = LibraryRows(activity, ::itemAction)
    private val reads = TranscriptReads(activity::writeClip)
    private var scope = MainScope()
    private var link: LibraryControl? = null
    var chosen: PairedLaptop? = null
        private set
    private var expanded = false
    private var retention = ""
    private var h: String? = null
    private var d: String? = null
    private var search: Job? = null
    private var playing: Job? = null
    private var dialog: AlertDialog? = null
    private var current: JSONObject? = null
    private var field = "text"
    private var detail: TranscriptView? = null
    private var editor: View? = null
    private var recording: PhoneRecording? = null
    private var asking = false
    private var writing = false
    private var pending: JSONObject? = null
    private var stopTask: Button? = null
    private val generation get() = reads.page
    private var paging = false
    private var scrolling = false
    private val words get() = rows.words
    private val name get() = chosen?.label.orEmpty()

    init {
        computer.setOnClickListener { discardThen(choose) }
        root.findViewById<View>(R.id.home).setOnClickListener { discardThen { tab(false) } }
        root.findViewById<View>(R.id.words).setOnClickListener { discardThen { tab(true) } }
        root.findViewById<View>(R.id.more).setOnClickListener { more(it) }
        newer.setOnClickListener { reads.leave(); load() }
        create.setOnClickListener { edit(R.string.new_transcript, "") { text ->
            write("history.create", JSONObject(), "text", text)
        } }
        record.setOnClickListener {
            if (PhoneSpeech.phoneOnly) recordHere()
            else if (Microphone.isAllowed(activity)) beginRecording()
            else {
                asking = true
                askForMicrophone()
            }
        }
        query.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(text: Editable) {
                if (link == null || !words) return
                updateAddWords()
                reads.leave()
                paging = false
                rows.clear()
                search?.cancel()
                search = scope.launch { delay(300); load() }
            }
            override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) {}
        })
        addWords.setOnClickListener {
            val value = query.text.toString()
            if (!validSpelling(value, batch = true)) message(R.string.invalid_word)
            else if (d != null) write("words.add", JSONObject().put("d", d), "words", value)
        }
        list.adapter = rows
        list.setOnItemClickListener { _, view, index, _ ->
            val item = rows.getItem(index)
            if (words) wordMenu(item, view) else read(item)
        }
        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView, state: Int) {
                scrolling = state != AbsListView.OnScrollListener.SCROLL_STATE_IDLE
            }
            override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                if (!words && total > 0) day.text = rows.day(first)
                if (!scrolling || paging || total == 0 || current != null) return
                if (first + visible >= total - 2 && rows.pages.last().stringOrNull("next") != null) load(1)
                else if (first <= 1 && rows.pages.first().stringOrNull("previous") != null) load(-1)
            }
        })
    }

    fun withoutComputer() {
        leave()
        rows.words = false
        computer.setText(R.string.inference)
        state(if (PhoneSpeech.phoneOnly) R.string.local_home else R.string.no_library)
        root.findViewById<View>(R.id.tabs).show(false)
    }

    private fun showComputer(target: PairedLaptop) {
        root.findViewById<View>(R.id.tabs).show(true)
        chosen = target
        computer.text = name
        computer.contentDescription = activity.getString(R.string.computer_button, name)
    }

    fun open(target: PairedLaptop, file: PickedFile? = null, receipt: JSONObject? = null, others: List<PairedLaptop> = emptyList()) {
        if (chosen == target && scope.isActive) return
        leave()
        scope = MainScope()
        showComputer(target)
        pending = receipt
        state(R.string.connecting)
        work {
            val candidates = if (file == null && receipt == null) listOf(target) + others else listOf(target)
            // Even a refused hello or a lost reply belongs to the computer that answered.
            val connection = WaitingWords.connectHome { connect(candidates) { if (isActive) showComputer(it) } }
            if (!isActive) {
                connection.close()
                return@work
            }
            link = connection
            val laptop = chosen ?: target
            WaitingWords.home = laptop to connection
            work { WaitingWords.send(pairing, laptop) { connection } }
            retention = connection.hello.optString("retention")
            d = connection.hello.stringOrNull("d")
            h = connection.hello.stringOrNull("h")
            if (receipt != null && receipt.getString("binding") == connection.hello.stringOrNull("binding")) try {
                val status = JSONObject(receipt, arrayOf("action", "operation", "discarded"))
                if (receipt.optBoolean("discarded") && connection.hello.allowed("discarded") && connection.hello.allowed("home")) {
                    expanded = true
                    connection.call("changes", JSONObject().view(true))
                }
                if (receipt.optBoolean("discarded") != expanded ||
                    connection.call("operation.status", status).optString("state") != "done") message(R.string.uncertain)
            } catch (error: LaptopException) {
                if (error.code == "denied") throw error
                message(R.string.uncertain)
            }
            pending = null
            tab(words)
            if (file != null) {
                if (file.binding == connection.hello.stringOrNull("binding") && canImport()) {
                    confirm(activity.getString(R.string.import_confirm, name), R.string.send_file) { startImport(file) }
                } else message(R.string.import_changed)
            }
            work { connection.watch() }
            work {
                while (isActive && link === connection) {
                    delay(5000)
                    if (link === connection) try {
                        changes(connection)
                    } catch (error: LaptopException) {
                        if (error.code != "busy") throw error
                    }
                }
            }
        }
    }

    fun leave() {
        scope.cancel()
        val old = link
        link = null
        WaitingWords.home = null
        if (old != null) MainScope().launch { old.close() }
        chosen = null
        h = null
        d = null
        asking = false
        writing = false
        pending = null
        stopTask = null
        expanded = false
        recording = null
        query.text.clear()
        clearDetails()
        rows.clear()
        computer.text = ""
        computer.contentDescription = null
        day.text = ""
        notice.text = ""
        state(0)
    }

    private fun work(action: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = scope.launch {
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!isActive) return@launch
            val code = (error as? LaptopException)?.code
            if (link != null && code != null && code != "denied" && code != "unsupported") {
                when (code) {
                    "gone" -> { rows.clear(); clearDetails(); load(); message(R.string.gone) }
                    "stale" -> if (editor != null) conflict() else { clearDetails(); load(); message(R.string.conflict) }
                    "duplicate" -> message(R.string.word_duplicate)
                    "busy" -> message(R.string.busy)
                    "partial" -> message(R.string.partial)
                    "history_off" -> message(R.string.history_off)
                    "invalid" -> message(R.string.invalid_value)
                    "not_ready" -> message(R.string.not_ready_history)
                    "audio_gone" -> message(R.string.sound_missing)
                    "no_space" -> message(R.string.no_space)
                    "declined" -> message(R.string.import_declined)
                    "bad_media" -> message(R.string.import_read)
                    "cancelled" -> message(R.string.cancelled)
                    "model_setup" -> message(R.string.model_setup)
                    "no_speech" -> message(R.string.no_speech)
                    else -> message(R.string.action_failed)
                }
            } else {
                val target = chosen ?: return@launch
                val uncertain = writing || recording?.stopped == true
                val receipt = if (code != "denied" && error !is UnknownPhoneException) pending else null
                leave()
                pending = receipt
                showComputer(target)
                if (PhoneSpeech.phoneOnly) rows.words = false
                state(when {
                    uncertain -> R.string.uncertain
                    code == "update" || code == "unsupported" -> R.string.update_computer
                    code == "busy" -> R.string.busy
                    error is UnknownPhoneException -> R.string.pair_again
                    code == "denied" -> R.string.connection_ended
                    else -> R.string.offline
                }, true)
            }
        }
    }

    private fun updateAddWords() {
        addWords.isEnabled = addWords.visibility == View.VISIBLE && query.text.any {
            it != ',' && !it.isWhitespace() && it.code != 0xfeff
        }
        addWords.alpha = if (addWords.isEnabled) 1f else 0.5f
    }

    private fun state(message: Int, retry: Boolean = false) {
        if (message != 0) notice.setText(message)
        val emptyWords = message == R.string.first_word || message == R.string.no_words
        val firstRun = message == R.string.first_dictation || emptyWords
        notice.show(message != 0 && !firstRun)
        root.findViewById<View>(R.id.first_run).show(firstRun)
        if (firstRun) {
            root.findViewById<View>(R.id.ledger).show(!emptyWords)
            root.findViewById<View>(R.id.spellings).show(emptyWords)
            root.findViewById<TextView>(R.id.first_title).setText(message)
        }
        list.show(!firstRun)
        reconnect.show(retry)
        val removed = message == R.string.pair_again
        reconnect.setText(if (removed) R.string.pair_action else R.string.try_again)
        reconnect.setOnClickListener {
            if (removed) pairAgain()
            else chosen?.let { target ->
                val receipt = pending
                leave()
                open(target, receipt = receipt)
            }
        }
        val hello = link?.hello
        val canRead = hello?.allowed(if (words) "words" else "home") == true
        record.setText(if (PhoneSpeech.phoneOnly) R.string.local_record else R.string.record)
        record.show(!words && (PhoneSpeech.phoneOnly || hello?.allowed("record") == true))
        create.show(!words && hello?.allowed("create") == true && retention == "on")
        root.findViewById<View>(R.id.more).show(canRead)
        root.findViewById<View>(R.id.word_bar).show(words && canRead)
        val canAdd = hello?.allowed("changeWords") == true
        query.setHint(if (canAdd) R.string.find_or_add else R.string.find_words)
        addWords.show(words && canRead && canAdd)
        updateAddWords()
        root.findViewById<View>(R.id.word_help).show(words && canAdd)
        day.show(!words && rows.count != 0)
        newer.show(!words && rows.pages.firstOrNull()?.stringOrNull("previous") != null)
        heading.setText(if (words) R.string.dictionary else if (canRead && rows.count == 0 && message == R.string.first_dictation)
            R.string.welcome else if (rows.count != 0) R.string.welcome_back else R.string.home)
        for (id in listOf(R.id.home, R.id.words)) {
            val button = root.findViewById<Button>(id)
            val active = (id == R.id.words) == words
            button.isSelected = active
            button.setBackgroundResource(if (active) R.drawable.selected_tab else android.R.color.transparent)
            button.setTextColor(activity.getColor(if (active) R.color.tab_ink else R.color.muted_ink))
            button.compoundDrawableTintList = button.textColors
        }
    }

    private fun tab(dictionary: Boolean) {
        val connection = link ?: return
        clearDetails()
        rows.clear()
        rows.words = dictionary
        if (!dictionary) query.text.clear()
        state(R.string.connecting)
        load()
    }

    private fun canImport() = link?.hello?.allowed("import") == true && retention == "on" &&
        link?.hello?.optBoolean("canKeepSound") == true

    private fun more(view: View) {
        PopupMenu(activity, view).run {
            if (!words && link?.hello?.allowed("import") == true) {
                menu.add(R.string.import_media).apply {
                    isEnabled = canImport()
                    setOnMenuItemClickListener {
                        link?.hello?.stringOrNull("binding")?.let(pickFile)
                        true
                    }
                }
            }
            if (!words && link?.hello?.allowed("discarded") == true) {
                menu.add(if (expanded) R.string.hide_discarded else R.string.show_discarded).setOnMenuItemClickListener {
                    expanded = !expanded
                    reads.leave()
                    rows.clear()
                    load()
                    true
                }
            }
            menu.add(R.string.refresh).setOnMenuItemClickListener { load(keep = true); true }
            show()
        }
    }

    private fun load(direction: Int = 0, keep: Boolean = false) {
        val connection = link ?: return
        if (!connection.hello.allowed(if (words) "words" else "home")) {
            state(if (words) R.string.unavailable_words else R.string.unavailable_home, true)
            return
        }
        val cursor = when {
            direction > 0 -> rows.pages.lastOrNull()?.stringOrNull("next")
            direction < 0 -> rows.pages.firstOrNull()?.stringOrNull("previous")
            else -> null
        }
        if (direction != 0 && cursor == null) return
        val firstVisible = list.firstVisiblePosition
        val anchor = if (keep && firstVisible in 0 until rows.count &&
            (firstVisible > 0 || rows.pages.first().stringOrNull("previous") != null)) rows.getItem(firstVisible).handle() else null
        val request = JSONObject().put("cursor", cursor).put("anchor", anchor)
        val sequence = reads.load()
        val term = query.text.toString().let { if (',' in it || '\n' in it) "" else it.trim() }
        paging = true
        work {
            try {
                var page = try {
                    if (!words) connection.call("history.list", request.view(expanded))
                    else if (cursor != null) connection.call("words.list", request)
                    else connection.text("words.list", request, "query", term)
                } catch (error: LaptopException) {
                    if (generation != sequence && error.code != "denied") return@work
                    if (cursor != null && error.code == "stale") {
                        load(keep = true)
                        return@work
                    }
                    throw error
                }
                if (generation != sequence) return@work
                // A timed slice of a sparse search can have no matches and still have a next page.
                val edge = if (direction < 0) "previous" else "next"
                while (words && page.getJSONArray("items").length() == 0 && page.stringOrNull(edge) != null) {
                    page = connection.call("words.list", JSONObject().put("cursor", page.getString(edge)))
                    if (generation != sequence) return@work
                }
                val revision = page.getString(if (words) "d" else "h")
                if (direction != 0 && revision != (if (words) d else h)) {
                    load(keep = true)
                    return@work
                }
                if (words) d = revision else h = revision
                val first = list.firstVisiblePosition
                val offset = list.getChildAt(0)?.top ?: 0
                val visible = if (first in 0 until rows.count && direction != 0) rows.getItem(first).handle() else anchor
                if (direction != 0 && page.getJSONArray("items").length() == 0) {
                    (if (direction < 0) rows.pages.first() else rows.pages.last()).remove(edge)
                    return@work
                }
                val index = rows.display(page, direction, visible)
                list.setSelectionFromTop(index, if (visible == null) 0 else offset)
                if (rows.count != 0 && !words) day.text = rows.day(index)
                state(when {
                    !words && retention == "off" -> R.string.history_off
                    !words && retention == "starting" -> R.string.not_ready_history
                    rows.count > 0 -> 0
                    !words -> R.string.first_dictation
                    term.isNotEmpty() -> R.string.empty_search
                    connection.hello.allowed("changeWords") -> R.string.first_word
                    else -> R.string.no_words
                })
                if (words && direction >= 0 && page.stringOrNull("next") != null) list.post {
                    if (sequence == generation && !list.canScrollVertically(1)) load(1)
                }
            } finally {
                if (sequence == generation) paging = false
            }
        }
    }

    private suspend fun changes(connection: LibraryControl) {
        val active = current
        val fields = JSONObject().put("h", h).put("d", d).view(expanded)
        if (active?.has("row") == true) fields.target(active)
        if (active?.has("wordHandle") == true) fields.put("wordHandle", active.handle())
        val result = connection.call("changes", fields)
        if (link !== connection || active !== current || writing || recording != null) return
        val changed = if (words) d != result.stringOrNull("d") else h != result.stringOrNull("h")
        val past = retention
        retention = result.optString("retention")
        if (result.has("canKeepSound")) connection.hello.put("canKeepSound", result.getBoolean("canKeepSound"))
        if (result.optString("state") == "gone") {
            rows.clear()
            clearDetails()
            message(R.string.gone)
        } else if (result.optString("state") == "changed" || words && changed && active != null) {
            playing?.cancel()
            if (editor != null) conflict() else {
                rows.clear()
                clearDetails()
                message(R.string.conflict)
            }
        }
        if (editor == null && detail == null && !paging && (changed || past != retention) &&
            connection.hello.allowed(if (words) "words" else "home")) load(keep = true)
    }

    private fun clearDetails() {
        reads.leave()
        paging = false
        dialog?.dismiss()
        dialog = null
        search?.cancel()
        playing?.cancel()
        playing = null
        current = null
        detail = null
        editor = null
        if (body.childCount > 1) body.removeViews(1, body.childCount - 1)
        browse.show(true)
        root.findViewById<View>(R.id.tabs).show(true)
        computer.isEnabled = true
    }

    private fun overlay(layout: Int): View {
        reads.leave()
        paging = false
        search?.cancel()
        browse.show(false)
        root.findViewById<View>(R.id.tabs).show(false)
        if (body.childCount > 1) body.removeViews(1, body.childCount - 1)
        return activity.layoutInflater.inflate(layout, body, false).also { body.addView(it) }
    }

    fun back(): Boolean {
        recording?.let { take ->
            discardRecording(take)
            return true
        }
        if (writing) {
            stopTask?.performClick()
            return true
        }
        if (editor != null || detail != null) {
            discardThen {
                clearDetails()
                if (link == null) state(R.string.offline, true) else load(keep = true)
            }
            return true
        }
        if (words && link != null) {
            tab(false)
            return true
        }
        return false
    }

    private fun message(id: Int) = Toast.makeText(activity, id, Toast.LENGTH_LONG).show()

    private fun confirm(text: String, yes: Int, run: () -> Unit) {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(activity).setMessage(text)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(yes) { clicked, _ -> if (clicked === dialog) run() }.create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                show()
            }
    }

    fun discardThen(run: () -> Unit) {
        if (writing || recording != null) return
        if (editor == null) run() else confirm(activity.getString(R.string.discard_changes), R.string.discard, run)
    }

    private fun itemAction(item: JSONObject, button: View) {
        if (words) wordMenu(item, button) else read(item, copy = true)
    }

    private suspend fun LibraryControl.spelling(item: JSONObject, revision: String): String {
        var part = item.stringOrNull("part") ?: return item.getString("spelling")
        val sequence = generation
        val base = JSONObject().put("wordHandle", item.handle()).put("d", revision)
        val text = StringBuilder()
        while (generation == sequence) {
            val reply = call("words.get", base.put("part", part))
            text.append(reply.getString("value"))
            part = reply.stringOrNull("nextPart") ?: return text.toString()
        }
        throw CancellationException()
    }

    private fun editWord(item: JSONObject, word: String, revision: String) {
        current = item
        edit(R.string.edit_word, word) { text ->
            if (!validSpelling(text, batch = false)) message(R.string.single_word)
            else write("words.rename", JSONObject().put("wordHandle", item.handle()).put("d", revision), "word", text)
        }
    }

    private fun wordMenu(item: JSONObject, button: View) {
        val connection = link ?: return
        val revision = d ?: return
        val sequence = generation
        work {
            val word = connection.spelling(item, revision)
            if (sequence != generation || revision != d) return@work
            if (!connection.hello.allowed("changeWords")) {
                current = item
                showPassage(word, R.string.dictionary)
                return@work
            }
            PopupMenu(activity, button).run {
                menu.add(R.string.edit_word).setOnMenuItemClickListener {
                    if (generation == sequence && revision == d) editWord(item, word, revision)
                    true
                }
                menu.add(0, R.string.remove, 0, R.string.remove).setOnMenuItemClickListener {
                    if (generation == sequence && revision == d) {
                        confirm(activity.getString(R.string.remove_word, name, word), R.string.remove) {
                            write("words.remove", JSONObject().put("wordHandle", item.handle()).put("d", revision))
                        }
                    }
                    true
                }
                show()
            }
        }
    }

    private fun showPassage(value: String, title: Int, note: String = ""): TranscriptView {
        val view = overlay(R.layout.transcript) as TranscriptView
        view.findViewById<TranscriptText>(R.id.passage).reads = reads
        detail = view
        view.findViewById<Button>(R.id.back).run {
            setText(if (words) R.string.dictionary else R.string.home)
            setOnClickListener { back() }
        }
        view.findViewById<TextView>(R.id.detail_title).setText(title)
        view.findViewById<TextView>(R.id.detail_note).run {
            text = note
            show(note.isNotEmpty())
        }
        view.showText(value)
        view.findViewById<View>(R.id.copy_text).show(value.isNotEmpty())
        return view
    }

    private fun TranscriptView.action(title: Int, run: (Button) -> Unit) {
        findViewById<View>(R.id.action_scroll).show(true)
        val bar = findViewById<LinearLayout>(R.id.actions)
        bar.addView(Button(activity, null, 0, R.style.Tool).apply {
            setText(title)
            setOnClickListener { run(this) }
        })
    }

    private fun read(item: JSONObject, fieldName: String = "text", part: String? = null, copy: Boolean = false) {
        val connection = link ?: return
        paging = false
        playing?.cancel()
        work {
            val value = reads.read {
                if (item.optString("status") == "discarded") item else
                    connection.call("history.get", JSONObject().target(item).view(expanded).put("field", fieldName).put("part", part))
            } ?: return@work
            val text = value.stringOrNull("value").orEmpty()
            val title = when (fieldName) {
                "raw" -> R.string.raw_text
                "review" -> R.string.review
                else -> if (value.optString("status") == "discarded") R.string.discarded else R.string.transcript
            }
            val note = when {
                fieldName == "raw" -> activity.getString(R.string.before_cleanup)
                fieldName == "review" && value.isNull("value") -> activity.getString(R.string.no_review)
                fieldName == "review" && text.isEmpty() -> activity.getString(R.string.confirmed_silence)
                value.optString("status") == "failed" -> activity.getString(R.string.failed_entry)
                else -> rows.time(value)
            }
            val section = value.stringOrNull("section")
            val previous = value.stringOrNull("previousPart")
            val next = value.stringOrNull("nextPart")
            val partial = previous != null || next != null
            val copyResult = if (copy) whole(connection, value, fieldName) ?: return@work else null
            if (copyResult == CopyResult.Copied) {
                if (android.os.Build.VERSION.SDK_INT < 33) message(R.string.copied)
                return@work
            }
            current = value
            field = fieldName
            val view = showPassage(text, title, note)
            if (partial) view.copyWhole = {
                work copy@{
                    val result = whole(connection, value, fieldName) ?: return@copy
                    if (detail === view) view.showResult(result)
                }
            }
            if (copyResult != null) view.showResult(copyResult)
            if (previous != null) view.action(R.string.previous_part) { read(value, fieldName, previous) }
            if (next != null) view.action(R.string.next_part) { read(value, fieldName, next) }
            if (fieldName != "text") view.action(R.string.transcript) { read(value) }
            if (fieldName == "text" && value.allowed("edit")) {
                view.action(if (section == null) R.string.edit_text else R.string.edit_part) {
                    edit(R.string.edit_text, text) { draft ->
                        write("history.edit", JSONObject().target(value).view(expanded).put("section", section), "text", draft)
                    }
                }
            }
            if (fieldName == "text" && value.allowed("raw")) view.action(R.string.raw_text) { read(value, "raw") }
            if (value.allowed("play")) view.action(R.string.play) { play(value, it) }
            if (fieldName == "text" && value.allowed("review")) view.action(R.string.review) { read(value, "review") }
            if (value.allowed("retry") || value.allowed("recover")) {
                val recover = value.allowed("recover")
                val label = if (recover) R.string.recover else R.string.transcribe_again
                view.action(label) {
                    confirm(activity.getString(if (recover) R.string.recover_confirm else R.string.try_speech, name), label) {
                        runTask("history.retry", JSONObject().target(value).view(expanded).put("recover", recover))
                    }
                }
            }
            if (value.allowed("delete")) view.action(R.string.more_actions) { button ->
                PopupMenu(activity, button).run {
                    menu.add(R.string.delete_one).setOnMenuItemClickListener {
                        val prompt = if (value.optString("status") == "discarded") R.string.delete_recording else R.string.delete_confirm
                        confirm(activity.getString(prompt, name), R.string.delete_one) {
                            write("history.delete", JSONObject().target(value).view(expanded))
                        }
                        true
                    }
                    show()
                }
            }
        }
    }

    private suspend fun whole(connection: LibraryControl, item: JSONObject, fieldName: String): CopyResult? {
        fun JSONObject.part() = TranscriptPart(stringOrNull("value").orEmpty(), getString("rev"),
            stringOrNull("previousPart"), stringOrNull("nextPart"))
        return reads.whole(item.part(), fieldName) { key, token ->
            connection.call("history.get", JSONObject().target(item).view(expanded)
                .put("field", key).put("part", token).put("copy", true)).part()
        }
    }

    fun stopPlaying() {
        playing?.cancel()
    }

    private fun play(item: JSONObject, button: Button) {
        if (playing?.isActive == true) {
            playing?.cancel()
            return
        }
        val target = chosen ?: return
        val session = link?.hello?.getString("session") ?: return
        button.setText(R.string.stop_playing)
        playing = scope.launch {
            try {
                val media = Library.connect(activity, pairing, listOf(target), session)
                try {
                    media.play(item, expanded) { seconds ->
                        button.text = activity.getString(R.string.play_timer, seconds / 60, seconds % 60)
                    }
                } finally {
                    media.close()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message(R.string.sound_missing)
            } finally {
                button.setText(R.string.play)
            }
        }
    }

    private fun edit(title: Int, initial: String, save: (String) -> Unit) {
        playing?.cancel()
        val form = overlay(R.layout.write)
        editor = form
        val input = form.findViewById<EditText>(R.id.draft)
        input.setText(initial)
        input.requestFocus()
        form.findViewById<TextView>(R.id.editor_title).setText(title)
        form.findViewById<View>(R.id.cancel).setOnClickListener {
            if (writing) return@setOnClickListener
            if (input.text.toString() != initial) back() else { clearDetails(); load(keep = true) }
        }
        form.findViewById<View>(R.id.save).setOnClickListener {
            val value = input.text.toString()
            if (value.isBlank() && current?.stringOrNull("section") == null) message(R.string.invalid_value)
            else if (value != initial) save(value)
        }
    }

    private fun conflict() {
        val form = editor ?: return
        form.findViewById<TextView>(R.id.conflict).run {
            setText(R.string.conflict)
            show(true)
        }
        form.findViewById<Button>(R.id.save).run {
            setText(R.string.compare)
            setOnClickListener {
                val item = current
                if (item == null) {
                    confirm(activity.getString(R.string.discard_changes), R.string.reload) {
                        clearDetails()
                        load(keep = true)
                    }
                } else if (words) work {
                    val connection = link ?: return@work
                    val page = connection.call("words.list", JSONObject().put("anchor", item.handle()))
                    if (editor !== form) return@work
                    val fresh = page.getJSONArray("items").optJSONObject(0)
                    if (fresh == null || fresh.handle() != item.handle()) throw LaptopException("gone")
                    val revision = page.getString("d")
                    val word = connection.spelling(fresh, revision)
                    if (editor !== form) return@work
                    confirm(word, R.string.keep_my_draft) {
                        val draft = form.findViewById<EditText>(R.id.draft).text.toString()
                        clearDetails()
                        d = revision
                        editWord(fresh, word, revision)
                        editor?.findViewById<EditText>(R.id.draft)?.setText(draft)
                    }
                } else work {
                    val fresh = link?.call("history.get", JSONObject().view(expanded)
                        .put("row", item.getString("row")).put("field", field)) ?: return@work
                    if (editor !== form) return@work
                    confirm(fresh.stringOrNull("value").orEmpty(), R.string.reload) {
                        clearDetails()
                        read(fresh, field)
                    }
                }
            }
        }
    }

    private fun startImport(file: PickedFile) {
        val connection = link ?: return
        val sequence = generation
        work {
            val size = try {
                activity.contentResolver.sizeOf(file.uri)
            } catch (_: SecurityException) {
                message(R.string.import_read)
                return@work
            }
            if (sequence == generation && connection === link && canImport()) {
                runTask("import.begin", JSONObject().put("formatHint", "unknown").put("byteLength", size?.toString()), file, size)
            }
        }
    }

    private fun remember(connection: LibraryControl, op: String, operation: String, discarded: Boolean) {
        pending = JSONObject().put("action", op).put("operation", operation).view(discarded)
            .put("binding", connection.hello.getString("binding"))
    }

    private fun runTask(op: String, base: JSONObject, file: PickedFile? = null, size: Long? = null) {
        val connection = link ?: return
        val target = chosen ?: return
        if (writing) return
        val operation = operationId()
        val expandedJob = base.optBoolean("discarded")
        fun status() = JSONObject().put("action", op).put("operation", operation).view(expandedJob)
        clearDetails()
        val view = overlay(R.layout.working)
        val state = view.findViewById<TextView>(R.id.task_state)
        val progress = view.findViewById<ProgressBar>(R.id.task_progress)
        val stop = view.findViewById<Button>(R.id.task_stop)
        view.findViewById<TextView>(R.id.task_title).setText(if (file == null) R.string.transcribe_again else R.string.import_media)
        state.setText(if (file == null) R.string.writing_transcript else R.string.import_wait)
        stopTask = stop
        writing = true
        computer.isEnabled = false
        remember(connection, op, operation, expandedJob)
        val cancel = CompletableDeferred<Unit>()
        stop.setOnClickListener {
            stop.isEnabled = false
            cancel.complete(Unit)
        }
        work {
            var replied = false
            try {
                var answer = connection.call(op, base.put("operation", operation))
                while (answer.getString("state") !in listOf("done", "unknown")) {
                    if (cancel.isCompleted) {
                        answer = connection.call("operation.cancel", status())
                        if (answer.optString("state") == "done") break
                    } else if (file != null && answer.getString("state") == "ready") {
                        val budget = answer.getString("budget").toLong()
                        val upload = scope.async {
                            val media = Library.connect(activity, pairing, listOf(target), connection.hello.getString("session"))
                            try {
                                media.upload(activity.contentResolver, file.uri, size, operation, budget, { cancel.isCompleted }) { sent ->
                                    if (size == null) state.text = activity.getString(R.string.import_bytes, sent)
                                    else {
                                        progress.isIndeterminate = false
                                        progress.progress = (sent.toDouble() / size * 100).toInt()
                                        state.text = activity.getString(R.string.import_percent, progress.progress)
                                    }
                                }
                            } finally {
                                media.close()
                            }
                        }
                        // A document provider can ignore interruption. Do not wait to send Cancel.
                        select<Unit> {
                            cancel.onAwait { upload.cancel() }
                            upload.onAwait {}
                        }
                        if (cancel.isCompleted) continue
                        progress.isIndeterminate = true
                        state.setText(R.string.import_convert)
                    }
                    if (answer.optBoolean("saved") || file == null) {
                        state.setText(R.string.writing_transcript)
                        stop.setText(R.string.stop_speech)
                    }
                    delay(800)
                    answer = connection.call("operation.status", status())
                }
                replied = true
                if (answer.optString("state") == "unknown") message(R.string.uncertain)
                if (answer.optBoolean("retryStopped")) message(R.string.stopped_speech)
                if (answer.optBoolean("cleanupFailed")) message(R.string.cleanup_failed)
                clearDetails()
                if (answer.has("row")) read(answer) else load(keep = true)
            } catch (error: LaptopException) {
                if (file != null && error.code != "denied") {
                    try {
                        connection.call("operation.cancel", status())
                    } catch (_: LaptopException) { /* Already stopped. */ }
                }
                replied = true
                clearDetails()
                load(keep = true)
                throw error
            } finally {
                if (link === connection) {
                    stopTask = null
                    if (replied) {
                        writing = false
                        pending = null
                    }
                    computer.isEnabled = true
                }
            }
        }
    }

    private fun write(op: String, base: JSONObject, key: String? = null, value: String = "") {
        val connection = link ?: return
        if (writing) return
        playing?.cancel()
        writing = true
        computer.isEnabled = false
        val operation = operationId()
        base.put("operation", operation)
        remember(connection, op, operation, base.optBoolean("discarded"))
        val button = editor?.findViewById<Button>(R.id.save)
        val input = editor?.findViewById<EditText>(R.id.draft)
        input?.isEnabled = false
        button?.setText(R.string.saving)
        button?.isEnabled = false
        work {
            var replied = false
            try {
                val reply = if (key == null) connection.call(op, base) else connection.text(op, base, key, value)
                replied = true
                if (op == "words.add") {
                    if (query.text.toString() == value) query.text.clear()
                    val added = reply.getInt("added")
                    val skipped = spellings(value).size - added
                    Toast.makeText(activity, activity.getString(R.string.added_words, added, skipped), Toast.LENGTH_LONG).show()
                }
                if (op == "history.delete" || op == "words.remove") rows.clear()
                clearDetails()
                if (reply.has("row") && op != "history.delete") read(reply) else load(keep = true)
            } catch (error: LaptopException) {
                replied = true
                throw error
            } finally {
                if (replied) {
                    writing = false
                    pending = null
                }
                computer.isEnabled = true
                button?.setText(R.string.save)
                input?.isEnabled = true
                button?.isEnabled = true
            }
        }
    }

    fun recordPermission(allowed: Boolean) {
        if (!asking) return
        asking = false
        if (allowed && link != null && !PhoneSpeech.phoneOnly) beginRecording() else message(R.string.refused)
    }

    private fun discardRecording(take: PhoneRecording) {
        confirm(activity.getString(R.string.discard_take, name), R.string.discard) {
            if (recording === take) take.discard()
        }
    }

    private fun beginRecording() {
        val target = chosen ?: return
        if (link == null || recording != null || writing) return
        clearDetails()
        computer.isEnabled = false
        val view = overlay(R.layout.take)
        val take = PhoneRecording(activity, pairing, target, view)
        recording = take
        view.findViewById<View>(R.id.cancel_take).setOnClickListener { discardRecording(take) }
        scope.launch {
            val result = try {
                take.run()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                message(when {
                    error is MicrophoneException -> R.string.microphone_failed
                    error is UnknownPhoneException -> R.string.pair_again
                    error is LaptopException && error.code == "busy" -> R.string.busy
                    take.stopped -> R.string.uncertain
                    else -> R.string.offline
                })
                null
            }
            if (take !== recording) return@launch
            recording = null
            afterRecording(result, take.id)
        }
    }

    internal fun afterRecording(result: JSONObject?, takeId: String) {
        clearDetails()
        val connection = link
        if (result == null) {
            if (connection == null) state(R.string.offline, true) else load(keep = true)
            return
        }
        val text = result.stringOrNull("text").orEmpty()
        val saved = result.optBoolean("stored")
        val savedNote = if (saved) activity.getString(R.string.saved_here, name) else activity.getString(
            when (result.optString("saveReason")) {
                "history_off" -> R.string.history_off
                "not_ready" -> R.string.not_ready_history
                "failed" -> R.string.save_failed
                else -> R.string.not_saved_here
            }
        )
        val reason = when (result.stringOrNull("error")) {
            null -> null
            "no_speech" -> R.string.no_speech
            "busy" -> R.string.busy
            "too_large" -> R.string.large_result
            "model_setup" -> R.string.model_setup
            else -> R.string.action_failed
        }
        val note = if (reason == null) savedNote else activity.getString(reason) + "\n" + savedNote
        val view = showPassage(text, R.string.transcript, note)
        if (saved && connection != null && connection.hello.allowed("home")) work {
            repeat(9) {
                if (detail !== view || editor != null) return@work
                val item = try {
                    connection.call("history.fromTake", JSONObject().put("id", takeId))
                } catch (error: LaptopException) {
                    if (error.code != "gone") throw error
                    delay(750)
                    return@repeat
                }
                if (detail === view) {
                    current = item
                    // Keep selection and scroll in the fresh result until the user opens the saved row.
                    view.action(R.string.open_transcript) { read(item) }
                }
                return@work
            }
        }
    }
}
