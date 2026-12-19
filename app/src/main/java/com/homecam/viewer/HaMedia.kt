package com.homecam.viewer

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 홈어시스턴트: 녹화 영상(HA 미디어 → homecam), 디스크, 알림 서비스, 움직임 녹화 자동화.
 * 밖에서는 Remote.haBase 가 앱 안 Tailscale 중계 주소를 줌. 네트워크를 쓰니 백그라운드에서 부를 것.
 */
object HaMedia {
    const val DIR = "media-source://media_source/local/homecam"
    const val AUTOMATION_ID = "homecam_motion"

    data class Item(val id: String, val title: String)

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 웹소켓 한 번 열어 인증하고 명령 여러 개를 차례로 보냄 */
    private class Session(prefs: Prefs, val base: String) : AutoCloseable {
        private val q = LinkedBlockingQueue<Any>()
        private var nextId = 1
        private val sock: WebSocket = http.newWebSocket(
            Request.Builder().url(base.replaceFirst("http", "ws") + "/api/websocket").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) { q.put(text) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { q.put(t) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { q.put(Exception("closed $code")) }
            })

        private fun next(): JSONObject {
            val m = q.poll(15, TimeUnit.SECONDS) ?: throw Exception("홈어시스턴트가 답이 없어요")
            if (m is Throwable) throw m
            return JSONObject(m as String)
        }

        init {
            try {
                var m = next()
                if (m.optString("type") == "auth_required") {
                    sock.send(JSONObject().put("type", "auth").put("access_token", prefs.haToken).toString())
                    m = next()
                }
                if (m.optString("type") != "auth_ok") throw SecurityException("토큰이 맞지 않아요")
            } catch (e: Throwable) {
                sock.close(1000, null)
                throw e
            }
        }

        fun call(cmd: JSONObject): JSONObject {
            val id = nextId++
            sock.send(cmd.put("id", id).toString())
            while (true) {
                val m = next()
                if (m.optString("type") == "result" && m.optInt("id") == id) {
                    if (!m.optBoolean("success")) throw Exception(m.optJSONObject("error")?.optString("message") ?: "실패")
                    return m.optJSONObject("result") ?: JSONObject()
                }
            }
        }

        override fun close() { sock.close(1000, null) }
    }

    private fun <T> session(prefs: Prefs, block: (Session) -> T): T {
        val base = Remote.haBase(prefs)
        return Session(prefs, base).use(block)
    }

    /** homecam 폴더의 영상 목록 */
    fun list(prefs: Prefs): List<Item> = session(prefs) { s -> browse(s) }

    /** 타임랩스 애드온이 만드는 하루치 영상 (/media/timelapse/YYYYMMDD.mp4) 과 재생 주소 */
    const val TL_DIR = "media-source://media_source/local/timelapse"

    fun timelapse(prefs: Prefs): List<Pair<Item, String>> = session(prefs) { s ->
        val items = runCatching { browse(s, TL_DIR) }.getOrElse { if (it is SecurityException) throw it else emptyList() }
        items.filter { Regex("""\d{8}\.mp4""").matches(it.title) }
            .sortedByDescending { it.title }
            .mapNotNull { runCatching { it to resolve(s, it.id) }.getOrNull() }
    }

    /**
     * 타임랩스 영상의 장면별 실제 시각 (그날 0시부터 초). 애드온이 times/YYYYMMDD.svg 안에 장면마다 HHMMSS 한 줄씩 씀
     * (HA 는 미디어 파일만 내주어서 1픽셀 그림 속 주석으로). 30장이 영상 1초. 없거나 못 받으면 null
     */
    fun timelapseTimes(prefs: Prefs, videoId: String): IntArray? = runCatching {
        val id = videoId.replace(Regex("""/(\d{8})\.mp4$"""), "/times/$1.svg")
        val url = session(prefs) { s -> resolve(s, id) }
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return@use null
            r.body!!.string().lineSequence().map { it.trim() }.filter { it.length == 6 && it.all(Char::isDigit) }
                .map { it.substring(0, 2).toInt() * 3600 + it.substring(2, 4).toInt() * 60 + it.substring(4, 6).toInt() }
                .toList().toIntArray().takeIf { it.isNotEmpty() }
        }
    }.getOrNull()

    private fun browse(s: Session, dir: String = DIR): List<Item> {
        val r = s.call(JSONObject().put("type", "media_source/browse_media").put("media_content_id", dir))
        val ch = r.optJSONArray("children") ?: return emptyList()
        return (0 until ch.length()).map { ch.getJSONObject(it) }
            .filter { it.optBoolean("can_play") }
            .map { Item(it.getString("media_content_id"), it.optString("title")) }
    }

    private fun resolve(s: Session, id: String): String {
        val cmd = { e: Boolean ->
            JSONObject().put("type", "media_source/resolve_media").put("media_content_id", id).apply { if (e) put("expires", 3600) }
        }
        // 서명을 1시간 쓰게 (넘기기·이어보기 중에 끊기지 않게). 옛 HA 면 expires 없이
        val r = runCatching { s.call(cmd(true)) }.getOrElse { s.call(cmd(false)) }
        val u = r.getString("url")
        if (!u.startsWith("http")) return s.base + u
        // 바깥 주소가 붙어 오면 길(경로+서명)만 떼어 지금 닿는 주소에 붙임
        val uri = java.net.URI(u)
        return s.base + uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
    }

    /** 재생할 주소 (서명이 붙어 있음) */
    fun playUrl(prefs: Prefs, id: String): String = session(prefs) { s -> resolve(s, id) }

    /** 목록 + 디스크 + 영상 주소를 한 번에 (녹화영상 화면) */
    class Bundle(val items: List<Item>, val urls: Map<String, String>, val disk: Pair<Double, Double>?)

    fun load(prefs: Prefs, keepDays: Int, isOld: (Item) -> Boolean): Bundle = session(prefs) { s ->
        var items = browse(s)
        if (keepDays > 0) {
            val old = items.filter(isOld)
            for (it in old) runCatching { s.call(JSONObject().put("type", "media_source/local_source/remove").put("media_content_id", it.id)) }
            items = items - old.toSet()
        }
        val urls = HashMap<String, String>()
        for (it in items) runCatching { urls[it.id] = resolve(s, it.id) }
        val disk = runCatching {
            val r = s.call(JSONObject().put("type", "supervisor/api").put("endpoint", "/host/info").put("method", "get"))
            val free = r.optDouble("disk_free", -1.0)
            val total = r.optDouble("disk_total", -1.0)
            if (free < 0 || total <= 0) null else free to total
        }.getOrNull()
        Bundle(items, urls, disk)
    }

    /** 영상 지우기 (HA 관리자 토큰이어야 함) */
    fun remove(prefs: Prefs, ids: List<String>) = session(prefs) { s ->
        for (id in ids) s.call(JSONObject().put("type", "media_source/local_source/remove").put("media_content_id", id))
    }

    // ───────── REST: 알림 서비스 · 자동화 ─────────

    private fun rest(prefs: Prefs, path: String, body: JSONObject? = null): String {
        val b = Request.Builder().url(Remote.haBase(prefs) + path).header("Authorization", "Bearer ${prefs.haToken}")
        if (body != null) b.post(body.toString().toRequestBody("application/json".toMediaType()))
        http.newCall(b.build()).execute().use { r ->
            if (r.code == 401) throw SecurityException("토큰이 맞지 않아요")
            if (!r.isSuccessful) throw Exception("HTTP ${r.code}")
            return r.body?.string() ?: ""
        }
    }

    /** AI 비서가 카메라로 본 것 (HA input_text.homecam_look, 스크립트 '홈캠으로 보기'가 씀):
     *  {"s":"look|done","t":unix 초,"p":"돌린 위치","l":"이름","b":"ymin,xmin,ymax,xmax (0~1000)"} — 없으면 null */
    fun lookState(prefs: Prefs): JSONObject? = runCatching {
        if (prefs.haToken.isBlank()) return null
        JSONObject(JSONObject(rest(prefs, "/api/states/input_text.homecam_look")).optString("state", "{}"))
    }.getOrNull()

    /** 폰 알림 서비스 목록 (notify.mobile_app_*) */
    fun notifyServices(prefs: Prefs): List<String> {
        val arr = JSONArray(rest(prefs, "/api/services"))
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("domain") != "notify") continue
            val sv = o.optJSONObject("services") ?: continue
            return sv.keys().asSequence().filter { it.startsWith("mobile_app_") }.map { "notify.$it" }.sorted().toList()
        }
        return emptyList()
    }

    /**
     * 움직임 녹화 자동화를 HA 에 만들거나 고침. 카메라가 웹훅을 부르면 camera.record 로 1분씩 녹화,
     * notify=1 이면 폰 알림. 끌 때는 카메라가 웹훅을 안 부르면 되니 자동화는 그대로 둠.
     */
    fun writeAutomation(prefs: Prefs) {
        val actions = JSONArray()
        if (prefs.motionNotify.isNotEmpty()) {
            actions.put(JSONObject()
                .put("if", JSONArray().put(JSONObject().put("condition", "template")
                    .put("value_template", "{{ (trigger.json.notify | default(0) | int(0)) == 1 }}")))
                .put("then", JSONArray().put(JSONObject()
                    .put("action", prefs.motionNotify)
                    .put("data", JSONObject()
                        .put("title", prefs.camName)
                        .put("message", "움직임이 감지됐어요")
                        .put("data", JSONObject()
                            .put("image", "/api/camera_proxy/${prefs.haEntity}")
                            .put("tag", "homecam_motion"))))))
        }
        actions.put(JSONObject()
            .put("action", "camera.record")
            .put("target", JSONObject().put("entity_id", prefs.haEntity))
            .put("data", JSONObject()
                .put("filename", "/media/homecam/{{ now().strftime('%Y%m%d_%H%M%S') }}_m.mp4")
                .put("duration", "{{ trigger.json.dur | default(60) | int(60) }}")
                .put("lookback", 5)))
        val conditions = JSONArray()
        if (prefs.motionAwayOnly) conditions.put(JSONObject()
            .put("condition", "numeric_state").put("entity_id", "zone.home").put("below", 1))
        val cfg = JSONObject()
            .put("id", AUTOMATION_ID)
            .put("alias", "홈캠 움직임 녹화")
            .put("description", "홈캠 앱이 만든 자동화예요. 앱의 '움직임 녹화' 설정에서 바꿔요.")
            .put("mode", "parallel")
            .put("max", 10)
            .put("triggers", JSONArray().put(JSONObject()
                .put("trigger", "webhook")
                .put("webhook_id", prefs.motionHookId)
                .put("allowed_methods", JSONArray().put("POST"))
                .put("local_only", true)))
            .put("conditions", conditions)
            .put("actions", actions)
        rest(prefs, "/api/config/automation/config/$AUTOMATION_ID", cfg)
    }
}
