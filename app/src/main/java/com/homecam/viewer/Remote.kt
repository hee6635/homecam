package com.homecam.viewer

import android.content.Context
import android.os.Build
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 밖에서 보기: 앱 안에 든 작은 Tailscale (tsbridge, 폰 VPN 아님).
 * 집 와이파이에서 카메라에 바로 닿으면 그대로 쓰고, 안 닿으면 Tailscale 로 집 네트워크
 * (서브넷 라우터가 공유하는 192.168.50.0/24)를 거쳐 카메라에 붙음. 앱은 그때
 * 127.0.0.1 의 중계 포트로 접속함 (Prefs.linkHost / linkRtspPort / linkPtzPort).
 */
object Remote {
    /** 지금 Tailscale 길로 카메라에 붙는 중 */
    @Volatile var via = false
        private set
    @Volatile var rtspPort = 0
        private set
    @Volatile var httpPort = 0
        private set
    @Volatile var talkPort = 0
        private set

    enum class Route { DIRECT, REMOTE, NEED_LOGIN, OFFLINE }

    /** tsbridge 를 쓸 수 있는 폰인지 (64비트 ARM 만 넣었음) */
    val available: Boolean by lazy {
        runCatching {
            // 안드로이드 11+ 은 Go 가 네트워크 목록을 직접 못 읽음 → 자바 쪽에서 알려줌
            tsbridge.Tsbridge.setInterfaceSource(object : tsbridge.InterfaceSource {
                override fun interfaces(): String = listInterfaces()
            })
            tsbridge.Tsbridge.state(); true
        }.getOrElse { false }
    }

    private fun listInterfaces(): String = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().joinToString("\n") { ni ->
            val addrs = ni.interfaceAddresses.mapNotNull { ia ->
                val a = ia.address ?: return@mapNotNull null
                (a.hostAddress ?: return@mapNotNull null).substringBefore('%') + "/" + ia.networkPrefixLength
            }.joinToString(",")
            "${ni.name}|${ni.index}|${runCatching { ni.mtu }.getOrElse { 1500 }}|${if (ni.isUp) 1 else 0}|${if (ni.isLoopback) 1 else 0}|$addrs"
        }
    }.getOrElse { "" }

    /** Go 쪽이 죽으면 이유가 여기 남음 (다음에 앱을 열 때 카메라로 보냄) */
    fun crashFile(ctx: Context) = java.io.File(ctx.filesDir, "ts-crash.txt")

    fun logFile(ctx: Context) = java.io.File(ctx.filesDir, "ts-log.txt")

    /** 지난번에 죽은 기록이 있으면 카메라로 보내고 지움 */
    fun reportCrash(ctx: Context, prefs: Prefs) {
        listOf(crashFile(ctx), java.io.File(ctx.filesDir, "app-crash.txt")).forEach { f ->
            if (f.length() > 0) {
                val text = runCatching { f.readText().takeLast(60_000) }.getOrElse { "" }
                if (postLog(prefs, "[crash ${f.name}] model=${Build.MODEL} sdk=${Build.VERSION.SDK_INT}\n$text")) f.delete()
            }
        }
        reportExits(ctx, prefs)
    }

    /** 안드로이드가 기억하는 '앱이 끝난 이유' (자바/Go 가 못 남기는 꺼짐도 여기 나옴) */
    private fun reportExits(ctx: Context, prefs: Prefs) {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val sp = ctx.getSharedPreferences("exitinfo", Context.MODE_PRIVATE)
            val seen = sp.getLong("seen", 0L)
            val am = ctx.getSystemService(android.app.ActivityManager::class.java)
            val list = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 10).filter { it.timestamp > seen }
            if (list.isEmpty()) return
            val bad = list.filter { it.reason in setOf(4, 5, 6, 7, 2) } // CRASH, CRASH_NATIVE, ANR, INIT_FAILURE, SIGNALED
            val sb = StringBuilder("[exit info] model=${Build.MODEL} sdk=${Build.VERSION.SDK_INT}\n")
            list.forEach { e ->
                sb.append("${java.util.Date(e.timestamp)} reason=${e.reason} status=${e.status} imp=${e.importance} desc=${e.description}\n")
            }
            bad.firstOrNull()?.let { e ->
                val trace = runCatching {
                    e.traceInputStream?.use { s -> s.readBytes() }?.let { b ->
                        // 네이티브 꺼짐 기록은 이진 형식 → 읽을 수 있는 글자만 추림
                        String(ByteArray(b.size) { i -> val c = b[i].toInt(); if (c in 32..126) b[i] else 10 })
                            .lines().filter { it.length >= 4 }.joinToString("\n").take(24_000)
                    }
                }.getOrNull()
                if (trace != null) sb.append("--- trace ---\n").append(trace).append('\n')
            }
            if (bad.isNotEmpty()) {
                val log = runCatching { logFile(ctx).readText().takeLast(12_000) }.getOrElse { "" }
                sb.append("--- ts-log tail ---\n").append(log)
            }
            if (postLog(prefs, sb.toString())) sp.edit().putLong("seen", list.maxOf { it.timestamp }).apply()
        }
    }

    private fun dir(ctx: Context) = java.io.File(ctx.filesDir, "tailscale").apply { mkdirs() }.absolutePath
    private val name get() = "homecam-" + Build.MODEL.lowercase().replace(Regex("[^a-z0-9-]"), "-")

    private fun prepare(ctx: Context) {
        available // 네트워크 목록 공급자를 먼저 붙임
        tsbridge.Tsbridge.setLogFile(logFile(ctx).path)
        tsbridge.Tsbridge.setCrashFile(crashFile(ctx).path)
    }

    private fun start(ctx: Context) {
        prepare(ctx)
        tsbridge.Tsbridge.start(dir(ctx), name)
    }

    /** Tailscale 관리 페이지에서 만든 인증 키로 로그인 (브라우저 없이). 백그라운드에서 부를 것, 실패하면 예외 */
    fun loginWithKey(ctx: Context, key: String) {
        prepare(ctx)
        tsbridge.Tsbridge.note("loginWithKey called")
        tsbridge.Tsbridge.loginWithKey(dir(ctx), name, key.trim())
        tsbridge.Tsbridge.note("loginWithKey returned")
    }

    /** "Running" = 연결됨, "NeedsLogin" = 로그인 필요, "Off" = 아직 안 켬 … */
    fun state(): String = if (!available) "Unavailable" else runCatching { tsbridge.Tsbridge.state() }.getOrElse { "Error: ${it.message}" }

    private fun reachable(host: String, port: Int, ms: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress(host, port), ms) }
        true
    }.getOrElse { false }

    /** 어느 길로 갈지 정함 (네트워크를 씀: 백그라운드 스레드에서 부를 것) */
    fun route(ctx: Context, prefs: Prefs): Route {
        if (reachable(prefs.host, prefs.ptzPort, 800)) { via = false; return Route.DIRECT }
        if (!available) { via = false; return Route.OFFLINE }
        if (!prefs.remoteOn) { via = false; return Route.NEED_LOGIN }
        return try {
            start(ctx)
            var st = state()
            val until = System.currentTimeMillis() + 15_000
            while (st != "Running" && System.currentTimeMillis() < until) {
                if (st == "NeedsLogin" || st.startsWith("Error")) break
                Thread.sleep(300)
                st = state()
            }
            if (st != "Running") {
                via = false
                if (st == "NeedsLogin") Route.NEED_LOGIN else Route.OFFLINE
            } else {
                rtspPort = tsbridge.Tsbridge.forward("${prefs.host}:${prefs.rtspPort}").toInt()
                httpPort = tsbridge.Tsbridge.forward("${prefs.host}:${prefs.ptzPort}").toInt()
                talkPort = tsbridge.Tsbridge.forward("${prefs.host}:$TALK_PORT").toInt()
                synchronized(this) { haTarget = ""; haPort = 0 }   // 새로 붙었으니 HA 중계도 다시
                via = true
                Route.REMOTE
            }
        } catch (t: Throwable) {
            via = false
            Route.OFFLINE
        }
    }

    /** HA 주소 (밖에서는 Tailscale 중계 포트). 중계는 처음 쓸 때 만들고 주소가 바뀌면 다시 만듦. 백그라운드에서 부를 것 */
    private var haTarget = ""
    private var haPort = 0
    fun haBase(prefs: Prefs): String {
        val url = prefs.haUrl
        if (!via || url.isEmpty()) return url
        val u = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        val host = u.host ?: return url
        val port = if (u.port > 0) u.port else if (u.scheme == "https") 443 else 80
        val target = "$host:$port"
        synchronized(this) {
            if (target != haTarget || haPort == 0) {
                haPort = runCatching { tsbridge.Tsbridge.forward(target).toInt() }.getOrElse { 0 }
                haTarget = if (haPort > 0) target else ""
            }
        }
        if (haPort == 0) return url
        return "${u.scheme}://127.0.0.1:$haPort"
    }

    /** Tailscale 로그인 페이지 주소 (이미 로그인돼 있으면 빈 문자열). 백그라운드에서 부를 것 */
    fun loginUrl(ctx: Context): String {
        start(ctx)
        return tsbridge.Tsbridge.loginURL()
    }

    /** Tailscale 쪽 기록 (문제 찾기용, 키는 지워져 있음) */
    fun logs(): String = if (!available) "" else runCatching { tsbridge.Tsbridge.logs() }.getOrElse { "" }

    /** 기록을 카메라에 보냄 (집 와이파이일 때, /tmp/applog.txt) — 문제를 찾을 수 있게 */
    fun sendLogs(prefs: Prefs, what: String) {
        postLog(prefs, "[$what] model=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} state=${state()}\n" + logs())
    }

    /** 짧은 기록 한 줄을 카메라로 (집 와이파이일 때) */
    fun sendText(prefs: Prefs, text: String) { postLog(prefs, "[${Build.MODEL}] $text") }

    private fun postLog(prefs: Prefs, body: String): Boolean = runCatching {
        // 밖에서도 (Tailscale 로) 보냄
        val c = java.net.URL("http://${prefs.linkHost}:${prefs.linkPtzPort}/cgi-bin/applog.cgi").openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 2000; c.readTimeout = 3000
        c.requestMethod = "POST"; c.doOutput = true
        c.outputStream.use { it.write(body.toByteArray()) }
        c.inputStream.use { it.readBytes() }
        c.disconnect()
        true
    }.getOrElse { false }

    fun logout() {
        runCatching { tsbridge.Tsbridge.logout() }
        via = false
    }
}
