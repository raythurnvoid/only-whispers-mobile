package com.raythurnvoid.onlywhispers

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import kotlinx.coroutines.Job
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
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowPopupMenu
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], instrumentedPackages = ["com.raythurnvoid.onlywhispers"], shadows = [TestKey::class])
class SetupScreenTest {
    private val app = RuntimeEnvironment.getApplication()
    private val clock = shadowOf(Looper.getMainLooper())
    private val pairing = Pairing(app)
    private lateinit var controller: ActivityController<MainActivity>
    private val activity get() = controller.get()

    private fun pair(name: String) = pairing.add(PairedLaptop(name, EndpointTicket.fromAddr(
        EndpointAddr(SecretKey.generate().public(), null, listOf("192.0.2.5:42158"))).toString()))

    private fun open(action: String? = null, saved: Bundle? = null) {
        val intent = if (action == null) Intent(Intent.ACTION_MAIN) else Intent("com.raythurnvoid.onlywhispers.$action")
        controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        if (saved == null) controller.setup() else controller.setup(saved)
        clock.idle()
    }

    private fun enableKeyboard() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(app.getSystemService(InputMethodManager::class.java)).setEnabledInputMethodInfoList(
            listOf(InputMethodInfo(app.packageName, "Keyboard", "Only Whispers", null)))
    }

    private fun text(id: Int) = activity.findViewById<TextView>(id).text.toString()
    private fun isShown(id: Int) = activity.findViewById<View>(id).isShown
    private val rows get() = activity.findViewById<LinearLayout>(R.id.list)
    private fun row(index: Int) = rows.getChildAt(index).findViewById<TextView>(R.id.name).text.toString()
    private fun button(index: Int) = rows.getChildAt(index).findViewById<TextView>(R.id.action)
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
        PhoneSpeech.open(app)
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.NONE)
    }

    @After fun close() {
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.NONE)
    }

    @Test fun withoutAComputerTheSetupPageOpens() {
        open()
        assertEquals("Set up Only Whispers", text(R.id.title))
        assertEquals("Enable the keyboard", row(0))
        assertEquals("Allow microphone access", row(1))
        assertEquals("Turn on", text(R.id.main))
        assertEquals("Search", button(2).text)
        assertEquals("Download (38 MB)", button(3).text)
        assertFalse("nothing to return to", isShown(R.id.return_home))
        back()
        assertTrue(activity.isFinishing)
    }

    @Test fun optionalStepsDoNotBlockTheFirstDictation() {
        enableKeyboard()
        open()
        assertEquals("Start dictating", text(R.id.main))
        tap(activity.findViewById(R.id.main))
        assertTrue(isShown(R.id.try_field) && activity.findViewById<View>(R.id.try_field).hasFocus())
        assertEquals("Switch to the Only Whispers keyboard", text(R.id.result))
        activity.findViewById<TextView>(R.id.try_field).text = "My first words"
        tap(activity.findViewById(R.id.main))
        assertEquals("a second tap keeps the text", "My first words", text(R.id.try_field))
    }

    @Test fun showsEachStateOfTheSpeechModel() {
        open()
        for ((step, line, action) in listOf(
            Triple(PhoneSpeech.Step.NONE, "\nOptional · EN, IT, PT", "Download (38 MB)"),
            Triple(PhoneSpeech.Step.DOWNLOADING, "\nDownloading · 42%", null),
            Triple(PhoneSpeech.Step.TESTING, "\nTesting speed…", null),
            Triple(PhoneSpeech.Step.READY, "", "Remove (43 MB)"),
            Triple(PhoneSpeech.Step.TOO_SLOW, "\nThis phone is too slow", "Try again"),
            Triple(PhoneSpeech.Step.STOPPED, "\nDownload stopped", "Try again"),
            Triple(PhoneSpeech.Step.FULL, "\nCouldn’t save. Check phone storage", "Try again"),
        )) {
            PhoneSpeech.state.value = PhoneSpeech.State(step, 42)
            clock.idle()
            assertEquals("Speech on this phone$line", row(3))
            assertEquals(action, button(3).takeIf { it.isShown }?.text)
            assertEquals(step == PhoneSpeech.Step.DOWNLOADING, rows.getChildAt(3).findViewById<View>(R.id.progress).isShown)
        }
    }

    @Test fun pairedUsersDoNotSeeSetupAgain() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
        pair("Studio")
        open()
        assertFalse(isShown(R.id.setup))
    }

    @Test fun pairingFromSetupStaysThere() {
        open()
        tap(button(2))
        val search = shadowOf(activity).nextStartedActivityForResult
        pair("Studio")
        shadowOf(activity).receiveResult(search.intent, Activity.RESULT_OK, Intent())
        controller.pause().resume()
        clock.idle()
        assertEquals("Setup", text(R.id.title))
        assertEquals("Computer\nStudio", row(2))
        tap(button(2))
        assertEquals("Edit opens the list", "Choose a computer", text(R.id.title))
    }

    @Test fun maranzaOpensTheListAndGetsTheUserBack() {
        assertNotNull("another app can open it", app.packageManager.resolveActivity(
            Intent("com.raythurnvoid.onlywhispers.COMPUTERS").setPackage(app.packageName), PackageManager.MATCH_DEFAULT_ONLY))
        listOf("Attic", "Studio", "Office").forEach(::pair)
        open("COMPUTERS")
        assertEquals("Choose a computer", text(R.id.title))
        assertEquals("the current computer is first until the user moves one", "Attic", names().first())
        tap(activity.findViewById(R.id.keyboard_setup))
        assertEquals("Setup", text(R.id.title))
        back()
        assertEquals("Choose a computer", text(R.id.title))

        // Android can end the page while the user looks at another app.
        val saved = Bundle()
        controller.saveInstanceState(saved)
        open(saved = saved)
        assertTrue("the list is open again", isShown(R.id.title))
        assertEquals("Choose a computer", text(R.id.title))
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
        assertEquals("Choose a computer", text(R.id.title))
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

    private fun openList(vararg names: String): List<String> {
        names.forEach(::pair)
        // A drag asks for a new frame at each frame, so the frames must wait for the clock.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        open("COMPUTERS")
        // Its answers draw the list again.
        ReflectionHelpers.getField<Job>(activity, "looking").cancel()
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
        val places = Array(fingers.size) { MotionEvent.PointerCoords().apply { x = fingers[it].first; y = fingers[it].second; pressure = 1f } }
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, fingers.size, ids, places, 0, 0, 1f, 1f, 0, 0, 0, 0)
        activity.dispatchTouchEvent(event)
        event.recycle()
        clock.idle()
    }

    /** Holds the handle of a row and moves it by [rowsDown] rows. The finger stays down. */
    private fun drag(index: Int, rowsDown: Float): Pair<Float, Float> {
        val from = handle(index)
        val to = from.first to from.second + rowsDown * rows.getChildAt(index).height
        touch(MotionEvent.ACTION_DOWN, from)
        touch(MotionEvent.ACTION_MOVE, from.first to (from.second + to.second) / 2)
        touch(MotionEvent.ACTION_MOVE, to)
        frames(20)
        return to
    }

    @Test fun dragsAComputerDown() {
        val (first, second, third) = openThree()
        val end = drag(0, 1.2f)
        val height = rows.getChildAt(0).height.toFloat()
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
        touch(MotionEvent.ACTION_MOVE, start)
        touch(MotionEvent.ACTION_UP, start)
        assertNotEquals(start, far)
        assertEquals(before, names())
        assertEquals("back in its place", 0f, rows.getChildAt(1).translationY, 0f)
        assertTrue(pairing.laptops().all { it.voiceRank == null })
    }

    @Test fun aNewStatusDoesNotBreakADrag() {
        val (first, second, third) = openThree()
        val end = drag(0, 1.2f)
        val row = rows.getChildAt(0)
        // A computer answers, the keyboard takes another one, and a new one is paired.
        ReflectionHelpers.getField<MutableMap<String, Boolean>>(activity, "isNear")[pairing.laptops().find { it.label == first }!!.id] = true
        pairing.select(pairing.laptops().find { it.label == third }!!.id, automatic = true)
        pair("Library")
        ReflectionHelpers.callInstanceMethod<Any>(activity, "showPage")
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
        val page = activity.findViewById<ScrollView>(R.id.setup)
        val start = handle(0)
        assertTrue("some rows are not on the screen", handle(11).second > page.height)
        val edge = start.first to page.height - 5f
        touch(MotionEvent.ACTION_DOWN, start)
        touch(MotionEvent.ACTION_MOVE, edge)
        // The finger does not move any more.
        frames(400)
        assertTrue(page.scrollY > 0)
        touch(MotionEvent.ACTION_UP, edge)
        assertEquals(first, names().last())
        assertEquals(names(), order)
    }

    @Test fun oneComputerHasNoHandle() {
        pair("Studio")
        open("COMPUTERS")
        assertFalse(rows.getChildAt(0).findViewById<View>(R.id.drag).isShown)
    }

    @Test fun theFirstComputerFromMaranzaStaysOnTheList() {
        open("COMPUTERS")
        assertEquals("Pair a computer", text(R.id.title))
        tap(activity.findViewById(R.id.main))
        val search = shadowOf(activity).nextStartedActivityForResult
        pair("Studio")
        shadowOf(activity).receiveResult(search.intent, Activity.RESULT_OK, Intent())
        controller.pause().resume()
        clock.idle()
        assertEquals("Choose a computer", text(R.id.title))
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
        assertEquals("Set up Only Whispers", text(R.id.title))
    }
}
