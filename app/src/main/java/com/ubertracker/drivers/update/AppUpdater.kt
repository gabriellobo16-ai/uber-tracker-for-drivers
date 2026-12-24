package com.ubertracker.drivers.update

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.ProgressBar
import android.widget.Toast
import androidx.core.content.FileProvider
import com.ubertracker.drivers.BuildConfig
import com.ubertracker.drivers.service.CaptureOverlayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** The newest release on GitHub, reduced to what the updater needs. */
data class Release(
    val version: String,
    val notes: String,
    val apkUrl: String,
    val apkBytes: Long,
    /** Lower-case SHA-256 published by GitHub, or null on releases that have none. */
    val sha256: String?,
) {
    fun isNewerThan(installed: String): Boolean = compareVersions(version, installed) > 0

    companion object {
        /** Returns null when the release has no APK attached. */
        @Throws(JSONException::class)
        fun parse(json: String): Release? {
            val root = JSONObject(json)
            val assets = root.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull {
                it.getString("name").endsWith(".apk", ignoreCase = true) &&
                    it.getString("browser_download_url").startsWith("https://")
            } ?: return null
            return Release(
                version = root.getString("tag_name").trim().removePrefix("v"),
                notes = if (root.isNull("body")) "" else root.optString("body").trim(),
                apkUrl = apk.getString("browser_download_url"),
                apkBytes = apk.optLong("size"),
                sha256 = apk.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase(),
            )
        }

        /** Compares number by number, so 1.0.10 is newer than 1.0.9. */
        fun compareVersions(a: String, b: String): Int {
            fun parts(v: String) = v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val x = parts(a)
            val y = parts(b)
            for (i in 0 until maxOf(x.size, y.size)) {
                val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            return 0
        }
    }
}

/**
 * Updates the app from GitHub Releases. This is the only code in the app that uses the network, and it
 * runs only after the driver taps "Check for Updates".
 */
class AppUpdater(private val activity: Activity, private val scope: CoroutineScope) {

    private class UpdateException(message: String) : Exception(message)

    private var job: Job? = null

    /** Downloaded and checked, waiting for the driver to allow installs from this app. */
    private var waitingForPermission: File? = null

    fun check() {
        if (job?.isActive == true) return
        if (BuildConfig.UPDATE_REPO.startsWith("OWNER/")) {
            return toast("Set updateRepo in gradle.properties to your GitHub username and repo first.")
        }
        toast("Checking for updates…")
        job = scope.launch {
            try {
                val release = withContext(Dispatchers.IO) { latestRelease() }
                if (release.isNewerThan(BuildConfig.VERSION_NAME)) offer(release)
                else toast("You have the latest version (${BuildConfig.VERSION_NAME}).")
            } catch (e: UpdateException) {
                explain(e.message!!)
            } catch (e: IOException) {
                toast("Could not reach GitHub. Check your connection and try again.")
            }
        }
    }

    /** Call from onResume, to continue after the "install unknown apps" setting was changed. */
    fun onResume() {
        val apk = waitingForPermission ?: return
        if (!activity.packageManager.canRequestPackageInstalls()) return
        waitingForPermission = null
        install(apk)
    }

    // ---- GitHub ----

    private fun latestRelease(): Release {
        val connection = open("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
        try {
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            when (val code = connection.responseCode) {
                200 -> Unit
                404 -> throw UpdateException("No release was found. The GitHub repo must be public and have a finished build.")
                403, 429 -> throw UpdateException("GitHub is limiting requests right now. Try again in an hour.")
                else -> throw UpdateException("GitHub answered with an error ($code). Try again later.")
            }
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            return Release.parse(text) ?: throw UpdateException("The latest release has no APK attached.")
        } catch (e: JSONException) {
            throw UpdateException("GitHub sent a reply this app could not read.")
        } finally {
            connection.disconnect()
        }
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", "UberTrackerForDrivers/${BuildConfig.VERSION_NAME}")
    }

    // ---- Update ----

    private fun offer(release: Release) {
        val notes = release.notes.ifEmpty { "No release notes." }.take(1500)
        val warning = if (CaptureOverlayService.isRunning) "\n\nInstalling closes the app and ends your online session." else ""
        AlertDialog.Builder(activity)
            .setTitle("Version ${release.version} is available")
            .setMessage("You have ${BuildConfig.VERSION_NAME}.\n\n$notes$warning")
            .setPositiveButton("Update Now") { _, _ -> download(release) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun download(release: Release) {
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = release.apkBytes <= 0
            val side = (24 * resources.displayMetrics.density).toInt()
            setPadding(side, side, side, 0)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Downloading ${release.version}")
            .setView(bar)
            .setNegativeButton("Cancel") { _, _ -> job?.cancel() }
            .setCancelable(false)
            .show()
        job = scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) {
                    fetch(release) { percent -> activity.runOnUiThread { bar.progress = percent } }
                        .also { verify(it, release) }
                }
                install(apk)
            } catch (e: UpdateException) {
                explain(e.message!!)
            } catch (e: IOException) {
                toast("The download stopped. Check your connection and try again.")
            } finally {
                if (!activity.isDestroyed) dialog.dismiss() // the window is already gone after a rotation
            }
        }
    }

    private suspend fun fetch(release: Release, onProgress: (Int) -> Unit): File {
        val folder = File(activity.cacheDir, "updates")
        folder.deleteRecursively() // never keep more than one update
        if (!folder.mkdirs()) throw UpdateException("There is no room to download the update.")
        val file = File(folder, "update.apk")
        val connection = open(release.apkUrl)
        try {
            if (connection.responseCode != 200) throw UpdateException("The update could not be downloaded (${connection.responseCode}).")
            var done = 0L
            var shown = -1
            connection.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        val percent = if (release.apkBytes > 0) (done * 100 / release.apkBytes).toInt().coerceAtMost(100) else 0
                        if (percent != shown) {
                            shown = percent
                            onProgress(percent)
                        }
                    }
                }
            }
            if (release.apkBytes > 0 && done != release.apkBytes) throw UpdateException("The download was incomplete. Try again.")
            return file
        } finally {
            connection.disconnect()
        }
    }

    /** Android checks the signature again when installing. Checking here gives a message that explains the problem. */
    private fun verify(apk: File, release: Release) {
        if (release.sha256 != null && sha256(apk) != release.sha256) {
            apk.delete()
            throw UpdateException("The download was damaged. Try again.")
        }
        val pm = activity.packageManager
        val flags = signatureFlag()
        val update = pm.getPackageArchiveInfo(apk.path, flags)
        if (update == null || update.packageName != activity.packageName) {
            throw UpdateException("That release is not an update for this app.")
        }
        val theirs = signatures(update)
        val ours = signatures(pm.getPackageInfo(activity.packageName, flags))
        // Some Android versions do not report signatures for a file. The installer still checks them.
        if (theirs.isNotEmpty() && ours.isNotEmpty() && theirs != ours) {
            throw UpdateException("This update was signed with a different key. Uninstall this app once, then install the APK from GitHub.")
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("DEPRECATION")
    private fun signatureFlag() =
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun signatures(info: PackageInfo): Set<Signature> =
        (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures)
            ?.filterNotNull()?.toSet().orEmpty()

    // ---- Install ----

    private fun install(apk: File) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(activity)
                .setTitle("Allow updates from this app")
                .setMessage("Android needs your permission once. Turn on \"Allow from this source\", then come back here and the update will continue.")
                .setPositiveButton("Open settings") { _, _ ->
                    waitingForPermission = apk
                    activity.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
                    )
                }
                .setNegativeButton("Not now", null)
                .show()
            return
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
        try {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        } catch (e: ActivityNotFoundException) {
            toast("This device has no package installer.")
        }
    }

    /** A dialog, because Android cuts toasts off after two lines. */
    private fun explain(message: String) {
        if (activity.isDestroyed) return
        AlertDialog.Builder(activity).setMessage(message).setPositiveButton("OK", null).show()
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
}
