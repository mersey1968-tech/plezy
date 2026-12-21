package com.example.liteplayer

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.Keep
import java.security.MessageDigest
import java.util.concurrent.Executors

/** Test-only, asynchronous per-media profile. Rendering never waits for analysis. */
@Keep
internal object EpisodeAdaptive {
    @Volatile var bank: FloatArray? = null
        private set
    @Volatile private var generation = 0
    private var requested = false
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "EpisodeAdaptive").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    private val cache = object : LinkedHashMap<String,FloatArray>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean = size > 12
    }
    @Keep private external fun nativeFit(frames: ByteArray, width: Int, height: Int): FloatArray?
    private val nativeReady by lazy { runCatching { System.loadLibrary("episode_adaptive") }.isSuccess }

    @Synchronized fun reset() {
        generation++
        requested = false
        bank = null
    }
    @Synchronized fun request(context: Context, uri: String, headers: Map<String,String>?) {
        if (requested || Build.VERSION.SDK_INT < 28) return
        requested = true
        val epoch = generation
        val auth = headers.orEmpty().toMap()
        val key = MessageDigest.getInstance("SHA-256").digest((uri + "|" + auth.toSortedMap().toString()).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        cache[key]?.let { bank=it; return }
        val app = context.applicationContext
        worker.execute {
            if(epoch != generation || !nativeReady) return@execute
            val mmr = MediaMetadataRetriever()
            try {
                if (uri.startsWith("http://") || uri.startsWith("https://")) mmr.setDataSource(uri,auth)
                else mmr.setDataSource(app,Uri.parse(uri))
                val duration=mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return@execute
                if(duration<10000L) return@execute
                val w=720; val h=405
                val planes=ByteArray(20*w*h)
                val pixels=IntArray(w*h)
                var count=0
                fun consume(bitmap: Bitmap) {
                    val scaled=if(bitmap.width==w && bitmap.height==h) bitmap else Bitmap.createScaledBitmap(bitmap,w,h,true)
                    try {
                        scaled.getPixels(pixels,0,w,0,0,w,h)
                        for(i in pixels.indices) {
                            val p=pixels[i]
                            planes[count*w*h+i]=((54*((p shr 16) and 255)+183*((p shr 8) and 255)+19*(p and 255)+128) shr 8).toByte()
                        }
                        count++
                    } finally { if(scaled !== bitmap) scaled.recycle(); bitmap.recycle() }
                }
                val start=System.nanoTime()
                val frames=mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull() ?: 0
                if(frames>=100) {
                    try {
                        for(percent in intArrayOf(7,33,56,82)) {
                            if(epoch != generation) return@execute
                            val group=mmr.getFramesAtIndex((frames*percent/100).coerceIn(0,frames-5),5)
                            try {
                                if(group.size!=5) error("Incomplete frame group")
                                for(b in group) consume(b)
                            } finally { for(b in group) if(!b.isRecycled) b.recycle() }
                        }
                    } catch (_: Exception) { count=0 }
                }
                if(count!=20) {
                    count=0
                    for(i in 0 until 20) {
                        if(epoch != generation) return@execute
                        val timeUs=duration*1000L*(i+1)/21L
                        val b=mmr.getScaledFrameAtTime(timeUs,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,w,h) ?: return@execute
                        consume(b)
                    }
                }
                if(epoch!=generation || count!=20) return@execute
                val result=nativeFit(planes,w,h) ?: return@execute
                if(result.size!=2025 || result.any { !it.isFinite() }) return@execute
                synchronized(this) {
                    if(epoch==generation) {
                        cache[key]=result
                        bank=result
                        Log.i("EpisodeAdaptive","20-frame profile ready in "+((System.nanoTime()-start)/1000000)+" ms")
                    }
                }
            } catch (_: Throwable) {
                Log.w("EpisodeAdaptive","Profile unavailable; original renderer retained")
            } finally { runCatching { mmr.release() } }
        }
    }
}
