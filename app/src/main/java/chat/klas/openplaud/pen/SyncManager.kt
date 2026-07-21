package chat.klas.openplaud.pen

import android.content.Context
import chat.klas.openplaud.Api

/** Orchestrates a full wireless sync: connect → list → per file download → upload → delete. */
class SyncManager(private val ctx: Context, private val api: Api, private val log: (String) -> Unit) {

    data class Result(val synced: Int, val failed: Int)

    suspend fun run(deleteAfter: Boolean, onProgress: (String, Int, Int) -> Unit): Result {
        val ble = PenBle(ctx, log)
        var synced = 0; var failed = 0
        try {
            ble.connect()
            val entries = ble.list()
            if (entries.isEmpty()) { log("žádné nové nahrávky na peru"); return Result(0, 0) }
            entries.forEachIndexed { i, e ->
                try {
                    if (e.size <= 0) { log("přeskakuji ${e.timestamp} (velikost 0)"); return@forEachIndexed }
                    log("stahuji ${i + 1}/${entries.size}: ${e.timestamp} (${e.size} B)")
                    val mp3 = ble.download(e.timestamp, e.size) { got -> onProgress(e.timestamp, got, e.size) }
                    val ok = api.uploadRecording("Call-${e.timestamp}.mp3", mp3)
                    if (!ok) { failed++; log("upload selhal: ${e.timestamp}"); return@forEachIndexed }
                    synced++
                    if (deleteAfter) ble.delete(e.timestamp)
                } catch (ex: Exception) {
                    failed++; log("chyba u ${e.timestamp}: ${ex.message}")
                }
            }
        } catch (ex: Exception) {
            log("SYNC CHYBA: ${ex.message}")
        } finally {
            ble.close()
        }
        return Result(synced, failed)
    }
}
