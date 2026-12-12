package com.vishnu.phonecontroller

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

data class Release(val build: Int, val apkUrl: String, val notes: String)

/** Checks GitHub releases named build-N and installs a newer APK over this one. */
object Updater {
    fun buildNumber(tag: String): Int? = Regex("^build-(\\d+)$").find(tag.trim())?.groupValues?.get(1)?.toIntOrNull()

    fun parseRelease(json: JSONObject): Release? {
        val build = buildNumber(json.optString("tag_name")) ?: return null
        val assets = json.optJSONArray("assets") ?: return null
        val apk = assets.objects().firstOrNull { it.optString("name").endsWith(".apk") } ?: return null
        return Release(build, apk.getString("browser_download_url"), json.optString("body"))
    }

    suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        val c = URL("https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest")
            .openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.connectTimeout = 10000
        c.readTimeout = 15000
        try {
            if (c.responseCode != 200) return@withContext null
            parseRelease(JSONObject(c.inputStream.bufferedReader().readText()))
        } finally {
            c.disconnect()
        }
    }

    suspend fun download(context: Context, release: Release): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "phone-controller-${release.build}.apk")
        var url = URL(release.apkUrl)
        repeat(5) {
            val c = url.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = true
            c.connectTimeout = 15000
            c.readTimeout = 60000
            val code = c.responseCode
            if (code in 300..399) {
                url = URL(c.getHeaderField("Location"))
                c.disconnect()
                return@repeat
            }
            if (code != 200) throw ApiException("Download failed ($code)")
            c.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
            c.disconnect()
            return@withContext out
        }
        throw ApiException("Download failed (too many redirects)")
    }

    /**
     * Installs with PackageInstaller. On Android 12+ updates are silent once this app installed
     * itself once (it becomes the "installer of record"); the very first time Android asks to confirm.
     * Returns false if the user first has to allow installs from this app.
     */
    fun install(context: Context, apk: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return false
        }
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("app.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(
                context, id, Intent(context, InstallReceiver::class.java).setPackage(context.packageName), flags
            )
            session.commit(pi.intentSender)
        }
        return true
    }

    /** Check GitHub and install if newer. Used by the app on start and by the background worker. */
    suspend fun checkAndInstall(context: Context): String {
        val rel = latest() ?: return "Couldn't check for updates"
        if (rel.build <= BuildConfig.VERSION_CODE) return "Up to date (build ${BuildConfig.VERSION_CODE})"
        val apk = download(context, rel)
        return if (install(context, apk)) "Installing build ${rel.build}…" else "Allow installs from this app, then try again"
    }
}

/** Receives the install result; asks the user only when Android insists (first self-install). */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
            runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }
}

/** Checks for a new build every 6 hours, even when the app isn't open. */
class UpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        runCatching { Updater.checkAndInstall(applicationContext) }
        return Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<UpdateWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork("self-update", ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
