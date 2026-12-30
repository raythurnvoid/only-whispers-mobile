package com.raythurnvoid.onlywhispers

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.os.Looper
import android.os.PowerManager
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodManager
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

    @Test fun voicePriorityWinsOverReplyOrderAndSkipsOfflineComputers() {
        val desk = pc("Desk", false)
        val list = listOf(studio.copy(voiceRank = 2), desk.copy(voiceRank = 0), office.copy(voiceRank = 1))
        val checks = ReadyComputers(list) {}
        val sent = mutableListOf<String>()
        scope.launch { checks.refresh { if (it.id == desk.id) null else path(it) } }
        clock.idle()
        scope.launch {
            checks.route(list, useVoiceOrder = true) { route, start ->
                start()
                sent += route.computer.label
                "ok"
            }
        }
        clock.idle()
        assertEquals(listOf("Office"), sent)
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
        val switched = listOf(studio.copy(keyboard = false), office.copy(keyboard = true))
        assertTrue(ready.matches(switched))
        assertFalse(ready.matches(listOf(office)))
        assertFalse(ready.matches(listOf(office, studio.copy(tailscale = "100.72.1.1:42158"))))
        var afterMiss: ReadyComputers.State? = null
        val job = scope.launch {
            val text = ready.route(switched) { route, _ ->
                sent += route.computer.name
                if (route.computer == office) {
                    assertTrue(route.timeout < Laptop.DIRECT_MS)
                    null
                } else "ok"
            }
            assertEquals("ok", text)
            afterMiss = ready.state(office.id)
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
        assertEquals("verify a missed dial before marking it offline", ReadyComputers.State.CHECKING, afterMiss)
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

    @Test fun shortDialUsesFirstReplyButOnlyFullCheckChangesCurrent() {
        val third = pc("Attic", false)
        val saved = listOf(studio, third, office)
        val computers = ReadyComputers(saved) {}
        val full = CompletableDeferred<KeyboardPath?>()
        var studioChecks = 0
        scope.launch {
            computers.refresh {
                if (it == third) delay(50)
                if (it == studio && studioChecks++ > 0) full.await() else path(it)
            }
        }
        clock.idleFor(Duration.ofMillis(50))
        val tried = mutableListOf<String>()
        scope.launch {
            computers.route(saved) { route, _ ->
                tried += route.computer.name
                if (route.computer == studio) { delay(route.timeout); null } else "ok"
            }
        }
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals("retry the first verified alternative", listOf("Studio", "Office"), tried)
        assertNull("a short dial alone cannot replace Studio", computers.replacement())
        assertEquals("start a full check", 2, studioChecks)
        full.complete(null)
        clock.idle()
        assertEquals("save the same verified alternative", office.id, computers.replacement())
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

    @Test fun configuredKeyboardStartsChecksFromVisibleAppWithoutSettingsOrPermissionPrompt() {
        val owner = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = owner.get()
        Pairing(activity).add(studio)
        val home = ReflectionHelpers.getField<LibraryScreen>(activity, "home")
        val connect: suspend (List<PairedLaptop>, (PairedLaptop) -> Unit) -> LibraryControl = { _, _ -> awaitCancellation() }
        ReflectionHelpers.setField(home, "connect", connect)
        shadowOf(activity.application).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val input = shadowOf(activity.getSystemService(InputMethodManager::class.java))
        input.setEnabledInputMethodInfoList(listOf(InputMethodInfo(activity.packageName, "DictationKeyboard", "Voice", null)))
        owner.start().resume().visible()
        val ui = shadowOf(activity)
        assertEquals("start checks automatically", ReadyService::class.java.name, ui.nextStartedService?.component?.className)
        assertNull(ui.lastRequestedPermission)
        owner.pause().stop().destroy()
    }

    @Test fun firstReadyReplacementSticksWithoutMovingHomeOrOverridingManualSelection() {
        val owner = Robolectric.buildService(ReadyService::class.java).create()
        val service = owner.get()
        val pairing = Pairing(service)
        val third = pc("Attic", false)
        for (pc in listOf(studio, office, third)) pairing.add(pc)
        var online = setOf(office.id, third.id)
        val prepare: suspend (Context, ReadyComputers) -> Unit = { _, computers ->
            computers.refresh { pc ->
                delay(when (pc.id) { studio.id -> 300L; office.id -> 50L; else -> 100L })
                if (pc.id in online) path(pc) else null
            }
        }
        ReflectionHelpers.setField(service, "prepare", prepare)
        fun current() = Pairing(service).laptops().single { it.keyboard }
        service.onStartCommand(Intent(), 0, 1)
        try {
            clock.idleFor(Duration.ofMillis(200))
            assertEquals("pending is not disconnected", studio.id, current().id)
            clock.idleFor(Duration.ofMillis(100))
            assertEquals("remember first verified reply before a tap", office.id, current().id)
            assertEquals("leave Home on Studio", studio.id, pairing.laptops().single { it.selected }.id)
            assertEquals(listOf("Office", "Attic", "Studio"), ReadyService.choices.value.map { it.laptop.name })
            assertEquals(ReadyComputers.State.DISCONNECTED, ReadyService.choices.value.last().state)
            online = online + studio.id
            clock.idleFor(Duration.ofSeconds(31))
            assertEquals("no bounce on return", office.id, current().id)
            pairing.rename(office.id, "Desk")
            assertEquals("Desk", current().label)
            pairing.select(third.id)
            clock.idleFor(Duration.ofSeconds(31))
            assertEquals("keep a manual choice", third.id, current().id)
            pairing.select(office.id)
            online = setOf(office.id)
            clock.idleFor(Duration.ofSeconds(31))
            online = online + third.id
            pairing.select(third.id)
            clock.idleFor(Duration.ofMillis(120))
            assertEquals("verify a manual choice without its previous failure", ReadyComputers.State.READY,
                ReadyService.current!!.state(third.id))
            online = emptySet()
            clock.idleFor(Duration.ofSeconds(31))
            assertEquals(R.string.none_ready, ReadyService.status.value)
            online = setOf(studio.id, office.id)
            clock.idleFor(Duration.ofSeconds(31))
            assertEquals("return from all offline", office.id, current().id)
        } finally {
            owner.destroy()
            clock.idle()
        }
    }

    @Test fun lateFailuresCannotUndoAnExplicitChoice() {
        val pending = CompletableDeferred<KeyboardPath?>()
        var officeChecks = 0
        scope.launch {
            ready.refresh {
                if (it.id == office.id && officeChecks++ == 0) pending.await() else path(it)
            }
        }
        clock.idle()
        ready.changed(listOf(office.copy(keyboard = true), studio.copy(keyboard = false)))
        pending.complete(null)
        clock.idle()
        assertEquals("discard the old check and verify again", ReadyComputers.State.READY, ready.state(office.id))
        assertNull(ready.replacement())
    }

    @Test fun openingTheKeyboardRechecksAnOldFailure() {
        var path: KeyboardPath? = null
        var checks = 0
        scope.launch { ready.refresh { checks++; delay(100); path } }
        clock.idleFor(Duration.ofMillis(100))
        assertEquals(ReadyComputers.State.DISCONNECTED, ready.state(studio.id))
        path = path(studio)
        ready.recheck()
        var text: String? = null
        scope.launch { text = ready.route(paired) { _, _ -> "ok" } }
        clock.idleFor(Duration.ofMillis(100))
        assertEquals("the tap waits for the new check", "ok", text)
        ready.recheck()
        clock.idleFor(Duration.ofMillis(100))
        assertEquals("a ready computer needs no new check", 4, checks)
    }

    @Test fun selectingTheSameComputerAgainRechecksItsOldFailure() {
        val owner = Robolectric.buildService(ReadyService::class.java).create()
        val service = owner.get()
        val pairing = Pairing(service)
        pairing.add(studio)
        pairing.add(office)
        val other = CompletableDeferred<KeyboardPath?>()
        val stale = CompletableDeferred<KeyboardPath?>()
        var checks = 0
        val prepare: suspend (Context, ReadyComputers) -> Unit = { _, computers ->
            computers.refresh { pc ->
                if (pc.id == office.id) other.await()
                else when (++checks) {
                    1 -> null
                    2 -> stale.await()
                    else -> path(pc)
                }
            }
        }
        ReflectionHelpers.setField(service, "prepare", prepare)
        service.onStartCommand(Intent(), 0, 1)
        try {
            clock.idle()
            pairing.select(studio.id)
            clock.idle()
            assertEquals("retry the same computer now", 2, checks)
            pairing.select(studio.id)
            other.complete(path(office))
            stale.complete(null)
            clock.idle()
            assertEquals("ignore a check older than the last tap", studio.id, pairing.laptops().single { it.keyboard }.id)
            assertEquals(ReadyComputers.State.READY, ReadyService.current!!.state(studio.id))
        } finally {
            owner.destroy()
            clock.idle()
        }
    }
}
