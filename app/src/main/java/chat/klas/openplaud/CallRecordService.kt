package chat.klas.openplaud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import chat.klas.openplaud.pen.PenBle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Foreground service: holds the pen connected (so it never sleeps), records on any
 * active call (OFFHOOK = outgoing placed OR incoming answered), stops + syncs on hangup.
 */
class CallRecordService : Service() {

    companion object {
        const val CHANNEL = "openplaud_calls"
        const val ACTION_SYNC = "chat.klas.openplaud.SYNC"
        @Volatile var running = false
        @Volatile var syncing = false
        fun start(ctx: Context) {
            val i = Intent(ctx, CallRecordService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, CallRecordService::class.java)) }
        fun syncNow(ctx: Context) { ctx.startService(Intent(ctx, CallRecordService::class.java).setAction(ACTION_SYNC)) }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Mutex()
    private var ble: PenBle? = null
    private var api: Api? = null
    private val logBuf = ArrayDeque<String>()
    private var recording = false
    private var lastState = TelephonyManager.CALL_STATE_IDLE

    private var telephony: TelephonyManager? = null
    private var callback: TelephonyCallback? = null
    @Suppress("DEPRECATION")
    private var legacyListener: android.telephony.PhoneStateListener? = null

    private fun log(s: String) {
        synchronized(logBuf) { logBuf.addLast(s); while (logBuf.size > 200) logBuf.removeFirst() }
        note(s)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        createChannel()
        startForeground(1, buildNotification("Sleduji hovory…"))
        val p = getSharedPreferences("openplaud", Context.MODE_PRIVATE)
        val url = p.getString("url", "") ?: ""; val token = p.getString("token", "") ?: ""
        api = Api(url, token)
        ble = PenBle(this) { log(it) }
        scope.launch { ensureConnected() }
        startWatchdog()
        registerCallListener()
    }

    /** Keep the BLE link alive: if the device drops off (out of range, sleep), quietly
     *  reconnect so the next call is captured. Runs while not actively recording. */
    private fun startWatchdog() = scope.launch {
        while (true) {
            kotlinx.coroutines.delay(30_000)
            if (!recording && ble?.isConnected != true) {
                runCatching { ensureConnected() }
            }
        }
    }

    // If the user swipes the app away, keep the recorder service alive by re-requesting start.
    override fun onTaskRemoved(rootIntent: Intent?) {
        runCatching { start(applicationContext) }
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SYNC && !recording) scope.launch {
            note("Synchronizuji…"); syncAfterCall(); note("Sleduji hovory…")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        unregisterCallListener()
        runCatching { ble?.close() }
        super.onDestroy()
    }

    // ---- connection keepalive ----
    private suspend fun ensureConnected(): Boolean = lock.withLock {
        val b = ble ?: return false
        if (b.isConnected) return true
        return try { b.connect(); true } catch (e: Exception) { log("připojení selhalo: ${e.message}"); false }
    }

    // ---- call state ----
    private fun onCallState(state: Int) {
        if (state == lastState) return
        val prev = lastState; lastState = state
        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> if (!recording) scope.launch {
                if (ensureConnected()) { runCatching { ble?.startRecording() }; recording = true; note("Nahrávám hovor 🔴") }
            }
            TelephonyManager.CALL_STATE_IDLE -> if (recording && prev == TelephonyManager.CALL_STATE_OFFHOOK) scope.launch {
                recording = false
                runCatching { ble?.stopRecording() }
                note("Hovor uložen, synchronizuji…")
                syncAfterCall()
                note("Sleduji hovory…")
            }
            else -> {}
        }
    }

    private suspend fun syncAfterCall() {
        val b = ble ?: return; val a = api ?: return
        if (!ensureConnected()) return
        kotlinx.coroutines.delay(1500)   // let the pen finalize the file
        try {
            for (e in b.list()) {
                if (e.size <= 0) continue
                val mp3 = b.download(e.timestamp, e.size) {}
                if (a.uploadRecording("Call-${e.timestamp}.mp3", mp3)) runCatching { b.delete(e.timestamp) }
            }
        } catch (e: Exception) { log("sync po hovoru: ${e.message}") }
    }

    // ---- telephony listener (modern + legacy) ----
    private fun registerCallListener() {
        telephony = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) = onCallState(state)
            }
            callback = cb
            runCatching { telephony?.registerTelephonyCallback(mainExecutor, cb) }
        } else {
            @Suppress("DEPRECATION")
            val l = object : android.telephony.PhoneStateListener() {
                override fun onCallStateChanged(state: Int, phoneNumber: String?) = onCallState(state)
            }
            legacyListener = l
            @Suppress("DEPRECATION")
            runCatching { telephony?.listen(l, android.telephony.PhoneStateListener.LISTEN_CALL_STATE) }
        }
    }

    private fun unregisterCallListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) callback?.let { runCatching { telephony?.unregisterTelephonyCallback(it) } }
        else legacyListener?.let { @Suppress("DEPRECATION") runCatching { telephony?.listen(it, android.telephony.PhoneStateListener.LISTEN_NONE) } }
    }

    // ---- notification ----
    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "Vokta – hovory", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }
    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Vokta")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    private fun note(text: String) {
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(1, buildNotification(text))
        }
    }
}
