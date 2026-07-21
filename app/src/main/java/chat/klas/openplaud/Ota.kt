package chat.klas.openplaud

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/** In-app OTA: check the server's published version, download + install a newer APK. */
object Ota {
    private val client = OkHttpClient.Builder().readTimeout(120, TimeUnit.SECONDS).build()

    private fun currentCode(ctx: Context): Int =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).let {
            @Suppress("DEPRECATION") it.versionCode
        }

    /** Returns the newer version name if an update is available, else null. */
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

    /** Download the APK from the (bearer-authed) endpoint and launch the installer. Throws on error. */
    suspend fun downloadAndInstall(ctx: Context, api: Api, token: String) {
        if (!ensureInstallAllowed(ctx))
            throw RuntimeException("Povol instalaci neznámých aplikací pro openPlaud a klepni znovu.")
        val apk = withContext(Dispatchers.IO) {
            val f = File(ctx.cacheDir, "openplaud-update.apk")
            val req = Request.Builder().url(api.apkUrl).header("Authorization", "Bearer $token").build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw RuntimeException("stažení APK selhalo: HTTP ${r.code}")
                f.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
            }
            f
        }
        val uri: Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }
}
