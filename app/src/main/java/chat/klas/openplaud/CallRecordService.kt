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
        const val ALERT_CHANNEL = "openplaud_alerts"
        const val ACTION_SYNC = "chat.klas.openplaud.SYNC"
        const val ACTION_REC_TOGGLE = "chat.klas.openplaud.REC_TOGGLE"
        const val ACTION_POLL_STATUS = "chat.klas.openplaud.POLL_STATUS"
        const val ACTION_CALIB = "chat.klas.openplaud.CALIB"
        // Live state observed by the UI dashboard.
        @Volatile var running = false
        @Volatile var syncing = false
        @Volatile var connected = false
        @Volatile var battery = -1          // -1 = unknown
        @Volatile var deviceMode = -1       // raw switch/mode byte from 0x0f status
        @Volatile var statusRaw = ""        // full 0x0f payload hex (for mode calibration)
        @Volatile var manualRecording = false
        @Volatile var manualStartEpoch = 0L
        @Volatile var lastSyncEpoch = 0L
        fun start(ctx: Context) {
            val i = Intent(ctx, CallRecordService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, CallRecordService::class.java)) }
        fun syncNow(ctx: Context) { ctx.startService(Intent(ctx, CallRecordService::class.java).setAction(ACTION_SYNC)) }
        fun toggleRecord(ctx: Context) { ctx.startService(Intent(ctx, CallRecordService::class.java).setAction(ACTION_REC_TOGGLE)) }
        fun refreshStatus(ctx: Context) { ctx.startService(Intent(ctx, CallRecordService::class.java).setAction(ACTION_POLL_STATUS)) }
        fun calibrate(ctx: Context, label: String) { ctx.startService(Intent(ctx, CallRecordService::class.java).setAction(ACTION_CALIB).putExtra("label", label)) }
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

    // BLE frame/diagnostic log — kept in a ring buffer only. The foreground
    // notification is updated separately via note() on real state changes, so
    // frequent status polling doesn't make it flicker.
    private fun log(s: String) {
        synchronized(logBuf) { logBuf.addLast(s); while (logBuf.size > 200) logBuf.removeFirst() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        createChannel()
        startForeground(1, buildNotification("Sleduji hovory…"))
        val p = getSharedPreferences("openplaud", Context.MODE_PRIVATE)
        val url = p.getString("url", "") ?: ""; val token = p.getString("token", "") ?: ""
        deviceMode = p.getInt("last_mode", -1)   // show last-known switch mode until re-read
        api = Api(url, token)
        ble = PenBle(this) { log(it) }
        scope.launch { if (ensureConnected()) runCatching { pollStatus() } }
        startWatchdog()
        registerCallListener()
    }

    /** Keep the BLE link alive and refresh device status (connection, battery). Runs
     *  while not actively recording so it never contends with an in-progress transfer. */
    private fun startWatchdog() = scope.launch {
        while (true) {
            kotlinx.coroutines.delay(30_000)
            if (recording || syncing) continue
            if (ble?.isConnected != true) runCatching { ensureConnected() }
            connected = ble?.isConnected == true
            if (connected && !syncing) runCatching { pollStatus() }
        }
    }

    private var lowBattWarned = false
    private suspend fun pollStatus() {
        val s = ble?.status() ?: return
        statusRaw = s.raw.joinToString("") { "%02x".format(it) }
        // The device reports 0 for the switch until it's first moved after power-on;
        // only accept a real value (1/2) and remember it so we never revert to unknown.
        if (s.mode == 1 || s.mode == 2) {
            deviceMode = s.mode
            getSharedPreferences("openplaud", Context.MODE_PRIVATE).edit().putInt("last_mode", s.mode).apply()
        }
        if (s.battery in 0..100) {
            battery = s.battery
            if (s.battery in 1..20 && !lowBattWarned) {
                lowBattWarned = true
                alert("Slabá baterie diktafonu", "Zbývá $battery % — nabij zařízení, ať v noci nezhasne.")
            } else if (s.battery > 30) lowBattWarned = false
        }
    }

    // If the user swipes the app away, keep the recorder service alive by re-requesting start.
    override fun onTaskRemoved(rootIntent: Intent?) {
        runCatching { start(applicationContext) }
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SYNC -> if (!recording) scope.launch {
                note("Synchronizuji…"); syncAfterCall(); note("Sleduji hovory…")
            }
            ACTION_REC_TOGGLE -> scope.launch { toggleManualRecord() }
            ACTION_POLL_STATUS -> if (!recording && !syncing) scope.launch { if (!syncing && ensureConnected()) runCatching { pollStatus() } }
            ACTION_CALIB -> if (!recording) {
                val label = intent.getStringExtra("label") ?: "?"
                scope.launch {
                    if (ensureConnected()) {
                        runCatching { pollStatus() }
                        api?.uploadCalib("switch=$label raw=$statusRaw battery=$battery modeByte=$deviceMode")
                        note("Kalibrace odeslána: $label")
                    } else note("Zařízení není připojeno")
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false; connected = false; manualRecording = false
        unregisterCallListener()
        runCatching { ble?.close() }
        super.onDestroy()
    }

    /** Manual meeting recording: same start/stop commands as call auto-record, driven
     *  from the app instead of a phone call. Room-vs-call audio depends on the slide switch. */
    private suspend fun toggleManualRecord() {
        if (manualRecording) {
            manualRecording = false; recording = false
            runCatching { ble?.stopRecording() }
            note("Nahrávka uložena, synchronizuji…")
            syncAfterCall()
            note("Sleduji hovory…")
        } else {
            if (recording) return                       // a call is already recording
            if (!ensureConnected()) { note("Zařízení není připojeno"); return }
            runCatching { ble?.startRecording() }
            manualStartEpoch = System.currentTimeMillis(); manualRecording = true; recording = true
            note("Nahrávám schůzku 🔴")
        }
    }

    // ---- connection keepalive ----
    private suspend fun ensureConnected(): Boolean = lock.withLock {
        val b = ble ?: return false
        if (b.isConnected) { connected = true; return true }
        return try { b.connect(); connected = true; true }
        catch (e: Exception) { connected = false; log("připojení selhalo: ${e.message}"); false }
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
        syncing = true   // set first so status polling backs off for the whole sync
        var uploaded = 0
        try {
            if (!ensureConnected()) return
            kotlinx.coroutines.delay(1500)   // let the pen finalize the file
            for (e in b.list()) {
                if (e.size <= 0) continue
                val mp3 = b.download(e.timestamp, e.size) {}
                if (a.uploadRecording("Call-${e.timestamp}.mp3", mp3)) { uploaded++; runCatching { b.delete(e.timestamp) } }
            }
        } catch (e: Exception) { log("sync po hovoru: ${e.message}") }
        finally { syncing = false }
        if (uploaded > 0) { lastSyncEpoch = System.currentTimeMillis(); scope.launch { notifyLatestSummary() } }
    }

    /** After a synced recording is transcribed server-side, push its summary as a notification. */
    private suspend fun notifyLatestSummary() {
        val a = api ?: return
        kotlinx.coroutines.delay(20_000)   // give the GPU pipeline time to transcribe
        val rec = runCatching { a.listRecordings().firstOrNull() }.getOrNull() ?: return
        val note = runCatching { a.makeNote(rec.id, rec.template ?: "call") }.getOrNull() ?: return
        if (note.tldr.isNotBlank()) alert("Hovor přepsán", note.tldr)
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
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Vokta – hovory", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "Vokta – upozornění", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private var alertId = 100
    /** A dismissible heads-up alert (low battery, call summary) on a separate channel. */
    private fun alert(title: String, text: String) {
        runCatching {
            val n = NotificationCompat.Builder(this, ALERT_CHANNEL)
                .setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setAutoCancel(true).build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(alertId++, n)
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
