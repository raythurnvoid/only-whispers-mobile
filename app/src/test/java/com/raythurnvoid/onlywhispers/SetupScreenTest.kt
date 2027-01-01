package com.raythurnvoid.onlywhispers

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.TextView
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.NoHandle
import computer.iroh.SecretKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowPopupMenu
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.time.Duration

/** Counts connections that could send sound. */
@Implements(Laptop.Companion::class, isInAndroidSdk = false)
class NoConnection {
    @Implementation suspend fun connect(context: Context, phoneKey: SecretKey, laptops: List<PairedLaptop>): Laptop {
        count++
        val laptop = laptops.single()
        val connection = object : Connection(NoHandle) {
            override suspend fun openBi(): Nothing = throw NoAnswerException()
            override fun closeReason() = if (laptop.name == "Busy") "too many" else "unknown device"
            override fun close(errorCode: Long, reason: ByteArray) {}
        }
        return Laptop::class.java.getDeclaredConstructor(PairedLaptop::class.java, Endpoint::class.java, Connection::class.java)
            .apply { isAccessible = true }.newInstance(laptop, null, connection)
    }

    companion object {
        var count = 0
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], instrumentedPackages = ["com.raythurnvoid.onlywhispers"], shadows = [TestKey::class, NoConnection::class])
class SetupScreenTest {
    private val app = RuntimeEnvironment.getApplication()
    private val clock = shadowOf(Looper.getMainLooper())
    private val pairing = Pairing(app)
    private lateinit var controller: ActivityController<MainActivity>
    private val activity get() = controller.get()
    /** The computers in the order of their tests. */
    private val tested = mutableListOf<String>()
    private var answer: suspend (String) -> Boolean = { awaitCancellation() }

    private fun pair(name: String) = pairing.add(PairedLaptop(name, EndpointTicket.fromAddr(
        EndpointAddr(SecretKey.generate().public(), null, listOf("192.0.2.5:42158"))).toString()))

    private fun open(action: String? = null, saved: Bundle? = null) {
        val intent = if (action == null) Intent(Intent.ACTION_MAIN) else Intent("com.raythurnvoid.onlywhispers.$action")
        controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        val check: suspend (Context, Pairing, PairedLaptop) -> Boolean = { _, _, laptop ->
            tested += laptop.label
            answer(laptop.label)
        }
        ReflectionHelpers.setField(activity, "checkRoute", check)
        if (saved == null) controller.setup() else controller.setup(saved)
        clock.idle()
    }

    private fun text(id: Int) = activity.findViewById<TextView>(id).text.toString()
    private fun isShown(id: Int) = activity.findViewById<View>(id).isShown
    private val rows get() = activity.findViewById<LinearLayout>(R.id.list)
    private fun row(index: Int) = rows.getChildAt(index).findViewById<TextView>(R.id.name).text.toString()
    private val model get() = activity.findViewById<View>(R.id.phone_model)
    private fun tap(view: View) {
        view.performClick()
        clock.idle()
    }
    private fun names() = List(rows.childCount) {
        rows.getChildAt(it).findViewById<RadioButton>(R.id.name).text.toString().substringBefore("\n")
    }

    @Suppress("DEPRECATION")
    private fun back() {
        activity.onBackPressed()
        clock.idle()
    }

    private fun menu(index: Int, item: String?): List<String> {
        tap(rows.getChildAt(index).findViewById(R.id.menu))
        val menu = ShadowPopupMenu.getLatestPopupMenu()
        val items = List(menu.menu.size()) { menu.menu.getItem(it) }
        // The items have no ID.
        if (item != null) ReflectionHelpers.callInstanceMethod<Boolean>(items.single { it.title == item }, "invoke")
        clock.idle()
        return items.map { it.title.toString() }
    }

    @Before fun reset() {
        ReflectionHelpers.setField(PhoneSpeech, "folder", null)
        PhoneSpeech.open(app)
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.NONE)
        NoConnection.count = 0
    }

    @After fun close() {
        PhoneSpeech.phoneOnly = false
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.NONE)
    }

    @Test
    @Config(shadows = [TestRecorder::class])
    fun unpairedHomeRecordsAndCopiesWithoutAComputer() {
        shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        PhoneSpeech.phoneOnly = true
        PhoneSpeech.engine = TestEngine()
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.READY)
        open()
        assertTrue(isShown(R.id.record))
        tap(activity.findViewById(R.id.record))
        val dialog = ReflectionHelpers.getField<android.app.Dialog>(activity, "local")
        TestRecorder.last.hear(ByteArray(3200) { 24 })
        dialog.cancel()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        assertTrue("Cancel keeps the recording", dialog.isShowing)
        tap(dialog.findViewById(R.id.finish_take)!!)
        val until = System.nanoTime() + 5_000_000_000
        while (dialog.findViewById<View>(R.id.passage) == null && System.nanoTime() < until) {
            clock.idle()
            Thread.sleep(5)
        }
        assertEquals("From the phone", dialog.findViewById<TextView>(R.id.passage)!!.text.toString())
        assertEquals("This phone · Not saved", dialog.findViewById<TextView>(R.id.detail_note)!!.text)
        controller.pause().stop().restart().start().resume()
        assertTrue(dialog.isShowing)
        tap(dialog.findViewById(R.id.copy_text)!!)
        assertEquals("From the phone", app.getSystemService(android.content.ClipboardManager::class.java)
            .primaryClip!!.getItemAt(0).text)
        assertEquals(0, NoConnection.count)
        tap(dialog.findViewById(R.id.back)!!)
        assertFalse(dialog.isShowing)
    }

    @Test fun unavailablePhoneInHomeOpensInferenceWithoutRecording() {
        PhoneSpeech.phoneOnly = true
        open()
        tap(activity.findViewById(R.id.record))
        assertTrue(isShown(R.id.setup))
        assertTrue(isShown(R.id.action))
        assertTrue(PhoneSpeech.phoneOnly)
        assertNull(ReflectionHelpers.getField<android.app.Dialog?>(activity, "local"))
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.READY)
        clock.idle()
        assertTrue(model.findViewById<TextView>(R.id.name).text.contains("Ready"))
        assertFalse("no old error above Ready", isShown(R.id.result))
    }

    @Test fun firstUseOffersBothMethodsAndPairingOnOnePage() {
        open()
        assertEquals("Inference", text(R.id.title))
        assertTrue(activity.findViewById<RadioButton>(R.id.automatic).isChecked)
        assertEquals("Search", text(R.id.add))
        assertEquals("Download (38 MB)", text(R.id.action))
        assertTrue(isShown(R.id.return_home))
        back()
        assertTrue(activity.isFinishing)
    }

    @Test fun homeWithoutAComputerHasAWayBack() {
        open()
        tap(activity.findViewById(R.id.return_home))
        assertTrue(isShown(R.id.library))
        assertFalse(isShown(R.id.record))
        tap(activity.findViewById(R.id.computer))
        assertTrue(isShown(R.id.setup))
    }

    @Test fun phoneChoiceSurvivesReopeningAndLeavesTheLibraryAlone() {
        pair("Studio")
        pair("Desk")
        val before = pairing.laptops()
        open("COMPUTERS")
        tap(activity.findViewById(R.id.phone_only))
        assertTrue(PhoneSpeech.phoneOnly)
        assertTrue(model.findViewById<TextView>(R.id.name).text.contains("Download to record"))
        assertEquals(before, pairing.laptops())
        controller.pause().stop().destroy()
        ReflectionHelpers.setField(PhoneSpeech, "folder", null)
        open("COMPUTERS")
        assertTrue(activity.findViewById<RadioButton>(R.id.phone_only).isChecked)
        tap(activity.findViewById(R.id.automatic))
        assertFalse(PhoneSpeech.phoneOnly)
        assertEquals(before, pairing.laptops())
        tap(activity.findViewById(R.id.return_home))
        assertFalse(isShown(R.id.setup))
        assertTrue(isShown(R.id.library))
    }

    /** Dictation is in maranza-type. So this app needs no keyboard and no microphone for the background checks. */
    @Test fun theChecksStartWithoutOurKeyboardAndWithoutTheMicrophone() {
        assertFalse(Microphone.isAllowed(app))
        pair("Studio")
        open()
        assertEquals(ReadyService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
    }

    @Test fun noChecksWithoutAComputer() {
        open()
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun showsEachStateOfTheSpeechModel() {
        open()
        for ((step, line, action) in listOf(
            Triple(PhoneSpeech.Step.NONE, "\nOptional · EN, IT, PT", "Download (38 MB)"),
            Triple(PhoneSpeech.Step.DOWNLOADING, "\nDownloading · 42%", null),
            Triple(PhoneSpeech.Step.TESTING, "\nTesting speed…", null),
            Triple(PhoneSpeech.Step.READY, "\nReady · EN, IT, PT", "Remove (43 MB)"),
            Triple(PhoneSpeech.Step.TOO_SLOW, "\nThis phone is too slow", "Try again"),
            Triple(PhoneSpeech.Step.STOPPED, "\nDownload stopped", "Try again"),
            Triple(PhoneSpeech.Step.FULL, "\nCouldn’t save. Check phone storage", "Try again"),
        )) {
            PhoneSpeech.state.value = PhoneSpeech.State(step, 42)
            clock.idle()
            assertEquals("Speech on this phone$line", model.findViewById<TextView>(R.id.name).text.toString())
            assertEquals(action, model.findViewById<TextView>(R.id.action).takeIf { it.isShown }?.text)
            assertEquals(step == PhoneSpeech.Step.DOWNLOADING, model.findViewById<View>(R.id.progress).isShown)
        }
    }

    @Test fun pairedUsersDoNotSeeSetupAgain() {
        pair("Studio")
        open()
        assertFalse(isShown(R.id.setup))
    }

    @Test fun pairingFromSetupStaysThere() {
        open()
        tap(activity.findViewById(R.id.add))
        val search = shadowOf(activity).nextStartedActivityForResult
        pair("Studio")
        shadowOf(activity).receiveResult(search.intent, Activity.RESULT_OK, Intent())
        controller.pause().resume()
        clock.idle()
        assertEquals("Inference", text(R.id.title))
        assertEquals(listOf("Studio"), names())
        assertTrue(model.isShown)
    }

    @Test fun maranzaOpensTheListAndGetsTheUserBack() {
        assertNotNull("another app can open it", app.packageManager.resolveActivity(
            Intent("com.raythurnvoid.onlywhispers.COMPUTERS").setPackage(app.packageName), PackageManager.MATCH_DEFAULT_ONLY))
        listOf("Attic", "Studio", "Office").forEach(::pair)
        open("COMPUTERS")
        assertEquals("Inference", text(R.id.title))
        assertEquals("the current computer is first until the user moves one", "Attic", names().first())

        // Android can end the page while the user looks at another app.
        val saved = Bundle()
        controller.saveInstanceState(saved)
        open(saved = saved)
        assertTrue("the list is open again", isShown(R.id.title))
        assertEquals("Inference", text(R.id.title))
        back()
        assertTrue(activity.isFinishing)
    }

    @Test fun maranzaAsksBeforeItDropsADraft() {
        pair("Studio")
        open()
        val home = ReflectionHelpers.getField<LibraryScreen>(activity, "home")
        val draft = View(activity)
        ReflectionHelpers.setField(home, "editor", draft)
        fun ask(answer: Int) {
            controller.newIntent(Intent("com.raythurnvoid.onlywhispers.COMPUTERS"))
            clock.idle()
            assertFalse("the draft is still open", isShown(R.id.setup))
            ShadowAlertDialog.getLatestAlertDialog().getButton(answer).performClick()
            clock.idle()
        }
        ask(AlertDialog.BUTTON_NEGATIVE)
        assertSame("Cancel keeps the draft", draft, ReflectionHelpers.getField<View>(home, "editor"))
        assertFalse(isShown(R.id.setup))
        ask(AlertDialog.BUTTON_POSITIVE)
        assertTrue(isShown(R.id.setup))
        assertEquals("Inference", text(R.id.title))
        back()
        assertTrue(activity.isFinishing)
    }

    @Test fun theLauncherOpensTheNormalPageAgain() {
        listOf("Attic", "Studio").forEach(::pair)
        open("COMPUTERS")
        controller.newIntent(Intent(Intent.ACTION_MAIN)).pause().resume()
        clock.idle()
        assertFalse(isShown(R.id.setup))
    }

    // The order of the computers

    private val order get() = pairing.laptops().voiceOrder().map { it.label }
    private var downAt = 0L
    private var windowTop = 0f

    private fun openList(vararg names: String): List<String> {
        names.forEach(::pair)
        // A drag asks for a new frame at each frame, so the frames must wait for the clock.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        open("COMPUTERS")
        frames(3)
        val panel = activity.findViewById<ComputerList>(R.id.computer_list)
        activity.findViewById<View>(R.id.inference_page).scrollTo(0, panel.top)
        assertTrue("the panel fits the screen", panel.height < activity.window.decorView.height / 2)
        assertEquals("the current computer is first until the user moves one", names.first(), names().first())
        return names()
    }

    private fun openThree() = openList("Attic", "Studio", "Office")

    private fun frames(count: Int) = repeat(count) { clock.idleFor(Duration.ofMillis(16)) }

    /** The middle of the handle, where the page draws it. */
    private fun handle(index: Int): Pair<Float, Float> {
        frames(3)
        val view = rows.getChildAt(index).findViewById<View>(R.id.drag)
        val (x, y) = IntArray(2).also(view::getLocationOnScreen)
        return x + view.width / 2f to y + view.height / 2f
    }

    private fun touch(action: Int, vararg fingers: Pair<Float, Float>) {
        if (action == MotionEvent.ACTION_DOWN) downAt = SystemClock.uptimeMillis()
        val ids = Array(fingers.size) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val places = Array(fingers.size) { MotionEvent.PointerCoords().apply { x = fingers[it].first; y = fingers[it].second + windowTop; pressure = 1f } }
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, fingers.size, ids, places, 0, 0, 1f, 1f, 0, 0, 0, 0)
        event.offsetLocation(0f, -windowTop)
        activity.dispatchTouchEvent(event)
        event.recycle()
        clock.idle()
    }

    /** Holds the handle of a row and moves it by [rowsDown] rows. The finger stays down. */
    private fun drag(index: Int, rowsDown: Float): Pair<Float, Float> {
        val panel = activity.findViewById<ComputerList>(R.id.computer_list)
        panel.scrollTo(0, maxOf(0, rows.getChildAt(index).bottom - panel.height))
        val from = handle(index)
        val to = from.first to from.second + rowsDown * rows.getChildAt(index).height
        touch(MotionEvent.ACTION_DOWN, from)
        touch(MotionEvent.ACTION_MOVE, from.first to (from.second + to.second) / 2)
        touch(MotionEvent.ACTION_MOVE, to)
        frames(20)
        return to
    }

    @Test fun dragsAComputerDownInTheLowerWindow() {
        windowTop = 480f
        val (first, second, third) = openThree()
        val end = drag(0, 1.2f)
        val height = rows.getChildAt(0).height.toFloat()
        assertEquals("no scroll away from the edge", 0, activity.findViewById<View>(R.id.computer_list).scrollY)
        assertEquals("the row follows the finger", height * 1.2f, rows.getChildAt(0).translationY, 1f)
        assertEquals("the next row makes room", -height, rows.getChildAt(1).translationY, 0f)
        assertEquals("the last row stays", 0f, rows.getChildAt(2).translationY, 0f)
        assertTrue("saved only when the finger lifts", pairing.laptops().all { it.voiceRank == null })
        touch(MotionEvent.ACTION_UP, end)
        assertEquals(listOf(second, first, third), names())
        assertEquals(listOf(second, first, third), order)
        assertFalse("the menu", menu(0, null).any { it.startsWith("Move") })
    }

    @Test fun dragsAComputerUpWithTheFingerFarAway() {
        val (first, second, third) = openThree()
        // Out of the row, the list and the page.
        touch(MotionEvent.ACTION_UP, drag(2, -30f).copy(first = -50f))
        assertEquals(listOf(third, first, second), names())
        assertEquals(listOf(third, first, second), order)
    }

    @Test fun aDragThatEndsInTheSamePlaceSavesNothing() {
        val before = openThree()
        val start = handle(1)
        val far = drag(1, 1f)
        // The finger crossed the edge. Return to the original slot, which moved with the list.
        val scroll = activity.findViewById<ComputerList>(R.id.computer_list).scrollY
        val slot = start.first to start.second - scroll
        touch(MotionEvent.ACTION_MOVE, slot)
        assertEquals("back under the finger", 0f, rows.getChildAt(1).translationY, 1f)
        touch(MotionEvent.ACTION_UP, slot)
        assertNotEquals(slot, far)
        assertEquals(before, names())
        assertEquals("back in its place", 0f, rows.getChildAt(1).translationY, 0f)
        assertTrue(pairing.laptops().all { it.voiceRank == null })
    }

    @Test fun aNewStatusDoesNotBreakADrag() {
        val near = CompletableDeferred<Boolean>()
        answer = { if (it == "Attic") near.await() else awaitCancellation() }
        val (first, second, third) = openThree()
        val end = drag(0, 1.2f)
        val row = rows.getChildAt(0)
        // A computer answers, the keyboard takes another one, and a new one is paired.
        near.complete(true)
        pairing.select(pairing.laptops().find { it.label == third }!!.id, automatic = true)
        pair("Library")
        clock.idle()
        assertSame("the row stays under the finger", row, rows.getChildAt(0))
        assertTrue(row.translationY > 0)
        touch(MotionEvent.ACTION_UP, end)
        assertEquals("the order that the user saw", listOf(second, first, third, "Library"), names())
        assertEquals(names(), order)
        assertTrue("the new status", row(1).endsWith("Nearby"))
    }

    @Test fun aFailedSaveBringsTheOldOrderBack() {
        val before = openThree()
        // Android cannot write to a full storage.
        val prefs = app.getSharedPreferences("pairing", 0)
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { it, method, _ ->
            if (method.name == "commit") false else it
        }
        val full = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, values ->
            if (method.name == "edit") editor else method.invoke(prefs, *values.orEmpty())
        }
        ReflectionHelpers.setField(ReflectionHelpers.getField<Pairing>(activity, "pairing"), "saved", full)
        touch(MotionEvent.ACTION_UP, drag(0, 2f))
        assertEquals("the old order", before, names())
        assertEquals("Couldn’t save. Check phone storage", text(R.id.result))
        assertTrue(isShown(R.id.result))
    }

    @Test fun aScreenReaderMovesAComputer() {
        val (first, second, third) = openThree()
        shadowOf(app.getSystemService(AccessibilityManager::class.java)).run { setEnabled(true); setTouchExplorationEnabled(true) }
        fun name(index: Int) = rows.getChildAt(index).findViewById<View>(R.id.name)
        fun actions(index: Int) = name(index).createAccessibilityNodeInfo().actionList.filter { it.label?.startsWith("Move") == true }
        fun act(index: Int, label: String) {
            assertTrue(name(index).performAccessibilityAction(actions(index).single { it.label == label }.id, null))
            clock.idle()
        }
        assertEquals(listOf("Move down"), actions(0).map { it.label })
        assertEquals(listOf("Move up", "Move down"), actions(1).map { it.label })
        assertEquals(listOf("Move up"), actions(2).map { it.label })
        act(2, "Move up")
        assertEquals(listOf(first, third, second), names())
        assertEquals(listOf(first, third, second), order)
        assertTrue("the reader stays on the computer", name(1).isAccessibilityFocused)
        act(0, "Move down")
        assertEquals(listOf(third, first, second), order)
    }

    @Test fun androidTakesTheTouchAway() {
        val before = openThree()
        touch(MotionEvent.ACTION_CANCEL, drag(0, 2f))
        assertEquals(before, names())
        assertEquals(0f, rows.getChildAt(0).translationY, 0f)
        assertTrue(pairing.laptops().all { it.voiceRank == null })
    }

    @Test fun thePageClosesDuringADrag() {
        val before = openThree()
        val end = drag(0, 2f)
        controller.pause().stop()
        touch(MotionEvent.ACTION_UP, end)
        controller.restart().start().resume()
        clock.idle()
        assertEquals(before, names())
        assertTrue(pairing.laptops().all { it.voiceRank == null })
        touch(MotionEvent.ACTION_UP, drag(0, 2f))
        assertEquals("the next drag works", before.first(), names().last())
    }

    @Test fun aSecondFingerDoesNothing() {
        val (first, second, third) = openThree()
        val end = drag(0, 1.2f)
        val other = handle(2)
        touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), end, other)
        touch(MotionEvent.ACTION_MOVE, end, other.copy(second = 0f))
        assertEquals("no second drag", 0f, rows.getChildAt(2).translationY, 0f)
        touch(MotionEvent.ACTION_POINTER_UP, end, other)
        touch(MotionEvent.ACTION_UP, other)
        assertEquals(listOf(second, first, third), order)
    }

    @Test fun aDragScrollsALongList() {
        val first = openList(*Array(12) { "Computer $it" }).first()
        val page = activity.findViewById<ComputerList>(R.id.computer_list)
        val start = handle(0)
        assertTrue("some rows are not on the screen", handle(11).second > page.height)
        val edge = start.first to IntArray(2).also(page::getLocationOnScreen)[1] + page.height - 5f
        touch(MotionEvent.ACTION_DOWN, start)
        touch(MotionEvent.ACTION_MOVE, edge)
        // The finger does not move any more.
        frames(400)
        assertEquals("held at the edge until the last row", rows.height - page.height, page.scrollY)
        touch(MotionEvent.ACTION_UP, edge)
        assertEquals(first, names().last())
        assertEquals(names(), order)
    }

    // The test of each computer

    private fun state(name: String) = row(names().indexOf(name)).substringAfter("\n").trim()
    private fun id(name: String) = pairing.laptops().single { it.label == name }.id
    private fun seconds(count: Long) = clock.idleFor(Duration.ofSeconds(count))

    @Test fun theOpenPageTestsAllComputers() {
        val start = CompletableDeferred<Unit>()
        val answers = mapOf("Attic" to true, "Studio" to false)
        answer = {
            start.await()
            when (it) {
                "Busy" -> throw LaptopException("busy")
                "Older" -> throw LaptopException("update")
                "Off" -> throw NoAnswerException()
                "Blocked" -> throw NoConnectionException(it)
                else -> answers.getValue(it)
            }
        }
        val names = answers.keys + listOf("Busy", "Older", "Off", "Blocked")
        names.forEach(::pair)
        val before = pairing.laptops()
        open("COMPUTERS")
        assertEquals(names, tested.toSet())
        assertTrue(names.all { state(it) == "Checking…" })
        start.complete(Unit)
        clock.idle()
        assertEquals(mapOf("Attic" to "Nearby", "Studio" to "Over Tailscale",
            "Busy" to "Connected", "Older" to "Connected", "Off" to "Not connected", "Blocked" to "Not connected"), names.associateWith(::state))
        seconds(60)
        assertEquals("the order and the choices stay", before, pairing.laptops())
        assertEquals("a test sends no sound", 0, NoConnection.count)
        assertFalse(isShown(R.id.result))
    }

    @Test fun aComputerThatFailsIsTestedUntilItAnswers() {
        var isOn = false
        answer = { if (it == "Attic" || isOn) true else throw NoAnswerException() }
        listOf("Attic", "Studio").forEach(::pair)
        open("COMPUTERS")
        assertEquals("Not connected", state("Studio"))
        val row = rows.getChildAt(1)
        clock.idleFor(Duration.ofMillis(4_900))
        assertEquals(2, tested.size)
        clock.idleFor(Duration.ofMillis(200))
        assertEquals("five seconds later", 3, tested.size)
        seconds(50)
        assertEquals(13, tested.size)
        assertSame("the same state is not drawn again", row, rows.getChildAt(1))
        isOn = true
        seconds(5)
        assertEquals("Nearby", state("Studio"))
        seconds(60)
        assertEquals("it answered", 14, tested.size)
        assertEquals("the other one answered at once", 1, tested.count { it == "Attic" })
    }

    @Test fun aSlowTestIsAloneAndTheNextOneWaits() {
        var running = 0
        answer = {
            assertEquals("one test at a time", 1, ++running)
            delay(30_000)
            running--
            throw NoAnswerException()
        }
        pair("Studio")
        open("COMPUTERS")
        seconds(34)
        assertEquals(1, tested.size)
        seconds(2)
        assertEquals(2, tested.size)
    }

    /** A test that still runs must end, and no other one may start. */
    private fun assertStops(stop: () -> Unit) {
        var running = 0
        answer = {
            if (it == "Off") throw NoAnswerException()
            running++
            try {
                awaitCancellation()
            } finally {
                running--
            }
        }
        listOf("Studio", "Off").forEach(::pair)
        open("COMPUTERS")
        assertEquals(1, running)
        stop()
        clock.idle()
        assertEquals("the running test ends", 0, running)
        tested.clear()
        seconds(60)
        assertEquals("no new test", emptyList<String>(), tested)
    }

    @Test fun theTestsStopInHome() = assertStops { tap(rows.getChildAt(0).findViewById(R.id.name)) }

    /** Another app opens, or the screen goes off. */
    @Test fun theTestsStopWhenThePageIsNotVisible() {
        assertStops { controller.pause().stop() }
        controller.restart().start().resume()
        clock.idle()
        assertEquals("the list tests again", setOf("Studio", "Off"), tested.toSet())
        assertEquals("Checking…", state("Studio"))
    }

    private fun openWithLateAnswer(): CompletableDeferred<Unit> {
        val closed = CompletableDeferred<Unit>()
        answer = {
            if (it != "Studio") awaitCancellation()
            // Closing the connection finishes even if the page has gone away.
            withContext(NonCancellable) { closed.await() }
            true
        }
        pair("Studio")
        open("COMPUTERS")
        return closed
    }

    @Test fun aLateAnswerCannotRestartTestsAfterThePageCloses() {
        pair("Office")
        val closed = openWithLateAnswer()
        assertEquals(setOf("Office", "Studio"), tested.toSet())
        controller.pause().stop()
        tested.clear()
        closed.complete(Unit)
        clock.idle()
        assertEquals("a late answer from Studio must not restart Office", emptyList<String>(), tested)
    }

    @Test fun aLateAnswerIsIgnoredWhenDictationStarts() {
        val closed = openWithLateAnswer()
        PhoneSpeech.hold()
        try {
            clock.idle()
            closed.complete(Unit)
            clock.idle()
            assertEquals("no late status during dictation", "Checking…", state("Studio"))
        } finally {
            PhoneSpeech.release()
        }
        clock.idle()
        assertEquals("test again after dictation", 2, tested.size)
    }

    @Test fun theTestsStopDuringADictation() {
        assertStops { PhoneSpeech.hold() }
        assertEquals("the status stays", "Not connected", state("Off"))
        PhoneSpeech.release()
        clock.idle()
        assertEquals("the tests go on", setOf("Studio", "Off"), tested.toSet())
    }

    @Test fun aComputerThatAnsweredIsNotTestedAfterADictation() {
        answer = { true }
        pair("Studio")
        open("COMPUTERS")
        PhoneSpeech.hold()
        seconds(1)
        PhoneSpeech.release()
        seconds(60)
        assertEquals(1, tested.size)
    }

    private fun closesBeforeTheRequest(name: String, expected: String) {
        answer = { Laptop.checkRoute(app, pairing, pairing.laptops().single()) }
        pair(name)
        open("COMPUTERS")
        assertEquals(expected, state(name))
        seconds(60)
        assertEquals("no retry after the computer refused", 1, tested.size)
    }

    @Test fun aComputerThatForgotThisPhoneIsNotTestedAgain() = closesBeforeTheRequest("Studio", "Pair again")

    @Test fun aBusyComputerIsNotTestedAgain() = closesBeforeTheRequest("Busy", "Connected")

    @Test fun onlyANewComputerIsTested() {
        answer = { throw NoAnswerException() }
        listOf("Attic", "Studio").forEach(::pair)
        open("COMPUTERS")
        answer = { awaitCancellation() }
        seconds(5)
        tested.clear()
        // A test can save a new Tailscale address.
        pairing.rememberRoute(id("Attic"), "100.72.1.1:42160")
        pairing.rename(id("Studio"), "Desk")
        pair("Library")
        ReflectionHelpers.callInstanceMethod<Any>(activity, "showPage")
        clock.idle()
        assertEquals("the others are not tested again", listOf("Library"), tested)
        assertEquals("Not connected", state("Desk"))
        menu(names().indexOf("Desk"), "Remove")
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        clock.idle()
        assertEquals(setOf(id("Attic"), id("Library")), ReflectionHelpers.getField<Map<String, *>>(activity, "tests").keys)
        assertEquals(listOf("Library"), tested)
    }

    @Test fun oneComputerHasNoHandle() {
        pair("Studio")
        open("COMPUTERS")
        assertFalse(rows.getChildAt(0).findViewById<View>(R.id.drag).isShown)
    }

    @Test fun theFirstComputerFromMaranzaStaysOnTheList() {
        open("COMPUTERS")
        assertEquals("Inference", text(R.id.title))
        tap(activity.findViewById(R.id.add))
        val search = shadowOf(activity).nextStartedActivityForResult
        pair("Studio")
        shadowOf(activity).receiveResult(search.intent, Activity.RESULT_OK, Intent())
        controller.pause().resume()
        clock.idle()
        assertEquals("Inference", text(R.id.title))
        assertEquals(listOf("Studio"), names())
        back()
        assertTrue(activity.isFinishing)
    }

    @Test fun removingTheLastComputerOpensSetup() {
        pair("Studio")
        open()
        val choose = MainActivity::class.java.getDeclaredMethod("chooseComputer").apply { isAccessible = true }
        choose.invoke(activity)
        clock.idle()
        menu(0, "Remove")
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        clock.idle()
        assertEquals("Inference", text(R.id.title))
    }
}
