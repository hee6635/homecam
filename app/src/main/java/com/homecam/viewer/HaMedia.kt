package com.homecam.viewer

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 홈어시스턴트에 녹화된 영상 (HA 미디어 → homecam). HA 웹소켓 API 로 목록을 받고,
 * 재생할 때는 잠깐 쓰는 서명 주소를 받아 그 주소를 그대로 재생함.
 * 밖에서는 Remote.haBase 가 앱 안 Tailscale 중계 주소를 줌. 네트워크를 쓰니 백그라운드에서 부를 것.
 */
object HaMedia {
    const val DIR = "media-source://media_source/local/homecam"

    data class Item(val id: String, val title: String)

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** HA 웹소켓 한 번 열고 인증한 뒤 명령 하나를 보내 결과(result)를 받음. 실패하면 예외 */
    private fun call(prefs: Prefs, base: String, cmd: JSONObject): JSONObject {
        val ws = base.replaceFirst("http", "ws") + "/api/websocket"
        val q = LinkedBlockingQueue<Any>()
        val sock = http.newWebSocket(Request.Builder().url(ws).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { q.put(text) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { q.put(t) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { q.put(Exception("closed $code")) }
        })
        try {
            fun next(): JSONObject {
                val m = q.poll(15, TimeUnit.SECONDS) ?: throw Exception("홈어시스턴트가 답이 없어요")
                if (m is Throwable) throw m
                return JSONObject(m as String)
            }
            var m = next()
            if (m.optString("type") == "auth_required") {
                sock.send(JSONObject().put("type", "auth").put("access_token", prefs.haToken).toString())
                m = next()
            }
            if (m.optString("type") != "auth_ok") throw SecurityException("토큰이 맞지 않아요")
            sock.send(cmd.put("id", 1).toString())
            while (true) {
                m = next()
                if (m.optString("type") == "result" && m.optInt("id") == 1) {
                    if (!m.optBoolean("success")) throw Exception(m.optJSONObject("error")?.optString("message") ?: "실패")
                    return m.optJSONObject("result") ?: JSONObject()
                }
            }
        } finally {
            sock.close(1000, null)
        }
    }

    /** homecam 폴더의 영상 목록 */
    fun list(prefs: Prefs): List<Item> {
        val base = Remote.haBase(prefs)
        val r = call(prefs, base, JSONObject().put("type", "media_source/browse_media").put("media_content_id", DIR))
        val ch = r.optJSONArray("children") ?: return emptyList()
        return (0 until ch.length()).map { ch.getJSONObject(it) }
            .filter { it.optBoolean("can_play") }
            .map { Item(it.getString("media_content_id"), it.optString("title")) }
    }

    /** 영상 지우기 (HA 관리자 토큰이어야 함) */
    fun remove(prefs: Prefs, id: String) {
        val base = Remote.haBase(prefs)
        call(prefs, base, JSONObject().put("type", "media_source/local_source/remove").put("media_content_id", id))
    }

    /** HA 디스크 (남은 GB, 전체 GB). HA OS 가 아니거나 권한이 없으면 null */
    fun disk(prefs: Prefs): Pair<Double, Double>? = runCatching {
        val base = Remote.haBase(prefs)
        val r = call(prefs, base, JSONObject().put("type", "supervisor/api").put("endpoint", "/host/info").put("method", "get"))
        val free = r.optDouble("disk_free", -1.0)
        val total = r.optDouble("disk_total", -1.0)
        if (free < 0 || total <= 0) null else free to total
    }.getOrNull()

    /** 재생할 주소 (잠깐 쓰는 서명이 붙어 있음) */
    fun playUrl(prefs: Prefs, id: String): String {
        val base = Remote.haBase(prefs)
        val r = call(prefs, base, JSONObject().put("type", "media_source/resolve_media").put("media_content_id", id))
        val u = r.getString("url")
        if (!u.startsWith("http")) return base + u
        // 바깥 주소가 붙어 오면 길(경로+서명)만 떼어 지금 닿는 주소에 붙임
        val uri = java.net.URI(u)
        return base + uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
    }
}
