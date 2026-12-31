package com.raythurnvoid.onlywhispers

import android.app.Activity
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.CaptureActivity
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PairingScreenTest {
    private val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()

    @Test fun keyboardOpensPairingAndBackReturnsToTheCaller() {
        val request = android.content.Intent("com.raythurnvoid.onlywhispers.PAIR")
        val host = Robolectric.buildActivity(MainActivity::class.java, request).setup().get()
        val near = shadowOf(host).nextStartedActivityForResult.intent
        assertEquals(NearActivity::class.java.name, near.component!!.className)
        shadowOf(host).receiveResult(near, Activity.RESULT_CANCELED, null)
        assertTrue(host.isFinishing)
    }

    @Test fun scannerTimesOutAfterTwoMinutesAndReturnsToPairing() {
        val host = shadowOf(activity)
        val rows = activity.findViewById<LinearLayout>(R.id.list)
        val search = rows.getChildAt(2).findViewById<TextView>(R.id.action)
        search.performClick()
        host.receiveResult(host.nextStartedActivityForResult.intent, NearActivity.SCAN, null)
        val scan = host.nextStartedActivityForResult.intent
        assertEquals(120_000L, scan.getLongExtra(Intents.Scan.TIMEOUT, 0))

        // Create the real timer without resuming the camera.
        val scanner = Robolectric.buildActivity(CaptureActivity::class.java, scan).create()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofMillis(119_999))
        assertFalse(scanner.get().isFinishing)
        clock.idleFor(Duration.ofMillis(1))
        assertTrue(scanner.get().isFinishing)
        val result = shadowOf(scanner.get())
        assertEquals(Activity.RESULT_CANCELED, result.resultCode)
        assertTrue(result.resultIntent.getBooleanExtra(Intents.Scan.TIMEOUT, false))
        host.receiveResult(scan, result.resultCode, result.resultIntent)
        scanner.destroy()
        val again = rows.getChildAt(2).findViewById<TextView>(R.id.action)
        assertTrue(again.isShown && again.isEnabled)
        assertEquals("Search", again.text)
        assertFalse(activity.findViewById<View>(R.id.result).isShown)
    }

    private fun bounds(page: ViewGroup, id: Int): Rect {
        val width = (320 * activity.resources.displayMetrics.density).toInt()
        page.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(width * 2, View.MeasureSpec.EXACTLY))
        page.layout(0, 0, page.measuredWidth, page.measuredHeight)
        val button = page.findViewById<View>(id)
        val rect = Rect()
        button.getDrawingRect(rect)
        page.offsetDescendantRectToMyCoords(button, rect)
        assertFalse(rect.isEmpty)
        return rect
    }

    @Test fun scanStaysPutWhenTheSearchHintWraps() {
        val page = activity.layoutInflater.inflate(R.layout.near, null) as ViewGroup
        page.findViewById<View>(R.id.scan).visibility = View.VISIBLE
        val message = page.findViewById<TextView>(R.id.message)
        message.setText(R.string.near_search)
        val scan = bounds(page, R.id.scan)
        message.setText(R.string.near_none)
        assertEquals(scan, bounds(page, R.id.scan))
    }

    @Test fun connectionResultDoesNotMoveTheButtons() {
        val page = activity.findViewById<ViewGroup>(R.id.setup)
        page.findViewById<View>(R.id.one).visibility = View.GONE
        page.findViewById<TextView>(R.id.main).setText(R.string.test)
        page.findViewById<View>(R.id.add).visibility = View.VISIBLE
        val list = page.findViewById<LinearLayout>(R.id.list)
        val address = EndpointAddr(SecretKey.generate().public(), null, listOf("192.0.2.5:42158"))
        val laptop = PairedLaptop("Test Desk", EndpointTicket.fromAddr(address).toString(), true, tailscale = "100.72.1.1:42160")
        val show = MainActivity::class.java.getDeclaredMethod("showLaptops", LinearLayout::class.java, List::class.java)
        show.isAccessible = true
        fun refresh() {
            list.removeAllViews()
            show.invoke(activity, list, listOf(laptop))
        }
        refresh()
        val test = bounds(page, R.id.main)
        val add = bounds(page, R.id.add)
        // The Tailscale hint wraps on a narrow phone.
        @Suppress("UNCHECKED_CAST")
        val nearby = MainActivity::class.java.getDeclaredField("isNear").apply { isAccessible = true }
            .get(activity) as MutableMap<String, Boolean>
        nearby[laptop.id] = false
        refresh()
        assertEquals(test, bounds(page, R.id.main))
        assertEquals(add, bounds(page, R.id.add))
        val result = page.findViewById<TextView>(R.id.result)
        result.setText(R.string.offline)
        result.visibility = View.VISIBLE
        assertEquals(test, bounds(page, R.id.main))
        assertEquals(add, bounds(page, R.id.add))
        nearby[laptop.id] = true
        refresh()
        result.setText(R.string.test_both)
        page.findViewById<TextView>(R.id.main).setText(R.string.test_again)
        page.findViewById<View>(R.id.try_field).visibility = View.VISIBLE
        assertEquals(test, bounds(page, R.id.main))
        assertEquals(add, bounds(page, R.id.add))
    }
}
