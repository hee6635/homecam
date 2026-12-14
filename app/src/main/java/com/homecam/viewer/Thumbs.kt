package com.homecam.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.util.concurrent.Executors

/**
 * 영상 썸네일 (첫 장면) 과 타임라인을 끌 때 미리보기 장면.
 * http 로 된 mp4 를 MediaMetadataRetriever 로 열어 한 장면만 꺼냄. 썸네일은 파일로 기억해 둠.
 */
class Thumbs(ctx: Context) {
    private val dir = File(ctx.cacheDir, "thumbs").apply { mkdirs() }
    private val mem = LruCache<String, Bitmap>(60)
    private val thumbPool = Executors.newFixedThreadPool(2)
    private val previewPool = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private fun fileOf(key: String) = File(dir, key.hashCode().toUInt().toString(16) + ".jpg")

    private fun small(b: Bitmap, w: Int): Bitmap {
        if (b.width <= w) return b
        val s = Bitmap.createScaledBitmap(b, w, b.height * w / b.width, true)
        if (s !== b) b.recycle()
        return s
    }

    /** 썸네일을 iv 에 넣음 (iv.tag 가 key 일 때만) */
    fun load(key: String, url: () -> String?, atMs: Long, iv: ImageView) {
        iv.tag = key
        mem.get(key)?.let { iv.setImageBitmap(it); return }
        iv.setImageDrawable(null)
        thumbPool.execute {
            val f = fileOf(key)
            var bmp: Bitmap? = if (f.exists()) BitmapFactory.decodeFile(f.path) else null
            if (bmp == null) {
                val u = url() ?: return@execute
                bmp = runCatching {
                    val r = MediaMetadataRetriever()
                    try {
                        r.setDataSource(u, HashMap())
                        r.getFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { small(it, 320) }
                    } finally { r.release() }
                }.getOrNull()
                bmp?.let { b -> runCatching { f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 80, it) } } }
            }
            val b = bmp ?: return@execute
            mem.put(key, b)
            ui.post { if (iv.tag == key) iv.setImageBitmap(b) }
        }
    }

    // 미리보기: 같은 영상이면 열어 둔 것을 다시 씀, 가장 마지막 요청만 처리
    private var openKey: String? = null
    private var openR: MediaMetadataRetriever? = null
    @Volatile private var want = 0L

    fun preview(key: String, url: String, atMs: Long, done: (Bitmap?) -> Unit) {
        val my = ++want
        previewPool.execute {
            if (my != want) return@execute
            val b = runCatching {
                if (openKey != key) {
                    openR?.release()
                    openR = null
                    openKey = null
                    val r = MediaMetadataRetriever()
                    r.setDataSource(url, HashMap())
                    openR = r
                    openKey = key
                }
                openR!!.getFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { small(it, 360) }
            }.getOrNull()
            if (my == want) ui.post { done(b) }
        }
    }

    fun close() {
        thumbPool.shutdownNow()
        previewPool.execute { openR?.release(); openR = null }
        previewPool.shutdown()
    }
}
