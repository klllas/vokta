package chat.klas.openplaud

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** In-app OTA: check the server's published version and download+install a newer APK.
 *  The download runs via the system DownloadManager, so it continues in the background
 *  (with a progress notification) even if the user switches away from the app. */
object Ota {
    const val PREF = "openplaud"
    const val KEY_DL_ID = "ota_dl_id"
    const val APK_NAME = "vokta-update.apk"

    private fun currentCode(ctx: Context): Int =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).let {
            @Suppress("DEPRECATION") it.versionCode
        }

    /** Returns the newer version if an update is available, else null. */
    suspend fun check(ctx: Context, api: Api): Api.Version? = withContext(Dispatchers.IO) {
        runCatching {
            val v = api.latestVersion()
            if (v.code > currentCode(ctx)) v else null
        }.getOrNull()
    }

    /** True if we're allowed to install APKs; if not, sends the user to enable it. */
    fun ensureInstallAllowed(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        if (ctx.packageManager.canRequestPackageInstalls()) return true
        val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }
        return false
    }

    /** Enqueue a background download of the new APK. Survives app switch/close; on
     *  completion UpdateInstallReceiver fires the installer. Returns false if install
     *  permission is missing (the user is sent to grant it). */
    fun startBackgroundDownload(ctx: Context, api: Api, token: String): Boolean {
        if (!ensureInstallAllowed(ctx)) return false
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        // clear any previous file so the installer never sees a stale APK
        runCatching { File(ctx.getExternalFilesDir(null), APK_NAME).delete() }
        val req = DownloadManager.Request(Uri.parse(api.apkUrl))
            .addRequestHeader("Authorization", "Bearer $token")
            .setTitle("Vokta – aktualizace")
            .setDescription("Stahuji novou verzi na pozadí…")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(ctx, null, APK_NAME)
            .setMimeType("application/vnd.android.package-archive")
        val id = dm.enqueue(req)
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putLong(KEY_DL_ID, id).apply()
        return true
    }

    /** Launch the package installer for the finished download. */
    fun installDownloaded(ctx: Context) {
        val f = File(ctx.getExternalFilesDir(null), APK_NAME)
        if (!f.exists() || f.length() < 1_000_000) return
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { ctx.startActivity(intent) }
    }
}
