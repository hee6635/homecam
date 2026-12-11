package com.homecam.viewer

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * GitHub Releases(공개 저장소)에서 새 버전을 확인하고 받아서 설치.
 * Release 태그 "build-N" 의 N 과 앱 versionCode 를 비교함.
 */
class Updater(private val activity: Activity) {

    data class Release(val build: Int, val apkUrl: String)

    private val ui = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** 새 버전이 있으면 UI 스레드에서 onNewer 호출. 실패는 조용히 무시 (집 밖/오프라인 등) */
    fun check(onNewer: (Release) -> Unit) {
        Thread {
            try {
                val req = Request.Builder()
                    .url("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
                    .header("Accept", "application/vnd.github+json")
                    .build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@Thread
                    val json = JSONObject(res.body!!.string())
                    val build = json.getString("tag_name").removePrefix("build-").toIntOrNull() ?: return@Thread
                    val assets = json.getJSONArray("assets")
                    var url: String? = null
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.getString("name").endsWith(".apk")) url = a.getString("browser_download_url")
                    }
                    if (url != null && build > BuildConfig.VERSION_CODE) {
                        val rel = Release(build, url)
                        ui.post { onNewer(rel) }
                    }
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    /** 이 앱의 APK 설치가 허용돼 있는지. 아니면 설정 화면을 열고 false */
    fun ensureInstallAllowed(): Boolean {
        if (activity.packageManager.canRequestPackageInstalls()) return true
        activity.startActivity(
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
        )
        return false
    }

    /** 받아서 설치 화면까지 띄움. onProgress(0~100), onError(메시지) 는 UI 스레드에서 호출 */
    fun downloadAndInstall(rel: Release, onProgress: (Int) -> Unit, onError: (String) -> Unit) {
        Thread {
            try {
                val file = File(activity.cacheDir, "update.apk")
                http.newCall(Request.Builder().url(rel.apkUrl).build()).execute().use { res ->
                    if (!res.isSuccessful) throw Exception("HTTP ${res.code}")
                    val body = res.body!!
                    val total = body.contentLength()
                    body.byteStream().use { input ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            var lastPct = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (total > 0) {
                                    val pct = (done * 100 / total).toInt()
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        ui.post { onProgress(pct) }
                                    }
                                }
                            }
                        }
                    }
                }
                install(file)
            } catch (e: Exception) {
                ui.post { onError(e.message ?: "알 수 없는 오류") }
            }
        }.start()
    }

    private fun install(apk: File) {
        val installer = activity.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(activity, InstallReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                activity, sessionId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            session.commit(pending.intentSender)
        }
    }
}
