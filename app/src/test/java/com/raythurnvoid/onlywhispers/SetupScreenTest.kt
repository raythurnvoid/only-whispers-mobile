package com.raythurnvoid.onlywhispers

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.TextView
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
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
import org.robolectric.shadows.ShadowPopupMenu
import org.robolectric.util.ReflectionHelpers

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
        assertEquals("Enable the keyboard\nTurn on Only Whispers in Android settings.", row(0))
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
        assertEquals("Use Android’s keyboard switcher to choose Only Whispers.", text(R.id.result))
        activity.findViewById<TextView>(R.id.try_field).text = "My first words"
        tap(activity.findViewById(R.id.main))
        assertEquals("a second tap keeps the text", "My first words", text(R.id.try_field))
    }

    @Test fun showsEachStateOfTheSpeechModel() {
        open()
        for ((step, line, action) in listOf(
            Triple(PhoneSpeech.Step.NONE, "Optional. English, Italian and Portuguese.", "Download (38 MB)"),
            Triple(PhoneSpeech.Step.DOWNLOADING, "Downloading · 42%", null),
            Triple(PhoneSpeech.Step.TESTING, "Checking the speed of this phone…", null),
            Triple(PhoneSpeech.Step.READY, "Ready", "Remove (43 MB)"),
            Triple(PhoneSpeech.Step.TOO_SLOW, "This phone is too slow for it.", "Try again"),
            Triple(PhoneSpeech.Step.STOPPED, "The download stopped. Check your internet connection.", "Try again"),
            Triple(PhoneSpeech.Step.FULL, "Couldn’t save. Check your phone’s storage.", "Try again"),
        )) {
            PhoneSpeech.state.value = PhoneSpeech.State(step, 42)
            clock.idle()
            assertEquals("Speech on this phone\n$line", row(3))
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
        assertEquals("Maranza prefers computers in this order.", text(R.id.order_info))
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

    @Test fun movesAComputerForMaranza() {
        listOf("Attic", "Studio", "Office").forEach(::pair)
        open("COMPUTERS")
        val before = names()
        assertFalse("Move up" in menu(0, null))
        assertFalse("Move down" in menu(2, null))
        menu(2, "Move up")
        val after = listOf(before[0], before[2], before[1])
        assertEquals(after, names())
        assertEquals(after, pairing.laptops().voiceOrder().map { it.label })
        menu(0, "Move down")
        assertEquals(listOf(before[2], before[0], before[1]), pairing.laptops().voiceOrder().map { it.label })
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
