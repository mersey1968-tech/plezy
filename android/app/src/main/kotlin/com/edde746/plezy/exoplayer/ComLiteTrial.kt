package com.edde746.plezy.exoplayer

import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.graphics.ImageFormat
import android.opengl.EGL14
import android.opengl.GLES30
import android.os.SystemClock
import java.nio.ByteBuffer

// Bounded hardware-only composition trial. Native playback remains visible.
@androidx.annotation.RequiresApi(28)
internal object ComLiteTrial {
    data class Unit(val bl: ByteArray,val el: ByteArray,val pts: Long,val rpu: ByteArray?)
    data class Result(val el: Int,val pairs: Int,val status: String)
    private class Decoder(name: String, w: Int,h: Int,csd: ByteArray,max: Int): AutoCloseable {
        val reader = ImageReader.newInstance(w,h,ImageFormat.PRIVATE,6)
        val codec = try { MediaCodec.createByCodecName(name) } catch(e:Throwable) { reader.close(); throw e }
        private val info = MediaCodec.BufferInfo()
        var next = 0
        var eos = false
        var done = false
        init {
            try {
                val f=MediaFormat.createVideoFormat("video/hevc",w,h)
                f.setByteBuffer("csd-0",ByteBuffer.wrap(csd))
                f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,max.coerceAtLeast(256*1024))
                codec.configure(f,reader.surface,null,0)
                codec.start()
            } catch(e:Throwable) { close(); throw e }
        }
        fun step(aus: List<Unit>, base: Boolean) {
            if (!eos) {
                val i=codec.dequeueInputBuffer(0)
                if(i>=0) {
                    if(next<aus.size) {
                        val u=aus[next++]; val b=if(base)u.bl else u.el
                        val input=codec.getInputBuffer(i) ?: error("input unavailable")
                        input.clear(); input.put(b)
                        codec.queueInputBuffer(i,0,b.size,u.pts,0)
                    } else {
                        codec.queueInputBuffer(i,0,0,aus.last().pts+1,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eos=true
                    }
                }
            }
            if(!done) {
                val i=codec.dequeueOutputBuffer(info,0)
                if(i>=0) {
                    val end=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)
                        codec.releaseOutputBuffer(i,info.presentationTimeUs*1000L)
                    else codec.releaseOutputBuffer(i,false)
                    done=end
                }
            }
        }
        override fun close() {
            try { codec.release() } finally { reader.close() }
        }
    }
    fun run(name:String, blCsd:ByteArray, elCsd:ByteArray, aus:List<Unit>):Result {
        val d=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(d!=EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(d,IntArray(1),0,IntArray(1),0))
        val configs=arrayOfNulls<android.opengl.EGLConfig>(1)
        val count=IntArray(1)
        val attrs=intArrayOf(EGL14.EGL_SURFACE_TYPE,EGL14.EGL_PBUFFER_BIT,EGL14.EGL_RENDERABLE_TYPE,0x40,
            EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(d,attrs,0,configs,0,1,count,0)&&count[0]>0)
        val cfg=configs[0]!!
        val ctx=EGL14.eglCreateContext(d,cfg,EGL14.EGL_NO_CONTEXT,intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,3,EGL14.EGL_NONE),0)
        val surf=EGL14.eglCreatePbufferSurface(d,cfg,intArrayOf(EGL14.EGL_WIDTH,1,EGL14.EGL_HEIGHT,1,EGL14.EGL_NONE),0)
        var stage:ComLiteStage?=null
        var b:Decoder?=null;var e:Decoder?=null
        val bs=linkedMapOf<Long,Image>();val es=linkedMapOf<Long,Image>()
        val tex=IntArray(1);val fbo=IntArray(1)
        var received=0;var pairs=0;var failed=0;var missing=0
        try {
            check(EGL14.eglMakeCurrent(d,surf,surf,ctx))
            val st=ComLiteStage();stage=st
            if(!st.available)return Result(0,0,"COM-Lite GPU initialization failed")
            GLES30.glGenTextures(1,tex,0);GLES30.glBindTexture(GLES30.GL_TEXTURE_2D,tex[0])
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D,1,GLES30.GL_RGBA16F,3840,2160)
            GLES30.glGenFramebuffers(1,fbo,0);GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,fbo[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER,GLES30.GL_COLOR_ATTACHMENT0,GLES30.GL_TEXTURE_2D,tex[0],0)
            if(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)!=GLES30.GL_FRAMEBUFFER_COMPLETE)
                return Result(0,0,"COM-Lite 16F target unavailable")
            GLES30.glViewport(0,0,3840,2160)
            GLES30.glDisable(GLES30.GL_BLEND);GLES30.glDisable(GLES30.GL_DITHER)
            val maps=aus.associate { it.pts*1000L to it.rpu?.let { nal -> st.resolve(nal) } }
            val bl=Decoder(name,3840,2160,blCsd,aus.maxOf { it.bl.size });b=bl
            val el=Decoder(name,1920,1080,elCsd,aus.maxOf { it.el.size });e=el
            val deadline=SystemClock.elapsedRealtime()+7000
            fun drain(dec:Decoder, cache:LinkedHashMap<Long,Image>,isEl:Boolean) {
                while(cache.size<4) {
                    val img=dec.reader.acquireNextImage() ?: break
                    cache.put(img.timestamp,img)?.close()
                    if(isEl)received++
                }
            }
            var doneSince=0L
            while(SystemClock.elapsedRealtime()<deadline) {
                drain(bl,bs,false);drain(el,es,true)
                for(t in bs.keys.intersect(es.keys)) {
                    val bi=bs.remove(t)!!;val ei=es.remove(t)!!
                    try {
                        val m=maps[t]
                        if(m==null){missing++;continue}
                        // Layer left-sited horizontally, centered vertically.
                        val f=st.draw(bi,ei,m,floatArrayOf(1f,1f,0f,0f,1f,1f,0.25f/1920f,0f))
                        if(f==0L)failed++ else {
                            // Bounded trial uses a blocking completion; no pixel readback.
                            GLES30.glFinish();GLES30.glDeleteSync(f);pairs++
                        }
                    } finally { bi.close();ei.close() }
                }
                if(bs.size>=4)bs.remove(bs.keys.first())?.close()
                if(es.size>=4)es.remove(es.keys.first())?.close()
                bl.step(aus,true);el.step(aus,false)
                if(bl.done&&el.done) {
                    if(doneSince==0L)doneSince=SystemClock.elapsedRealtime()
                    if(SystemClock.elapsedRealtime()-doneSince>300)break
                }
                if(failed>=3)break
                Thread.sleep(1)
            }
            return Result(received,pairs,"COM-Lite opaque composed $pairs / EL $received missing RPU $missing GPU failures $failed (offscreen)")
        } finally {
            GLES30.glFinish()
            bs.values.forEach { it.close() };es.values.forEach { it.close() }
            try { b?.close() } catch(_:Throwable){}
            try { e?.close() } catch(_:Throwable){}
            stage?.close()
            GLES30.glDeleteFramebuffers(1,fbo,0);GLES30.glDeleteTextures(1,tex,0)
            EGL14.eglMakeCurrent(d,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(d,surf);EGL14.eglDestroyContext(d,ctx);EGL14.eglReleaseThread()
        }
    }
}
