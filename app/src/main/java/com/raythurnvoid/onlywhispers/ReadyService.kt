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

/** Started only from Keyboard setup. No recording, saved switch or automatic restart. */
class ReadyService : Service() {
    private val scope = MainScope()
    private val prepare: suspend (Context, ReadyComputers) -> Unit = Laptop.Companion::prepare
    private val network by lazy { getSystemService(ConnectivityManager::class.java) }
    private val saved by lazy { getSharedPreferences("pairing", MODE_PRIVATE) }
    private var checking: Job? = null
    private var ready: ReadyComputers? = null
    private var link: Pair<Network, LinkProperties?>? = null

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
            stopSelf()
        } else if (running == null) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.ready_title),
                NotificationManager.IMPORTANCE_LOW))
            val stop = Intent(this, ReadyService::class.java).setAction("stop")
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.laptop)
                .setContentTitle(getString(R.string.ready_title))
                .setContentText(getString(R.string.ready_notice))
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
        if (awake && allowed && active != null && link == active && ready?.matches(laptops) == true) return
        ready?.invalidate()
        checking?.cancel()
        ready = null
        link = active
        if (!allowed) return stopSelf()
        if (!awake || active == null) {
            status.value = if (awake) R.string.ready_offline else R.string.ready_paused
            return
        }
        status.value = R.string.checking
        val next = ReadyComputers(laptops) { status.value = it }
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

    override fun onDestroy() {
        if (running === this) {
            running = null
            saved.unregisterOnSharedPreferenceChangeListener(pairing)
            network.unregisterNetworkCallback(changes)
            unregisterReceiver(screen)
            ready?.invalidate()
            scope.cancel()
            status.value = 0
        }
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "keyboard"
        private var running: ReadyService? = null
        val status = MutableStateFlow(0)
        val current get() = running?.ready

        fun computers(laptops: List<PairedLaptop>): ReadyComputers? {
            val service = running ?: return null
            service.refresh(laptops)
            return service.ready
        }
    }
}
