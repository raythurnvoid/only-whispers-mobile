package com.raythurnvoid.onlywhispers

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Handler
import android.os.PowerManager
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Started by the visible app or by a keyboard. No recording or automatic restart. */
class ReadyService : Service() {
    private val scope = MainScope()
    private val prepare: suspend (Context, ReadyComputers) -> Unit = Laptop.Companion::prepare
    private val connect: suspend (Context, Pairing, PairedLaptop) -> LibraryControl = { context, pairing, laptop ->
        Library.connect(context, pairing, listOf(laptop))
    }
    private val network by lazy { getSystemService(ConnectivityManager::class.java) }
    private val saved by lazy { getSharedPreferences("pairing", MODE_PRIVATE) }
    private var checking: Job? = null
    private var ready: ReadyComputers? = null
    private var link: Pair<Network, LinkProperties?>? = null
    private var online = emptyList<PairedLaptop>()

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }
    private val changes = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) =
            refresh(active = network to properties)
        override fun onLost(network: Network) {
            if (link?.first == network) refresh(active = null)
        }
    }
    private val pairing = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "laptops") refresh()
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop" || !Microphone.real) {
            if (intent?.action == "stop") state(this).edit().putBoolean(STOPPED, true).apply()
            stopSelf()
        } else if (running == null) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.ready_title),
                NotificationManager.IMPORTANCE_LOW))
            val stop = Intent(this, ReadyService::class.java).setAction("stop")
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.laptop)
                .setContentTitle(getString(R.string.ready_title))
                .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, getString(R.string.stop),
                    PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE)).build())
                .build()
            try {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } catch (_: RuntimeException) {
                failed()
                return START_NOT_STICKY
            }
            running = this
            registerReceiver(screen, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            })
            network.registerDefaultNetworkCallback(changes, Handler(mainLooper))
            saved.registerOnSharedPreferenceChangeListener(pairing)
            refresh()
        }
        return START_NOT_STICKY
    }

    private fun failed() {
        status.value = R.string.ready_failed
        Toast.makeText(this, R.string.ready_failed, Toast.LENGTH_LONG).show()
        stopSelf()
    }

    private fun refresh(
        laptops: List<PairedLaptop> = Pairing(this).laptops(),
        active: Pair<Network, LinkProperties?>? = network.activeNetwork?.let { it to network.getLinkProperties(it) },
    ) {
        if (running !== this) return
        val awake = getSystemService(PowerManager::class.java).isInteractive &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val allowed = laptops.isNotEmpty() && localNetworkAllowed()
        if (awake && allowed && active != null && link == active && ready?.matches(laptops) == true) {
            ready?.changed(laptops)
            return
        }
        ready?.invalidate()
        checking?.cancel()
        ready = null
        choices.value = emptyList()
        online = emptyList()
        link = active
        if (!allowed) return stopSelf()
        if (!awake || active == null) {
            status.value = if (awake) R.string.ready_offline else R.string.ready_paused
            return
        }
        status.value = R.string.checking
        val next = ReadyComputers(laptops) { state ->
            if (ready !== this) return@ReadyComputers
            status.value = state
            choices.value = laptopsForMenu()
            val before = online.map { it.id }
            online = this.laptops.filter { state(it.id) == ReadyComputers.State.READY }
            sendWords(online.filter { it.id !in before })
            val id = replacement()
            if (id != null && !Pairing(this@ReadyService).select(id, automatic = true)) {
                Toast.makeText(this@ReadyService, R.string.choice_failed, Toast.LENGTH_SHORT).show()
            }
        }
        ready = next
        checking = scope.launch {
            try {
                prepare(this@ReadyService, next)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failed()
            }
        }
    }

    private fun sendWords(laptops: List<PairedLaptop>) {
        val pairing = Pairing(this)
        for (laptop in laptops) scope.launch { WaitingWords.send(pairing, laptop) { connect(this@ReadyService, pairing, it) } }
    }

    override fun onDestroy() {
        if (running === this) {
            running = null
            saved.unregisterOnSharedPreferenceChangeListener(pairing)
            network.unregisterNetworkCallback(changes)
            unregisterReceiver(screen)
            ready?.invalidate()
            scope.cancel()
            choices.value = emptyList()
            status.value = 0
        }
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "keyboard"
        private const val STOPPED = "stopped"
        private var running: ReadyService? = null
        val status = MutableStateFlow(0)
        val choices = MutableStateFlow<List<ComputerChoice>>(emptyList())
        val current get() = running?.ready

        fun start(context: Context): Boolean {
            if (running != null || !Microphone.real || !context.localNetworkAllowed()) return false
            state(context).edit().putBoolean(STOPPED, false).apply()
            status.value = 0
            return try {
                context.startForegroundService(Intent(context, ReadyService::class.java))
                true
            } catch (_: RuntimeException) {
                Toast.makeText(context, R.string.ready_failed, Toast.LENGTH_LONG).show()
                false
            }
        }

        /** maranza-type opened. Unlike a tap on the microphone, this must not undo a Stop in the notification. */
        fun prepare(context: Context) {
            current?.recheck()
            if (!state(context).getBoolean(STOPPED, false) && Pairing(context).laptops().isNotEmpty()) start(context)
        }

        /** maranza-type added a word. This can be the first call after the app was closed. */
        fun sendWords(context: Context) {
            prepare(context)
            running?.run { sendWords(online) }
        }

        private fun state(context: Context) = context.getSharedPreferences("ready", MODE_PRIVATE)

        fun computers(laptops: List<PairedLaptop>): ReadyComputers? {
            val service = running ?: return null
            service.refresh(laptops)
            return service.ready
        }
    }
}
