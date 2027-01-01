package com.raythurnvoid.onlywhispers

import android.app.AlertDialog
import android.content.ClipboardManager
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import kotlinx.coroutines.awaitCancellation
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class LibraryScreenTest {
    private val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
    private val activity = controller.get()
    private val clock = shadowOf(Looper.getMainLooper())
    private val target = PairedLaptop("Studio", "", selected = true)
    private val calls = mutableListOf<String>()
    private var connectionError: Exception? = null
    private var editOperation: String? = null
    private val statusRequests = mutableListOf<JSONObject>()
    private var loseStatus = false
    private var expanded = false
    private val attempts = mutableListOf<List<PairedLaptop>>()
    private val session = object : LibraryControl {
        override val hello = JSONObject("""{"actions":["home","create","words","record"],"retention":"on","h":"1","d":"1","binding":"sample"}""")
        override suspend fun watch(): Nothing = awaitCancellation()
        override suspend fun close() {}
        override suspend fun text(op: String, base: JSONObject, field: String, value: String): JSONObject {
            if (op == "history.edit") {
                calls.add(op)
                assertTrue(base.getBoolean("discarded"))
                editOperation = base.getString("operation")
                entry = JSONObject(entry).put("value", value).put("rev", "2").toString()
                throw NoAnswerException()
            }
            if (op == "words.rename") {
                assertEquals("2", base.getString("d"))
                assertEquals("Keep my draft", value)
            }
            return call(op, base)
        }
        override suspend fun call(op: String, fields: JSONObject, block: ByteArray?): JSONObject {
            calls.add(op)
            return when (op) {
                "operation.status" -> {
                    statusRequests.add(fields)
                    if (loseStatus) throw NoAnswerException()
                    JSONObject().put("state", "done")
                }
                "history.list" -> {
                    if (deleted) awaitCancellation()
                    expanded = fields.getBoolean("discarded")
                    JSONObject("""{"h":"1","items":[$entry]}""")
                }
                "history.get" -> JSONObject(entry)
                "words.list" -> if (emptyWords) JSONObject("""{"d":"1","items":[]}""") else if (fields.has("anchor")) {
                    assertEquals("flower", fields.getString("anchor"))
                    JSONObject("""{"d":"2","items":[{"wordHandle":"flower","spelling":"Short","part":"latest"}]}""")
                } else JSONObject("""{"d":"1","items":[{"wordHandle":"flower","spelling":"Poppy"}]}""")
                "words.remove", "history.delete" -> {
                    removal = fields
                    JSONObject()
                }
                "words.add" -> JSONObject().put("added", 3)
                "words.get" -> {
                    assertEquals("latest", fields.getString("part"))
                    assertEquals("2", fields.getString("d"))
                    JSONObject("""{"value":"New full spelling"}""")
                }
                "changes" -> JSONObject("""{"h":"2","d":"2","retention":"on"}""").apply {
                    if (fields.has("wordHandle")) checkedWord = fields.getString("wordHandle")
                    if (fields.has("wordHandle") || fields.has("row")) put("state", if (stillHere) "unchanged" else "gone")
                }
                else -> awaitCancellation()
            }
        }
    }
    private var removal: JSONObject? = null
    private var deleted = false
    private var emptyWords = false
    private var checkedWord = ""
    private var stillHere = false
    private var entry = """{"row":"sample","rev":"1","status":"ready","value":"Studio note","actions":["text","edit"]}"""
    private val screen = LibraryScreen(activity, Pairing(activity), {}, {}, { candidates, connected ->
        attempts += candidates
        if (connectionError !is NoAnswerException) connected(candidates.last())
        connectionError?.let { throw it }
        session
    }) {}
    private val list get() = activity.findViewById<ListView>(R.id.items)

    private fun tap(id: Int) {
        activity.findViewById<View>(id).performClick()
        clock.idle()
    }

    private fun open() {
        activity.findViewById<View>(R.id.library).visibility = View.VISIBLE
        screen.open(target)
        clock.idle()
    }

    private fun openRow() {
        list.performItemClick(list.adapter.getView(0, null, list), 0, 0)
        clock.idle()
    }

    private fun touchRow(id: Int) {
        clock.idleFor(Duration.ofMillis(100))
        val view = list.getChildAt(0).findViewById<View>(id)
        val bounds = Rect()
        view.getDrawingRect(bounds)
        list.offsetDescendantRectToMyCoords(view, bounds)
        assertEquals(0, list.pointToPosition(bounds.centerX(), bounds.centerY()))
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0)
            list.dispatchTouchEvent(event)
            event.recycle()
        }
        clock.idleFor(Duration.ofMillis(200))
    }

    @Test fun touchingThePreviewOpensTheTranscript() {
        entry = JSONObject(entry).put("preview", "Studio").toString()
        open()
        touchRow(R.id.preview)
        assertEquals("a tap opens the transcript", "Studio note",
            activity.findViewById<TextView>(R.id.passage)?.text?.toString())
    }

    @Test fun touchingCopyLeavesTheListOpen() {
        open()
        touchRow(R.id.item_action)
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        assertEquals("Studio note", clipboard.primaryClip?.getItemAt(0)?.text)
        assertNull(activity.findViewById<View>(R.id.transcript))
    }

    @Test fun rowButtonsKeepTheirAccessibilityActions() {
        session.hello.getJSONArray("actions").put("changeWords")
        open()
        for (label in listOf(R.string.copy_text, R.string.more_actions)) {
            if (label == R.string.more_actions) tap(R.id.words)
            clock.idleFor(Duration.ofMillis(100))
            val button = list.getChildAt(0).findViewById<View>(R.id.item_action)
            val node = button.createAccessibilityNodeInfo()
            assertEquals(activity.getString(label), node.contentDescription)
            assertTrue(node.isClickable)
            assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            clock.idle()
        }
        assertTrue("history.get" in calls)
        assertNotNull(org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu())
    }

    @After fun close() {
        screen.leave()
        clock.idle()
    }

    @Test fun recordOnlyCanReturnAfterAResultOrCancel() {
        session.hello.put("actions", JSONArray("""["record"]"""))
        open()
        screen.afterRecording(JSONObject().put("text", "Hello"), "one")
        assertTrue(screen.back())
        screen.afterRecording(null, "two")
        clock.idle()
        assertFalse("never ask for forbidden history", "history.list" in calls)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.record).visibility)
    }

    private fun answer(yes: Boolean) {
        val alert = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(alert.isShowing)
        alert.getButton(if (yes) AlertDialog.BUTTON_POSITIVE else AlertDialog.BUTTON_NEGATIVE).performClick()
        clock.idle()
        if (!yes) assertNull("Cancel must leave the item alone", removal)
    }

    private fun action(label: Int) {
        val bar = activity.findViewById<LinearLayout>(R.id.actions)
        (0 until bar.childCount).map { bar.getChildAt(it) as Button }
            .single { it.text == activity.getString(label) }.performClick()
        clock.idle()
    }

    @Test fun removeOnlyTheConfirmedWord() {
        session.hello.getJSONArray("actions").put("changeWords")
        open()
        tap(R.id.words)
        for (yes in listOf(false, true)) {
            touchRow(if (yes) R.id.item_action else R.id.preview)
            val popup = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu()
            popup.menu.performIdentifierAction(R.string.remove, 0)
            clock.idle()
            answer(yes)
        }
        assertEquals(1, calls.count { it == "words.remove" })
        assertEquals("flower", removal!!.getString("wordHandle"))
        assertEquals("1", removal!!.getString("d"))
    }

    @Test fun deleteOnlyTheConfirmedRevision() {
        entry = JSONObject(entry).put("actions", JSONArray("""["text","delete"]""")).toString()
        open()
        openRow()
        for (yes in listOf(false, true)) {
            action(R.string.more_actions)
            val popup = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu()
            popup.menu.performIdentifierAction(popup.menu.getItem(0).itemId, 0)
            clock.idle()
            answer(yes)
        }
        assertEquals(1, calls.count { it == "history.delete" })
        assertEquals("sample", removal!!.getString("row"))
        assertEquals("1", removal!!.getString("rev"))
    }

    @Test fun oldComputerCannotOfferReviewEdits() {
        entry = JSONObject(entry).put("actions", JSONArray("""["text","review","reviewSeed","edit"]""")).toString()
        open()
        openRow()
        action(R.string.review)
        val bar = activity.findViewById<LinearLayout>(R.id.actions)
        assertEquals(1, bar.childCount)
        action(R.string.transcript)
        action(R.string.edit_text)
        assertNotNull(activity.findViewById<View>(R.id.draft))
    }

    @Test fun cancelKeepsAnEditedDraftUntilDiscardIsConfirmed() {
        open()
        tap(R.id.new_text)
        activity.findViewById<EditText>(R.id.draft).setText("A draft")
        tap(R.id.cancel)
        answer(false)
        assertEquals("A draft", activity.findViewById<EditText>(R.id.draft).text.toString())
        tap(R.id.cancel)
        answer(true)
        assertNull(activity.findViewById<View>(R.id.draft))
        assertFalse("history.create" in calls)
    }

    @Test fun editorCopyAndCutUseThePrivateClipboardPath() {
        open()
        tap(R.id.new_text)
        val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
        for (id in listOf(R.id.query, R.id.draft)) {
            val input = activity.findViewById<EditText>(id)
            input.setText("A quiet day")
            input.setSelection(2, 7)
            input.onTextContextMenuItem(android.R.id.copy)
            if (activity.packageName.endsWith(".isolated")) assertFalse("must stay in memory", clipboard.hasPrimaryClip())
            else assertTrue(clipboard.primaryClipDescription!!.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
            input.setSelection(2, 7)
            input.onTextContextMenuItem(android.R.id.cut)
            assertEquals("A  day", input.text.toString())
        }
    }

    @Test fun freshHomeUsesTheActualComputerForRecordAndRetry() {
        val other = PairedLaptop("Office", "")
        session.hello.put("actions", JSONArray().put("record"))
        screen.open(target, others = listOf(other))
        clock.idle()
        assertEquals(listOf(target, other), attempts.single())
        assertEquals("Office is the active library", other, screen.chosen)
        assertEquals("Office", activity.findViewById<Button>(R.id.computer).text)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.record).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.reconnect).visibility)
        session.hello.put("actions", JSONArray().put("home"))
        tap(R.id.reconnect)
        assertEquals(listOf(other), attempts.last())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.record).visibility)
        assertTrue(target.selected)
        assertFalse(other.selected)
    }

    @Test fun aLostDictionaryConnectionLeavesLocalRecordingAvailable() {
        PhoneSpeech.phoneOnly = true
        try {
            open()
            tap(R.id.words)
            connectionError = NoAnswerException()
            screen.open(PairedLaptop("Office", ""))
            clock.idle()
            assertEquals(activity.getString(R.string.offline), activity.findViewById<TextView>(R.id.notice).text)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.record).visibility)
        } finally {
            PhoneSpeech.phoneOnly = false
        }
    }

    @Test fun fileAndManualOpenStayOnOneComputer() {
        val other = PairedLaptop("Office", "")
        val file = PickedFile("sample", android.net.Uri.EMPTY)
        screen.open(other, file, others = listOf(target))
        clock.idle()
        assertEquals(listOf(other), attempts.single())
        connectionError = NoAnswerException()
        screen.open(target)
        clock.idle()
        assertEquals(listOf(target), attempts.last())
        assertEquals(activity.getString(R.string.offline), activity.findViewById<TextView>(R.id.notice).text)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.reconnect).visibility)
        assertEquals(0, list.adapter.count)
    }

    @Test
    @Config(instrumentedPackages = ["com.raythurnvoid.onlywhispers"], shadows = [TestKey::class])
    fun resumeAndFileReturnStayOnTheFallbackUntilAFreshOpen() {
        val pairing = Pairing(activity)
        for (name in listOf("Studio", "Office")) {
            val address = computer.iroh.EndpointAddr(computer.iroh.SecretKey.generate().public(), null, listOf("192.0.2.5:42158"))
            pairing.add(PairedLaptop(name, computer.iroh.EndpointTicket.fromAddr(address).toString()))
        }
        val home = ReflectionHelpers.getField<LibraryScreen>(activity, "home")
        val connect: suspend (List<PairedLaptop>, (PairedLaptop) -> Unit) -> LibraryControl = { candidates, connected ->
            attempts += candidates
            connected(candidates.last())
            session
        }
        ReflectionHelpers.setField(home, "connect", connect)
        tap(R.id.return_home)
        assertEquals("Office", home.chosen?.label)
        controller.pause().resume()
        clock.idle()
        assertEquals(1, attempts.size)
        ReflectionHelpers.getField<(String) -> Unit>(home, "pickFile")("sample")
        val picker = shadowOf(activity).nextStartedActivityForResult
        controller.pause().stop()
        assertNull(home.chosen)
        controller.restart().start()
        val file = android.content.Intent().setData(android.net.Uri.parse("content://example/file"))
        shadowOf(activity).receiveResult(picker.intent, android.app.Activity.RESULT_OK, file)
        controller.resume()
        clock.idle()
        assertEquals("file returns to Office only", listOf("Office"), attempts.last().map { it.label })
        assertFalse("import.start" in calls)
        controller.pause().stop().restart().start().resume()
        clock.idle()
        assertEquals(listOf("Studio", "Office"), attempts.last().map { it.label })
        home.leave()
    }

    @Test fun fallbackRefusalAndRetryNameTheComputerThatAnswered() {
        val other = PairedLaptop("Office", "")
        connectionError = LaptopException("denied")
        screen.open(target, others = listOf(other))
        clock.idle()
        assertEquals(other, screen.chosen)
        assertEquals(activity.getString(R.string.connection_ended), activity.findViewById<TextView>(R.id.notice).text)
        assertTrue(calls.isEmpty())
        tap(R.id.reconnect)
        assertEquals(listOf(other), attempts.last())
    }

    @Test fun manualOpenOfAnOldComputerStillOffersAnUpdate() {
        connectionError = LaptopException("update")
        open()
        assertEquals(listOf(target), attempts.single())
        assertEquals(activity.getString(R.string.update_computer), activity.findViewById<TextView>(R.id.notice).text)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.record).visibility)
        assertTrue(calls.isEmpty())
    }

    @Test fun statusUsesTheOriginalViewAndNeverRepeatsTheWrite() {
        session.hello.getJSONArray("actions").put("discarded")
        val receipt = JSONObject("""{"action":"history.delete","operation":"test","binding":"sample","discarded":true}""")
        screen.open(target, receipt = receipt, others = listOf(PairedLaptop("Office", "")))
        clock.idle()
        assertEquals(listOf(target), attempts.single())
        assertTrue("switch views before asking for a receipt", "changes" in calls && calls.indexOf("changes") < calls.indexOf("operation.status"))
        assertFalse("never repeat the delete", "history.delete" in calls)
    }

    private fun loseEditReply() {
        session.hello.getJSONArray("actions").put("discarded")
        open()
        tap(R.id.more)
        val popup = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu()
        popup.menu.performIdentifierAction(popup.menu.getItem(0).itemId, 0)
        clock.idle()
        openRow()
        action(R.string.edit_text)
        activity.findViewById<EditText>(R.id.draft).setText("Updated note")
        tap(R.id.save)
        assertNotNull(editOperation)
        assertEquals(0, list.adapter.count)
        assertEquals(activity.getString(R.string.uncertain), activity.findViewById<TextView>(R.id.notice).text)
    }

    @Test fun offlineRetryKeepsTheOriginalEditReceipt() {
        loseEditReply()
        connectionError = NoAnswerException()
        tap(R.id.reconnect)
        assertEquals(activity.getString(R.string.offline), activity.findViewById<TextView>(R.id.notice).text)
        assertTrue(statusRequests.isEmpty())
        connectionError = null
        tap(R.id.reconnect)
        assertEquals("check the original edit after the offline retry", 1, statusRequests.size)
        val status = statusRequests.single()
        assertEquals(editOperation, status.getString("operation"))
        assertEquals("history.edit", status.getString("action"))
        assertTrue(status.getBoolean("discarded"))
        assertFalse(status.has("binding"))
        assertEquals(listOf("changes", "operation.status", "history.list"), calls.takeLast(3))
        assertTrue("reload the same view", expanded)
        assertEquals("Updated note", (list.adapter.getItem(0) as JSONObject).getString("value"))
        assertEquals(1, calls.count { it == "history.edit" })
    }

    @Test fun anEditReceiptCannotFollowAnotherPairing() {
        loseEditReply()
        session.hello.put("binding", "replacement")
        tap(R.id.reconnect)
        assertTrue(statusRequests.isEmpty())
        assertEquals(1, list.adapter.count)
    }

    @Test fun lostStatusReplyKeepsTheEditReceiptBound() {
        loseEditReply()
        loseStatus = true
        tap(R.id.reconnect)
        loseStatus = false
        tap(R.id.reconnect)
        assertEquals(listOf(editOperation, editOperation), statusRequests.map { it.getString("operation") })
        assertEquals(1, calls.count { it == "history.edit" })
    }

    @Test fun switchingComputersDropsTheEditReceipt() {
        loseEditReply()
        screen.open(PairedLaptop("Library", "", selected = true))
        clock.idle()
        assertTrue(statusRequests.isEmpty())
        assertFalse(expanded)
        assertEquals(1, list.adapter.count)
    }

    @Test fun leavingHomeDropsTheEditReceipt() {
        loseEditReply()
        screen.leave()
        open()
        assertTrue(statusRequests.isEmpty())
        assertFalse(expanded)
        assertEquals(1, list.adapter.count)
    }

    @Test fun denialDropsTheEditReceipt() {
        loseEditReply()
        connectionError = LaptopException("denied")
        tap(R.id.reconnect)
        connectionError = null
        tap(R.id.reconnect)
        assertTrue(statusRequests.isEmpty())
        assertEquals(1, list.adapter.count)
    }

    @Test fun saveReasonAndLargeResultStayVisible() {
        open()
        val reply = JSONObject().put("stored", false).put("saveReason", "history_off").put("error", "too_large")
        screen.afterRecording(reply, "one")
        val note = activity.findViewById<TextView>(R.id.detail_note).text.toString()
        assertTrue("show why saving is off", activity.getString(R.string.history_off) in note)
        assertTrue("explain the missing large result", activity.getString(R.string.large_result) in note)
    }

    @Test fun shortScreenCanSelectAndCopyAfterRefusal() {
        open()
        screen.afterRecording(JSONObject().put("text", "Sample line\n".repeat(100))
            .put("stored", false).put("saveReason", "history_off"), "one")
        val view = activity.findViewById<TranscriptView>(R.id.transcript)
        val text = view.findViewById<TranscriptText>(R.id.passage)
        val copy = view.findViewById<View>(R.id.copy_text)
        text.reads = TranscriptReads { CopyResult.TooLong }
        copy.performClick()
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.copy_result).visibility)
        val density = activity.resources.displayMetrics.density
        val width = (640 * density).toInt()
        val height = (150 * density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
        val reading = view.findViewById<View>(R.id.reading)
        assertTrue("a full line must fit after Copy fails", reading.height >= text.paddingTop + text.lineHeight)
        assertTrue("long text must scroll", reading.canScrollVertically(1))
        view.scrollTo(0, reading.top)
        assertTrue("the first line must be reachable", reading.top - view.scrollY in 0..height - text.paddingTop - text.lineHeight)
        view.scrollTo(0, copy.top)
        assertTrue("Copy must be reachable", copy.top >= view.scrollY && copy.bottom <= view.scrollY + height)

        val tall = (840 * density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(tall, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, tall)
        assertTrue("on a tall screen only the text needs to scroll",
            reading.canScrollVertically(1) && !view.canScrollVertically(1) && !view.canScrollVertically(-1))
    }

    @Test fun shortScreenCanReachStopAndDiscard() {
        val view = activity.layoutInflater.inflate(R.layout.take, null)
        view.measure(View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(225, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 640, 225)
        val stop = view.findViewById<View>(R.id.finish_take)
        val cancel = view.findViewById<View>(R.id.cancel_take)
        assertTrue("Stop and Discard must fit or scroll",
            view.canScrollVertically(1) || stop.top >= 0 && cancel.bottom <= view.height)
    }

    @Test fun reconnectShowsRemovedPairInsteadOfWifi() {
        assertTrue(libraryFailure("closed by peer: unknown device (code 1)", "Studio", NoAnswerException()) is UnknownPhoneException)
    }

    @Test fun reconnectShowsBusyInsteadOfWifi() {
        assertEquals("busy", (libraryFailure("too many", "Studio", NoAnswerException()) as? LaptopException)?.code)
    }

    @Test fun shortScreenCanEditAndReachSave() {
        val view = activity.layoutInflater.inflate(R.layout.write, null)
        view.measure(View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 640, 150)
        val input = view.findViewById<EditText>(R.id.draft)
        assertTrue("draft must have space for a line", input.height >= input.lineHeight)
        assertTrue("Save must fit or scroll", view.canScrollVertically(1) ||
            view.findViewById<View>(R.id.save).bottom <= view.height)
    }

    @Test fun leavingSetupErasesTheStatus() {
        val result = activity.findViewById<TextView>(R.id.result)
        result.text = "Old result"
        tap(R.id.return_home)
        assertEquals("", result.text.toString())
    }

    @Test fun losingWindowFocusCancelsPlay() {
        val home = MainActivity::class.java.getDeclaredField("home").apply { isAccessible = true }.get(activity)
        val playback = kotlinx.coroutines.Job()
        LibraryScreen::class.java.getDeclaredField("playing").apply { isAccessible = true }.set(home, playback)
        activity.onWindowFocusChanged(false)
        assertTrue("leaving the window stops playback", playback.isCancelled)
    }

    @Test fun emptyOrInvalidSpellingNeverClosesTheStream() {
        for (word in listOf(",,", "Tea,Tea", "A\nB", "A\tB", "A" + 0x2066.toChar(), 0xfeff.toChar().toString()))
            assertFalse(validSpelling(word, batch = false))
        assertTrue(validSpelling("Tea, tea\nČaj", batch = true))
    }

    @Test fun savingLocksTheDraft() {
        open()
        tap(R.id.new_text)
        val draft = activity.findViewById<EditText>(R.id.draft)
        draft.setText("A new entry")
        tap(R.id.save)
        assertTrue("the save is in flight", "history.create" in calls)
        assertFalse("typing during Save must be blocked", draft.isEnabled)
    }

    @Test fun deletedPreviewDisappearsBeforeTheNextPageArrives() {
        open()
        openRow()
        assertNotNull(activity.findViewById<View>(R.id.passage))
        deleted = true
        clock.idleFor(Duration.ofSeconds(6))
        assertEquals("a deleted preview cannot reappear", 0, list.adapter.count)
    }

    @Test @Config(qualifiers = "notnight")
    fun lightMarbleUsesTheDesktopShellColor() {
        val window = activity.obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground))
        assertEquals("light marble base", 0xfff6efe3.toInt(), window.getColor(0, 0))
        window.recycle()
    }

    @Test @Config(qualifiers = "notnight")
    fun emptyDictionaryInDaylight() = checkEmptyDictionary(true)

    @Test @Config(qualifiers = "night")
    fun emptyDictionaryAtNight() = checkEmptyDictionary(false)

    private fun checkEmptyDictionary(editable: Boolean) {
        emptyWords = true
        if (editable) session.hello.getJSONArray("actions").put("changeWords")
        open()
        tap(R.id.words)
        val empty = activity.findViewById<View>(R.id.first_run)
        assertEquals("show the empty Dictionary", View.VISIBLE, empty.visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.spellings).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.ledger).visibility)
        val title = activity.findViewById<TextView>(R.id.first_title)
        assertEquals(activity.getString(if (editable) R.string.first_word else R.string.no_words), title.text)
        assertEquals(if (editable) 0xff934306.toInt() else 0xffffb16e.toInt(), activity.getColor(R.color.tab_ink))
        val add = activity.findViewById<Button>(R.id.add_words)
        val query = activity.findViewById<EditText>(R.id.query)
        assertEquals(if (editable) View.VISIBLE else View.GONE, add.visibility)
        assertFalse("empty Add is disabled", add.isEnabled)
        assertEquals("empty Add is dim", 0.5f, add.alpha, 0f)
        query.setText("Poppy")
        clock.idleFor(Duration.ofMillis(350))
        assertEquals(View.GONE, empty.visibility)
        assertEquals(activity.getString(R.string.empty_search), activity.findViewById<TextView>(R.id.notice).text)
        assertEquals("search respects write access", editable, add.isEnabled)
        query.text.clear()
        assertFalse("clearing disables Add", add.isEnabled)
    }

    @Test fun addFollowsPastedWords() {
        session.hello.getJSONArray("actions").put("changeWords")
        open()
        tap(R.id.words)
        val query = activity.findViewById<EditText>(R.id.query)
        val add = activity.findViewById<Button>(R.id.add_words)
        query.text.replace(0, 0, " , \n, ")
        assertFalse("separators are not words", add.isEnabled)
        query.text.append("Poppy, Aster\nRose")
        assertTrue(add.isEnabled)
        assertEquals(1f, add.alpha, 0f)
        tap(R.id.add_words)
        assertEquals(1, calls.count { it == "words.add" })
        assertTrue(query.text.isEmpty())
        assertFalse("Add resets after saving", add.isEnabled)
    }

    @Test fun invalidAddStaysOnThePhone() {
        session.hello.getJSONArray("actions").put("changeWords")
        open()
        tap(R.id.words)
        activity.findViewById<EditText>(R.id.query).setText(", ,")
        tap(R.id.add_words)
        assertFalse("never send an empty batch", "words.add" in calls)
    }

    @Test fun openWordIsCheckedWhenTheDictionaryChanges() {
        open()
        tap(R.id.words)
        openRow()
        assertEquals("Poppy", activity.findViewById<TextView>(R.id.passage).text.toString())
        clock.idleFor(Duration.ofSeconds(6))
        assertNull("deleted spelling must close", activity.findViewById<View>(R.id.passage))
        assertEquals("flower", checkedWord)
    }

    @Test fun compareWordShowsTheWholeNewSpellingAndKeepsTheDraft() {
        stillHere = true
        session.hello.getJSONArray("actions").put("changeWords")
        open()
        tap(R.id.words)
        list.performItemClick(list, 0, 0)
        clock.idle()
        val popup = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu()
        popup.menu.performIdentifierAction(popup.menu.getItem(0).itemId, 0)
        clock.idle()
        val draft = activity.findViewById<EditText>(R.id.draft)
        draft.setText("Keep my draft")
        clock.idleFor(Duration.ofSeconds(6))
        tap(R.id.save)
        val alert = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        assertEquals("show full current spelling", "New full spelling", alert.findViewById<TextView>(android.R.id.message).text.toString())
        assertEquals("Keep my draft", draft.text.toString())
        assertFalse("words.rename" in calls)
        alert.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        clock.idle()
        assertEquals("Keep my draft", activity.findViewById<EditText>(R.id.draft).text.toString())
        assertFalse("wait for a fresh Save", "words.rename" in calls)
        tap(R.id.save)
        assertEquals(1, calls.count { it == "words.rename" })
    }
}
