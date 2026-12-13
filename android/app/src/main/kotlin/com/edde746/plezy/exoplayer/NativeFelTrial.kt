package com.edde746.plezy.exoplayer

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * Deliberately independent video-only control experiment. Android supplies
 * the original track MediaFormat and access units; no Media3 extractor,
 * sanitizer, RPU conversion, GL compositor or re-encoding is involved.
 * No assertion of FEL support is made from the codec name or DV badge.
 */
internal class NativeFelTrial(
    private val owner: Activity,
    private val source: String,
    private val headers: Map<String,String>,
    private val resume: () -> Unit
) : Dialog(owner, android.R.style.Theme_Black_NoTitleBar_Fullscreen), SurfaceHolder.Callback {
    private val cancelled = AtomicBoolean(false)
    private val launched = AtomicBoolean(false)
    private var worker: Thread? = null
    private lateinit var label: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window?.decorView?.systemUiVisibility = 5894 // immersive fullscreen
        val root = FrameLayout(owner).apply { setBackgroundColor(Color.BLACK) }
        val view = SurfaceView(owner)
        root.addView(view, FrameLayout.LayoutParams(-1,-1))
        label = TextView(owner).apply {
            text = "Native FEL test • video only • Back to exit"
            setTextColor(Color.WHITE); setBackgroundColor(0xb0000000.toInt())
            textSize = 14f; setPadding(12,8,12,8)
        }
        root.addView(label,FrameLayout.LayoutParams(-1,-2,Gravity.TOP))
        setContentView(root)
        window?.setLayout(-1,-1)
        view.holder.addCallback(this)
        setOnDismissListener {
            cancelled.set(true)
            worker?.interrupt()
            // Resume only after native codec resources have been released.
            if (!launched.get()) resume()
        }
    }
    private fun report(message:String) {
        owner.runOnUiThread { if(isShowing) label.text=message }
    }
    override fun surfaceCreated(holder:SurfaceHolder) {
        if(!launched.compareAndSet(false,true)) return
        worker=Thread({ playNative(holder.surface) },"Native-FEL-control").apply { isDaemon=true;start() }
    }
    override fun surfaceChanged(holder:SurfaceHolder,format:Int,width:Int,height:Int) {}
    override fun surfaceDestroyed(holder:SurfaceHolder) { cancelled.set(true);worker?.interrupt() }

    private fun playNative(surface:Surface) {
        val extractor=MediaExtractor()
        var decoder:MediaCodec?=null
        var stage="extractor open"
        try {
            val uri=Uri.parse(source)
            when(uri.scheme?.lowercase()) {
                "http","https" -> extractor.setDataSource(source,headers)
                "content","file" -> extractor.setDataSource(owner,uri,headers)
                null -> extractor.setDataSource(source)
                else -> error("unsupported native source scheme")
            }
            stage="track selection"
            val tracks=(0 until extractor.trackCount).map { i -> i to extractor.getTrackFormat(i) }
            val track=tracks.firstOrNull { (_,f)->f.getString(MediaFormat.KEY_MIME)=="video/dolby-vision" }
                ?: run {
                    report("Native extractor did not expose Dolby Vision: "+tracks.mapNotNull { it.second.getString(MediaFormat.KEY_MIME) }.joinToString(", ")+" • Back")
                    return
                }
            extractor.selectTrack(track.first)
            val format=track.second
            val profile=if(format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE).toString() else "unset"
            val csd=(0..3).joinToString("/") { i -> format.getByteBuffer("csd-$i")?.remaining()?.toString() ?: "-" }
            stage="native decoder selection"
            val name=MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull {
                !it.isEncoder && it.name.contains("nvidia",true) && !it.name.contains("secure",true) &&
                    it.supportedTypes.any { t -> t.equals("video/dolby-vision",true) }
            }?.name ?: error("NVIDIA Dolby Vision decoder unavailable")
            report("Native $name • profile $profile • CSD $csd • opening")
            stage="native decoder configure"
            val c=MediaCodec.createByCodecName(name);decoder=c
            c.configure(format,surface,null,0)
            stage="native decoder start"
            c.start()
            stage="native playback"
            val info=MediaCodec.BufferInfo()
            var inputDone=false
            var firstPts=Long.MIN_VALUE
            var firstNs=0L
            var rendered=0
            var lastProgress=SystemClock.elapsedRealtime()
            while(!cancelled.get()) {
                if(!inputDone) {
                    val index=c.dequeueInputBuffer(0)
                    if(index>=0) {
                        val buf=c.getInputBuffer(index) ?: error("no input buffer")
                        buf.clear()
                        val size=extractor.readSampleData(buf,0)
                        if(size<0) {
                            c.queueInputBuffer(index,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone=true
                        } else {
                            if(extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED!=0) error("encrypted track not supported")
                            c.queueInputBuffer(index,0,size,extractor.sampleTime,0)
                            extractor.advance()
                        }
                    }
                }
                val out=c.dequeueOutputBuffer(info,10000)
                if(out>=0) {
                    val eos=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0
                    val render=info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0
                    if(render) {
                        if(firstPts==Long.MIN_VALUE) {firstPts=info.presentationTimeUs;firstNs=System.nanoTime()}
                        val due=firstNs+(info.presentationTimeUs-firstPts)*1000L
                        while(!cancelled.get() && due-System.nanoTime()>30_000_000L)
                            LockSupport.parkNanos(minOf(10_000_000L,due-System.nanoTime()))
                        if(cancelled.get()) {c.releaseOutputBuffer(out,false);break}
                        c.releaseOutputBuffer(out,maxOf(System.nanoTime(),due))
                        rendered++
                        lastProgress=SystemClock.elapsedRealtime()
                        if(rendered==1)report("Native DV • $name • profile $profile • CSD $csd • video only")
                    } else c.releaseOutputBuffer(out,false)
                    if(eos) {
                        report("Native DV ended • frames $rendered • profile $profile • CSD $csd • Back")
                        break
                    }
                }
                if(SystemClock.elapsedRealtime()-lastProgress>12000)error("no output for 12 seconds")
            }
        } catch(e:Throwable) {
            if(!cancelled.get()) report("Native FEL test failed at $stage: ${e.javaClass.simpleName} • Back")
        } finally {
            try {decoder?.release()} catch(_:Throwable){}
            try {extractor.release()} catch(_:Throwable){}
            // Keep result visible until Back, and resume only after release.
            owner.runOnUiThread {
                if(!isShowing) resume()
                else setOnDismissListener {cancelled.set(true);resume()}
            }
        }
    }
}
