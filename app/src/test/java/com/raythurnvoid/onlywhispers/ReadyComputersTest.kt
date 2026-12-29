package com.raythurnvoid.onlywhispers

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.os.Looper
import android.os.PowerManager
import android.widget.CheckBox
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], instrumentedPackages = ["com.raythurnvoid.onlywhispers"], shadows = [TestKey::class])
class ReadyComputersTest {
    private val clock = shadowOf(Looper.getMainLooper())
    private val scope = MainScope()
    private fun pc(name: String, preferred: Boolean): PairedLaptop {
        val address = EndpointAddr(SecretKey.generate().public(), null, listOf("192.0.2.5:42158"))
        return PairedLaptop(name, EndpointTicket.fromAddr(address).toString(), preferred)
    }

    private val studio = pc("Studio", true)
    private val office = pc("Office", false)
    private val paired = listOf(office, studio)
    private val ready = ReadyComputers(paired) {}
    private fun path(pc: PairedLaptop) = KeyboardPath(pc, pc.address, Laptop.RELAY_MS)

    @After fun close() {
        scope.cancel()
        clock.idle()
    }

    @Test fun tapDuringCheckUsesVerifiedAlternativeWithoutWaitingForVpn() {
        val started = mutableListOf<String>()
        val sent = mutableListOf<String>()
        val verified = CompletableDeferred<Unit>()
        scope.launch {
            ready.refresh {
                started += it.name
                if (it.selected) delay(Laptop.RELAY_MS) else verified.await()
                path(it)
            }
        }
        fun tap() = scope.launch { ready.route(paired) { route, _ -> sent.add(route.computer.name); "ok" } }
        val cancelled = tap()
        clock.idle()
        assertEquals(2, started.size)
        assertTrue("no capture during checks", sent.isEmpty())
        cancelled.cancel()
        tap()
        verified.complete(Unit)
        clock.idle()
        assertEquals("use the verified alternative immediately", listOf("Office"), sent)
        tap()
        clock.idle()
        assertEquals("rapid return reuses the check", 2, started.size)
        clock.idleFor(Duration.ofMillis(Laptop.RELAY_MS))
        tap()
        clock.idle()
        assertEquals(listOf("Office", "Office", "Studio"), sent)
    }

    @Test fun preferenceDropAndFailureAfterStart() {
        val sent = mutableListOf<String>()
        scope.launch { ready.refresh(::path) }
        clock.idle()
        val switched = listOf(studio.copy(selected = false), office.copy(selected = true))
        assertTrue(ready.matches(switched))
        assertFalse(ready.matches(listOf(office)))
        assertFalse(ready.matches(listOf(office, studio.copy(tailscale = "100.72.1.1:42158"))))
        val job = scope.launch {
            val text = ready.route(switched) { route, _ ->
                sent += route.computer.name
                if (route.computer == office) {
                    assertTrue(route.timeout < Laptop.DIRECT_MS)
                    null
                } else "ok"
            }
            assertEquals("ok", text)
            try {
                ready.route(switched) { route, start ->
                    start()
                    sent += route.computer.name
                    throw LostSoundException()
                }
                fail("speech must never fall back after it starts")
            } catch (_: LostSoundException) {}
        }
        clock.idle()
        assertTrue(job.isCompleted && !job.isCancelled)
        assertEquals("discard a failed route", listOf("Office", "Studio", "Studio"), sent)
    }

    @Test fun silenceIsBoundedButARefusalIsAnError() {
        var fallback = false
        var refused = false
        scope.launch {
            ready.refresh { delay(4_000); if (it.selected) throw UnknownPhoneException(it.name) else null }
        }
        scope.launch { fallback = ready.route(paired) { _, _ -> error("no speech") } == null }
        clock.idleFor(Duration.ofMillis(Laptop.DIRECT_MS))
        assertTrue("bound the cold wait", fallback)
        clock.idleFor(Duration.ofSeconds(1))
        scope.launch {
            try {
                ready.route(paired) { _, _ -> error("refused") }
            } catch (_: UnknownPhoneException) {
                refused = true
            }
        }
        clock.idle()
        assertTrue(refused)
    }

    @Test fun preserveRefusalWhenThePreferredCheckTimesOut() {
        for (error in listOf(UnknownPhoneException("Office"), LaptopException("busy"))) {
            val computers = ReadyComputers(paired) {}
            scope.launch { computers.refresh { if (it.selected) awaitCancellation() else throw error } }
            var failure: Exception? = null
            scope.launch {
                try {
                    computers.route(paired) { _, _ -> error("no recording") }
                } catch (e: Exception) {
                    failure = e
                }
            }
            clock.idleFor(Duration.ofMillis(Laptop.DIRECT_MS))
            assertSame("never use Google after a refusal", error, failure)
        }
    }

    @Test fun allowTheOnlyAvailableComputerTheFullDialTime() {
        scope.launch { ready.refresh { if (it.selected) path(it) else null } }
        clock.idle()
        var time = 0L
        scope.launch { ready.route(paired) { route, _ -> time = route.timeout; "ok" } }
        clock.idle()
        assertEquals("no faster computer to reserve time for", Laptop.DIRECT_MS, time)
    }

    @Test fun longSpeechExpiresAnswersBeforeChecksResume() {
        var state = 0
        val computers = ReadyComputers(paired) { state = it }
        var checks = 0
        scope.launch { computers.refresh { if (++checks > 2) awaitCancellation() else path(it) } }
        clock.idle()
        assertEquals(R.string.computer_ready, state)
        scope.launch { computers.route(paired) { _, start -> start(); delay(60_000); "ok" } }
        clock.idleFor(Duration.ofMinutes(1))
        assertEquals("expired answers cannot show ready", R.string.checking, state)
    }

    @Test fun refreshReplacesAnOldAnswerAndLosingTheNetworkCancelsTheDial() {
        var checks = 0
        val used = mutableListOf<String>()
        scope.launch { ready.refresh { checks++; if (checks <= 2 || it == office) path(it) else null } }
        clock.idleFor(Duration.ofSeconds(29))
        assertEquals(2, checks)
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals(4, checks)
        var invalid = false
        scope.launch {
            try {
                ready.route(paired) { route, start ->
                    used += route.computer.name
                    delay(30)
                    start()
                    error("stale network cannot start a mic")
                }
            } catch (_: NoAnswerException) {
                invalid = true
            }
        }
        clock.idle()
        assertEquals("replace the old preferred result", listOf("Office"), used)
        ready.invalidate()
        clock.idleFor(Duration.ofMillis(30))
        assertTrue("discard the old network before recording", invalid)
    }

    @Test fun stopDoesNotInterruptSpeechOrRunPeriodicChecksDuringIt() {
        var checks = 0
        val worker = scope.launch { ready.refresh { checks++; path(it) } }
        clock.idle()
        val take = scope.launch { ready.route(paired) { _, start -> start(); awaitCancellation() } }
        clock.idleFor(Duration.ofMinutes(1))
        assertEquals(2, checks)
        worker.cancel()
        clock.idle()
        assertFalse("keep the endpoint during speech", worker.isCompleted)
        take.cancel()
        clock.idle()
        assertTrue(worker.isCompleted)
    }

    @Test fun pauseOnLockScreenOffAndNetworkLossAndStopFromNotification() {
        val owner = Robolectric.buildService(ReadyService::class.java).create()
        val service = owner.get()
        val network = service.getSystemService(ConnectivityManager::class.java)
        val active = network.activeNetwork!!
        val lock = shadowOf(service.getSystemService(KeyguardManager::class.java))
        val power = shadowOf(service.getSystemService(PowerManager::class.java))
        val pairing = Pairing(service)
        pairing.add(studio)
        pairing.add(office)
        var starts = 0
        var pending = 0
        val prepare: suspend (Context, ReadyComputers) -> Unit = { _, computers ->
            computers.refresh {
                starts++
                pending++
                try { awaitCancellation() } finally { pending-- }
            }
        }
        ReflectionHelpers.setField(service, "prepare", prepare)
        fun signal(action: String) {
            service.sendBroadcast(Intent(action))
            clock.idle()
        }
        lock.setKeyguardLocked(true)
        power.turnScreenOn(true)
        assertNull(ReadyService.computers(paired))
        service.onStartCommand(Intent(), 0, 1)
        clock.idle()
        assertEquals("never check on the lock screen", 0, starts)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)
        val callback = shadowOf(network).networkCallbacks.single()
        lock.setKeyguardLocked(false)
        signal(Intent.ACTION_USER_PRESENT)
        assertEquals(2, pending)
        pairing.select(office.id)
        clock.idle()
        assertEquals("selection alone keeps the checks", 2, starts)
        power.turnScreenOn(false)
        signal(Intent.ACTION_SCREEN_OFF)
        assertEquals(0, pending)
        power.turnScreenOn(true)
        signal(Intent.ACTION_SCREEN_ON)
        assertEquals(2, pending)
        callback.onLost(active)
        clock.idle()
        assertEquals(0, pending)
        callback.onLinkPropertiesChanged(active, LinkProperties())
        clock.idle()
        assertEquals(2, pending)
        pairing.remove(office.id)
        clock.idle()
        assertEquals(1, pending)
        val notice = shadowOf(service).lastForegroundNotification
        service.onStartCommand(shadowOf(notice.actions.single().actionIntent).savedIntent, 0, 2)
        assertTrue(shadowOf(service).isStoppedBySelf)
        owner.destroy()
        clock.idle()
        assertEquals(0, pending)
        assertEquals(0, ReadyService.status.value)
        assertTrue(shadowOf(network).networkCallbacks.isEmpty())
    }

    @Test fun optInAsksOnceAndStillStartsWithNotificationsDenied() {
        val owner = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = owner.get()
        clock.idle()
        Pairing(activity).add(studio)
        activity.findViewById<android.view.View>(R.id.keyboard_setup).performClick()
        val option = activity.findViewById<CheckBox>(R.id.keep_ready)
        val ui = shadowOf(activity)
        assertFalse(option.isChecked)
        option.performClick()
        val request = ui.lastRequestedPermission
        assertEquals(listOf(android.Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
        assertEquals(ReadyService::class.java.name, ui.nextStartedService.component!!.className)
        option.performClick()
        assertSame("no second prompt", request, ui.lastRequestedPermission)
        assertEquals(ReadyService::class.java.name, ui.nextStartedService.component!!.className)
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf())
        ReadyService.status.value = R.string.ready_offline
        clock.idle()
        assertTrue("dismissal still leaves an in-app stop control", option.isChecked)
        option.performClick()
        assertEquals(ReadyService::class.java.name, ui.nextStoppedService.component!!.className)
        ReadyService.status.value = 0
        owner.pause().stop().destroy()
    }
}
