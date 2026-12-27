package com.raythurnvoid.onlywhispers

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Pairs without the camera: a list of the laptops nearby, then the user compares 6 digits. */
class NearActivity : Activity() {
    private val scope = MainScope()
    private var search: Job? = null
    /** Runs from the tap on a laptop until it is paired or not. */
    private var work: Job? = null
    private lateinit var message: TextView
    private lateinit var found: LinearLayout
    private lateinit var compare: View
    private lateinit var scan: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Another app must not be able to cover the digits with other ones.
        if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        setContentView(R.layout.near)
        message = findViewById(R.id.message)
        found = findViewById(R.id.found)
        compare = findViewById(R.id.compare)
        scan = findViewById(R.id.scan)
        scan.setOnClickListener { finishWith(SCAN) }
        if (localNetworkAllowed()) search() else requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), 0)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (localNetworkAllowed()) search() else finishWith(FAILED, getString(R.string.no_network))
    }

    /** Leaving this screen is a Cancel. */
    override fun onStop() {
        super.onStop()
        if (isFinishing) return
        if (work?.isActive == true) finishWith(FAILED, getString(R.string.not_paired_now)) else finish()
    }

    /** Every way out ends here, also Back. Stop the pairing at once, because onDestroy can come much later. */
    override fun finish() {
        work?.cancel()
        super.finish()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun finishWith(result: Int, text: String? = null) {
        setResult(result, Intent().putExtra(TEXT, text))
        finish()
    }

    /** [problem] stays on the screen until the user taps a laptop. */
    private fun search(problem: String? = null) {
        compare.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        found.removeAllViews()
        found.visibility = View.VISIBLE
        scan.visibility = View.VISIBLE
        findViewById<TextView>(R.id.title).setText(R.string.choose_computer)
        message.show(true)
        message.setTextColor(getColor(if (problem == null) R.color.ink else R.color.problem))
        message.text = problem ?: getString(R.string.near_search)
        search = scope.launch {
            val hint = launch {
                delay(HINT_MS)
                if (problem == null) message.setText(R.string.near_none)
            }
            LaptopFinder.findNew().distinctUntilChanged().collect { laptops ->
                if (laptops.isNotEmpty() && hint.isActive) hint.cancel()
                if (problem == null) {
                    message.show(laptops.isEmpty())
                    if (laptops.isEmpty()) message.setText(if (hint.isActive) R.string.near_search else R.string.near_none)
                }
                found.removeAllViews()
                for (laptop in laptops) found.addView(
                    Button(this@NearActivity, null, 0, R.style.Found).apply {
                        text = laptop.name
                        setOnClickListener { pair(laptop) }
                    },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (found.childCount > 0 || problem != null) topMargin = (8 * resources.displayMetrics.density).toInt()
                    },
                )
            }
        }
    }

    internal fun pair(laptop: PairedLaptop) {
        search?.cancel()
        found.visibility = View.GONE
        scan.visibility = View.GONE
        message.show(true)
        message.setTextColor(getColor(R.color.ink))
        message.setText(R.string.connecting)
        work = scope.launch {
            val pairing = Pairing(this@NearActivity)
            val problem = try {
                Laptop.pairNear(this@NearActivity, pairing.phoneKey(), laptop, { isSame(laptop.name, it) }) { paired ->
                    pairing.add(paired)
                    // From here on no Cancel is possible.
                    finishWith(RESULT_OK, getString(R.string.paired, paired.name))
                }
                return@launch
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                problemText(error)
            }
            search(problem)
        }
    }

    /** Shows the digits. They stay on the screen until the end, because the user compares them on the laptop too. */
    internal suspend fun isSame(name: String, digits: String): Boolean {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        findViewById<TextView>(R.id.title).setText(R.string.match_codes)
        message.text = getString(R.string.near_compare, name)
        findViewById<TextView>(R.id.digits).apply {
            text = digits.chunked(3).joinToString(" ")
            // Read each digit, not a number.
            contentDescription = digits.toList().joinToString(" ")
        }
        val same = findViewById<Button>(R.id.same)
        val other = findViewById<Button>(R.id.other)
        val answer = CompletableDeferred<Boolean>()
        val shown = SystemClock.elapsedRealtime()
        // A stranger can take the place of the laptop at the moment of the tap. So a tap right after new digits does not count.
        same.setOnClickListener { if (SystemClock.elapsedRealtime() - shown >= NEW_DIGITS_MS) answer.complete(true) }
        same.visibility = View.VISIBLE
        other.setText(R.string.codes_differ)
        other.setOnClickListener { answer.complete(false) }
        compare.visibility = View.VISIBLE
        return answer.await().also {
            // The old digits go away at once. To close the connection can take some seconds.
            if (!it) compare.visibility = View.GONE
            // With the name the text keeps its height, so the button for Cancel does not move up under the finger.
            message.text = if (it) getString(R.string.near_wait, name) else getString(R.string.other_digits)
            // Not GONE: then the other button would move here, and a second tap would cancel.
            same.visibility = View.INVISIBLE
            other.setText(R.string.cancel)
            other.setOnClickListener { cancelPairing() }
        }
    }

    /** The digits are still there, so the user can also see only now that they differ. */
    private fun cancelPairing() {
        work?.cancel()
        search()
    }

    companion object {
        const val TEXT = "text"
        /** The user wants the QR code. */
        const val SCAN = RESULT_FIRST_USER
        const val FAILED = RESULT_FIRST_USER + 1
        private const val HINT_MS = 5_000L
        private const val NEW_DIGITS_MS = 1_000L
    }
}
