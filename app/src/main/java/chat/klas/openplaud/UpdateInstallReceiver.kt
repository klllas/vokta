package chat.klas.openplaud

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Fires when the background OTA download finishes → launches the installer.
 *  Manifest-registered so it works even if the app was swiped away mid-download. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
        val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
        val saved = ctx.getSharedPreferences(Ota.PREF, Context.MODE_PRIVATE).getLong(Ota.KEY_DL_ID, -1L)
        if (id == -1L || id != saved) return
        Ota.installDownloaded(ctx)
    }
}
