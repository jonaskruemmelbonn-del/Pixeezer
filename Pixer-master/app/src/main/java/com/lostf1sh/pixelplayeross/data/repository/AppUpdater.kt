package com.lostf1sh.pixelplayeross.data.repository

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.lostf1sh.pixelplayeross.data.network.GitHubRelease
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: GitHubRelease) : UpdateState
    data class Downloading(val release: GitHubRelease, val progress: Float) : UpdateState
    data class ReadyToInstall(val release: GitHubRelease) : UpdateState
    data class Error(val message: String) : UpdateState
}

/** Prueft auf neue GitHub-Releases, laedt die passende APK und startet die Installation. */
@Singleton
class AppUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
    private val updateCheckerRepository: UpdateCheckerRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val prefs = context.getSharedPreferences("update_prefs", Context.MODE_PRIVATE)
    private val _backgroundCheck = MutableStateFlow(prefs.getBoolean("background_check", true))
    val backgroundCheck: StateFlow<Boolean> = _backgroundCheck.asStateFlow()

    init {
        com.lostf1sh.pixelplayeross.data.worker.UpdateCheckWorker.schedule(context, _backgroundCheck.value)
    }

    fun setBackgroundCheck(enabled: Boolean) {
        prefs.edit().putBoolean("background_check", enabled).apply()
        _backgroundCheck.value = enabled
        com.lostf1sh.pixelplayeross.data.worker.UpdateCheckWorker.schedule(context, enabled)
    }

    private val apkFile: File
        get() = File(File(context.cacheDir, "updates").apply { mkdirs() }, "pixeezer-update.apk")

    fun check() {
        if (_state.value is UpdateState.Checking || _state.value is UpdateState.Downloading) return
        _state.value = UpdateState.Checking
        scope.launch {
            val release = updateCheckerRepository.getLatestReleaseIfNewer()
            _state.value = if (release != null) UpdateState.Available(release) else UpdateState.UpToDate
        }
    }

    fun reset() {
        if (_state.value !is UpdateState.Downloading) _state.value = UpdateState.Idle
    }

    private fun pickAsset(release: GitHubRelease) =
        Build.SUPPORTED_ABIS.firstNotNullOfOrNull { abi ->
            release.assets.firstOrNull { it.name.endsWith(".apk") && it.name.contains(abi) }
        } ?: release.assets.firstOrNull { it.name.endsWith(".apk") && it.name.contains("universal") }
          ?: release.assets.firstOrNull { it.name.endsWith(".apk") }

    fun downloadAndInstall(release: GitHubRelease) {
        if (_state.value is UpdateState.Downloading) return
        val asset = pickAsset(release)
        if (asset == null) {
            _state.value = UpdateState.Error("Keine APK im Release gefunden")
            return
        }
        _state.value = UpdateState.Downloading(release, 0f)
        scope.launch {
            try {
                download(asset.downloadUrl, asset.size) { _state.value = UpdateState.Downloading(release, it) }
                _state.value = UpdateState.ReadyToInstall(release)
                withContext(Dispatchers.Main) { install() }
            } catch (e: Exception) {
                _state.value = UpdateState.Error(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun download(url: String, expectedSize: Long, onProgress: (Float) -> Unit) {
        var current = url
        var conn: HttpURLConnection? = null
        repeat(6) {
            conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "Pixeezer-Updater")
            }
            val code = conn!!.responseCode
            if (code in 300..399) {
                current = URL(URL(current), conn!!.getHeaderField("Location")).toString()
                conn!!.disconnect()
            } else if (code != 200) {
                throw IllegalStateException("Download fehlgeschlagen (HTTP $code)")
            } else return@repeat
        }
        val c = conn ?: throw IllegalStateException("Keine Verbindung")
        val total = if (c.contentLengthLong > 0) c.contentLengthLong else expectedSize
        val target = apkFile
        val tmp = File(target.parentFile, "download.part")
        c.inputStream.use { input ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var read = 0L
                var lastReport = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    read += n
                    if (total > 0 && read - lastReport > 256 * 1024) {
                        lastReport = read
                        onProgress((read.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        }
        c.disconnect()
        if (total > 0 && tmp.length() != total) throw IllegalStateException("Download unvollstaendig")
        target.delete()
        if (!tmp.renameTo(target)) throw IllegalStateException("Datei konnte nicht gespeichert werden")
    }

    /** Startet den System-Installer. Fehlt die Erlaubnis "Unbekannte Apps installieren", wird die passende Einstellung geoeffnet. */
    fun install() {
        val file = apkFile
        if (!file.exists()) {
            _state.value = UpdateState.Error("APK nicht gefunden")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
