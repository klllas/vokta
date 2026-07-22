@file:Suppress("DEPRECATION", "MissingPermission")

package chat.klas.openplaud.pen

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * Talks the LA518 BLE protocol. Connects to the already-bonded pen, enables the
 * control + data notifications, and exposes suspend calls for list/download/delete.
 * All GATT ops are serialized (Android allows one at a time).
 */
class PenBle(private val ctx: Context, val log: (String) -> Unit) {

    class PenException(msg: String) : Exception(msg)

    private var gatt: BluetoothGatt? = null
    private var cmdChar: BluetoothGattCharacteristic? = null
    // When true, a dropped link is re-established by the Bluetooth stack itself
    // (gatt.connect() = system-managed background reconnect) so the device stays
    // connected — and therefore awake — even while the phone is in Doze overnight.
    @Volatile private var keepAlive = false
    // True only after a full connect() (services + notifications + handshake). A
    // background auto-reconnect keeps the link up (device awake) but leaves this
    // false, so the next op does a clean full re-init instead of trusting a bare link.
    @Volatile private var ready = false

    private val opLock = Mutex()
    private var pendingOp: CompletableDeferred<Unit>? = null   // generic GATT-op completion
    private val control = Channel<ByteArray>(Channel.UNLIMITED) // f0f2 responses
    private val data = Channel<ByteArray>(Channel.UNLIMITED)    // f0f4 file chunks

    private fun looksLikePen(name: String?): Boolean {
        val n = name ?: return false
        return n.startsWith("AIDVR", true) || n.contains("518", true) ||
            n.startsWith("LA518", true) || n.startsWith("DVR", true)
    }

    /** Look through already-bonded devices; log them all for diagnostics. */
    private fun findBonded(): BluetoothDevice? {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
        val bonded = adapter.bondedDevices
        log("spárovaná zařízení: " + (bonded.joinToString { it.name ?: "?" }.ifEmpty { "žádná" }))
        return bonded.firstOrNull { looksLikePen(it.name) }
    }

    /** BLE scan by service UUID (works even if the pen isn't classic-paired). */
    private suspend fun scanForPen(timeout: Long = 12_000): BluetoothDevice? {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
        val scanner = adapter.bluetoothLeScanner ?: return null
        val found = CompletableDeferred<BluetoothDevice?>()
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) {
                val dev = result.device
                if (looksLikePen(dev.name) ||
                    result.scanRecord?.serviceUuids?.any { it.uuid == Protocol.SERVICE } == true) {
                    if (!found.isCompleted) { log("nalezeno zařízení skenem: ${dev.name ?: dev.address}"); found.complete(dev) }
                }
            }
            override fun onScanFailed(errorCode: Int) { if (!found.isCompleted) { log("sken selhal ($errorCode)"); found.complete(null) } }
        }
        log("skenuji Bluetooth…")
        // filter by our service; some pens don't advertise it, so also accept name matches above
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Protocol.SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, cb)  // no filter → catch name matches too
        return try { withTimeout(timeout) { found.await() } }
        catch (e: TimeoutCancellationException) { null }
        finally { runCatching { scanner.stopScan(cb) } }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("připojeno, hledám služby…"); g.requestMtu(517)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                cmdChar = null; ready = false
                complete()
                if (keepAlive) {
                    // System-managed reconnect: fires whenever the device is back in
                    // range, without the app needing to run (works through Doze).
                    log("odpojeno (status $status) — obnovuji spojení na pozadí")
                    runCatching { g.connect() }
                } else {
                    log("odpojeno (status $status)")
                }
            }
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            log("MTU=$mtu"); g.discoverServices()
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(Protocol.SERVICE)
            if (svc == null) { log("CHYBA: služba f0f0 nenalezena. Nalezené: " +
                g.services.joinToString { it.uuid.toString().substring(4, 8) }); complete(); return }
            cmdChar = svc.getCharacteristic(Protocol.CHAR_CMD)
            complete()
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = complete()
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = complete()
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value ?: return
            when (c.uuid) {
                Protocol.CHAR_RESP -> { log("← ${v.hex()}"); control.trySend(v.copyOf()) }
                Protocol.CHAR_DATA -> data.trySend(v.copyOf())
                else -> log("← (${c.uuid.toString().substring(4, 8)}) ${v.hex()}")
            }
        }
    }

    private fun complete() { pendingOp?.complete(Unit); pendingOp = null }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private suspend fun gattOp(timeout: Long = 10_000, block: () -> Boolean) {
        val d = CompletableDeferred<Unit>()
        pendingOp = d
        if (!block()) { pendingOp = null; throw PenException("GATT op se nepodařilo spustit") }
        try { withTimeout(timeout) { d.await() } }
        catch (e: TimeoutCancellationException) { pendingOp = null; throw PenException("časový limit GATT operace") }
    }

    suspend fun connect() = opLock.withLock {
        val dev = findBonded() ?: scanForPen()
            ?: throw PenException("Zařízení nenalezeno. Zapni ho a drž blízko telefonu.")
        log("připojuji k ${dev.name ?: dev.address}…")
        // drain any stale notifications
        while (control.tryReceive().isSuccess) {}
        while (data.tryReceive().isSuccess) {}
        ready = false
        runCatching { gatt?.close() }   // release any stale/background-reconnected gatt
        keepAlive = true   // maintain the link from now on; drops auto-reconnect
        gattOp(15_000) { gatt = dev.connectGatt(ctx, false, callback); gatt != null }
        val g = gatt ?: throw PenException("připojení selhalo")
        val svc = g.getService(Protocol.SERVICE) ?: throw PenException("služba nenalezena")
        // Enable notifications on EVERY notifiable characteristic (app enables f0f2/f0f3/f0f4)
        for (ch in svc.characteristics) {
            val cccd = ch.getDescriptor(Protocol.CCCD) ?: continue
            g.setCharacteristicNotification(ch, true)
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            runCatching { gattOp { g.writeDescriptor(cccd) } }
        }
        // Replicate the app's connect init sequence (best-effort)
        command(Protocol.OP_HANDSHAKE)                       // 0x02
        command(Protocol.OP_SET_ID, Protocol.ID_HANDSHAKE)   // 0x03 ID token
        runCatching { command(Protocol.OP_SERIAL) }          // 0x01
        runCatching { command(Protocol.OP_DETAIL) }          // 0x05
        runCatching { command(0x18) }
        runCatching { command(0x17) }
        ready = true
        log("handshake OK")
    }

    /** Start recording on the pen (0x06). Pen creates a file + streams audio on f0f3.
     *  Requires connect() first. */
    suspend fun startRecording() {
        writeCmd(Protocol.OP_REC_START)
        log("nahrávání spuštěno")
    }

    /** Stop + save the current recording (0x07). File lands on the pen's flash. */
    suspend fun stopRecording() {
        writeCmd(Protocol.OP_REC_STOP)
        log("nahrávání zastaveno a uloženo")
    }

    val isConnected: Boolean get() = gatt != null && cmdChar != null && ready

    /** Debug console: send an arbitrary op + payload; responses log via '←' automatically. */
    suspend fun rawSend(op: Int, payload: ByteArray = ByteArray(0)) {
        writeCmd(op, payload)
        kotlinx.coroutines.delay(400)   // let any response notification arrive + log
    }

    private suspend fun enableNotify(uuid: java.util.UUID) {
        val g = gatt ?: throw PenException("není připojeno")
        val ch = g.getService(Protocol.SERVICE).getCharacteristic(uuid) ?: throw PenException("char $uuid chybí")
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(Protocol.CCCD) ?: throw PenException("CCCD chybí u $uuid")
        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        gattOp { g.writeDescriptor(cccd) }
    }

    /** Write a command frame. App uses Write-Command (no response) — match it.
     *  No-response writes don't reliably fire onCharacteristicWrite, so we don't
     *  hang on it: submit, wait briefly for the callback if it comes, then settle. */
    private suspend fun writeCmd(op: Int, payload: ByteArray = ByteArray(0)) {
        val g = gatt ?: throw PenException("není připojeno")
        val ch = cmdChar ?: throw PenException("cmd char chybí")
        val frame = Protocol.frame(op, payload)
        log("→ ${frame.hex()}")
        val d = CompletableDeferred<Unit>()
        pendingOp = d
        ch.value = frame
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        if (!g.writeCharacteristic(ch)) { pendingOp = null; throw PenException("zápis se nepodařil (fronta plná?)") }
        kotlinx.coroutines.withTimeoutOrNull(1500) { d.await() }   // don't hang if no callback
        pendingOp = null
        kotlinx.coroutines.delay(35)   // settle between writes so nothing batches
    }

    /** Write a command frame; await the matching-op control response (short timeout, tolerant). */
    suspend fun command(op: Int, payload: ByteArray = ByteArray(0), timeout: Long = 4_000): Protocol.Resp {
        writeCmd(op, payload)
        return withTimeout(timeout) {
            while (true) {
                val r = Protocol.parse(control.receive()) ?: continue
                if (r.op == op) return@withTimeout r
            }
            @Suppress("UNREACHABLE_CODE") throw PenException("nedosažitelné")
        }
    }

    /** Poll device status (0x0f) → battery %, mode. Null if unavailable. */
    suspend fun status(): Protocol.Status? = opLock.withLock {
        val r = runCatching { command(Protocol.OP_STATUS) }.getOrNull() ?: return@withLock null
        Protocol.parseStatus(r)?.also {
            log("status: batt=${it.battery}% mode=${it.mode} raw=${it.raw.joinToString("") { b -> "%02x".format(b) }}")
        }
    }

    /** List all recordings (loop 0x0a until end marker). */
    suspend fun list(): List<Protocol.Entry> = opLock.withLock {
        val out = ArrayList<Protocol.Entry>()
        val g = gatt ?: throw PenException("není připojeno")
        val ch = cmdChar!!
        val frame = Protocol.frame(Protocol.OP_LIST)
        gattOp { ch.value = frame; g.writeCharacteristic(ch) }
        withTimeout(20_000) {
            while (true) {
                val r = Protocol.parse(control.receive()) ?: continue
                if (r.op != Protocol.OP_LIST) continue
                if (Protocol.isListEnd(r)) break
                val e = Protocol.parseListEntry(r)
                if (e != null) { out.add(e); log("• ${e.timestamp} ${e.size}B (raw ${r.payload.hex()})") }
                else log("? list entry nerozpoznán: 0a ${r.payload.hex()}")
                writeCmd(Protocol.OP_LIST)   // ask for next entry
            }
        }
        log("nalezeno ${out.size} nahrávek")
        out
    }

    /** Download one recording; returns the raw MP3 bytes.
     *  The pen streams f0f4 chunks immediately after 0x0b select — there is NO
     *  select-response, so we fire the select and collect chunks by known size. */
    suspend fun download(ts: String, size: Int, onProgress: (Int) -> Unit): ByteArray = opLock.withLock {
        while (data.tryReceive().isSuccess) {}
        writeCmd(Protocol.OP_SELECT, Protocol.selectPayload(ts))   // 18-byte padded ts; pen streams f0f4
        val buf = java.io.ByteArrayOutputStream(size)
        try {
            withTimeout(180_000) {
                while (buf.size() < size) {
                    // per-chunk timeout: if the stream stalls, fail fast instead of hanging
                    val chunk = withTimeout(12_000) { data.receive() }
                    buf.write(chunk)
                    onProgress(minOf(buf.size(), size))
                }
            }
        } catch (e: TimeoutCancellationException) {
            if (buf.size() == 0) throw PenException("zařízení neposlalo žádná data (0/${size} B)")
            log("přenos se zastavil na ${buf.size()}/${size} B — ukládám co přišlo")
        }
        val bytes = buf.toByteArray()
        log("staženo ${bytes.size}/${size} B ($ts)")
        bytes.copyOf(minOf(bytes.size, size))
    }

    /** Permanently delete a recording (recycle-bin step then purge). */
    suspend fun delete(ts: String) = opLock.withLock {
        command(Protocol.OP_RECYCLE)
        val r = command(Protocol.OP_DELETE, Protocol.tsPayload(ts))
        if (!Protocol.isDeleteOk(r)) throw PenException("smazání selhalo ($ts)")
        log("smazáno ze zařízení: $ts")
    }

    fun close() {
        keepAlive = false   // intentional shutdown — do not auto-reconnect
        ready = false
        runCatching { gatt?.disconnect(); gatt?.close() }
        gatt = null
    }
}
