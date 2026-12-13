package com.edde746.plezy.exoplayer

import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import androidx.annotation.Keep
import android.os.SystemClock
import java.nio.ByteBuffer

// Bounded actual-file composition trial. Existing display playback is NOT replaced.
@androidx.annotation.RequiresApi(29)
internal object ComLiteTrial {
    data class Unit(val bl: ByteArray,val el: ByteArray,val pts: Long,val rpu: ByteArray?)
    data class Result(val el: Int,val pairs: Int,val status: String)
    private class Decoder(name: String, w: Int,h: Int,csd: ByteArray,max: Int): AutoCloseable {
        val reader = ImageReader.newInstance(w,h,ImageFormat.PRIVATE,6,HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
        val codec = try { MediaCodec.createByCodecName(name) } catch(e:Throwable) { reader.close(); throw e }
        private val info = MediaCodec.BufferInfo()
        var next = 0
        var eos = false
        var done = false
        init {
            try {
                val f=MediaFormat.createVideoFormat("video/hevc",w,h)
                f.setByteBuffer("csd-0",ByteBuffer.wrap(csd))
                f.setInteger("allow-frame-drop",0)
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
    private data class Mapping(val coeffs:LongArray,val lut:IntArray)
    fun run(name:String, blCsd:ByteArray, elCsd:ByteArray, aus:List<Unit>):Result {
        if(android.os.Build.VERSION.SDK_INT<29)return Result(0,0,"FEL7 requires Android 10+")
        if(!TegraFelNative.loaded)return Result(0,0,"FEL7 native library unavailable")
        if(aus.isEmpty())return Result(0,0,"FEL7 no captured pairs")
        val cache=HashMap<Int,Mapping>()
        val maps=HashMap<Long,Mapping?>()
        for(a in aus){
            val n=a.rpu
            var m:Mapping?=null
            if(n!=null){
                val r=TegraFelNative.residual(n)
                if(r!=null&&r.size>=2&&r[1] in 0..255){
                    val id=r[1]
                    if(r[0]==1){
                        cache.remove(id)
                        val p=TegraFelNative.mapping(n)
                        if(p!=null&&p.size==727&&r.size==6146){
                            m=Mapping(p,r.copyOfRange(2,r.size));cache[id]=m
                        }
                    }else if(r[0]==2)m=cache[id]
                }
            }
            maps[a.pts*1000L]=m
        }
        val bs=linkedMapOf<Long,Image>();val es=linkedMapOf<Long,Image>()
        var b:Decoder?=null;var e:Decoder?=null
        var received=0;var pairs=0;var missing=0;var failed=0
        var micros=0L;var changed=0L;var low=0L;var lastDigest=0L;var lastError=0L
        val begin=SystemClock.elapsedRealtime()
        try{
            val bl=Decoder(name,3840,2160,blCsd,aus.maxOf{it.bl.size});b=bl
            val el=Decoder(name,1920,1080,elCsd,aus.maxOf{it.el.size});e=el
            val deadline=SystemClock.elapsedRealtime()+30000
            fun drain(dec:Decoder,q:LinkedHashMap<Long,Image>,isEl:Boolean){
                while(q.size<4){
                    val img=dec.reader.acquireNextImage()?:break
                    q.put(img.timestamp,img)?.close()
                    if(isEl)received++
                }
            }
            var doneSince=0L
            while(SystemClock.elapsedRealtime()<deadline){
                drain(bl,bs,false);drain(el,es,true)
                for(t in bs.keys.intersect(es.keys)){
                    val bi=bs.remove(t)!!;val ei=es.remove(t)!!
                    try{
                        val m=maps[t]
                        if(m==null){missing++;continue}
                        val bh=bi.hardwareBuffer
                        if(bh==null){failed++;continue}
                        try{
                            val eh=ei.hardwareBuffer
                            if(eh==null){failed++;continue}
                            try{
                                val r=TegraFelNative.compose(bh,eh,m.coeffs,m.lut)
                                if(r==null||r.size!=5||r[0]!=0L){failed++;lastError=r?.getOrNull(0)?:-99L}
                                else{pairs++;micros+=r[1];changed+=r[2];low+=r[3];lastDigest=r[4]}
                            }finally{eh.close()}
                        }finally{bh.close()}
                    }finally{bi.close();ei.close()}
                }
                if(bs.size>=4&&es.size>=4){lastError=-30;break}
                if(bs.size<4)bl.step(aus,true)
                if(es.size<4)el.step(aus,false)
                if(bl.done&&el.done){
                    if(doneSince==0L)doneSince=SystemClock.elapsedRealtime()
                    if(SystemClock.elapsedRealtime()-doneSince>350)break
                }
                if(failed>=2)break
                Thread.sleep(1)
            }
            val avg=if(pairs>0)micros/1000.0/pairs else 0.0
            val fps=1000.0*pairs/(SystemClock.elapsedRealtime()-begin).coerceAtLeast(1L)
            val rate=java.lang.String.format(java.util.Locale.US,"%.1f fps %.1f ms",fps,avg)
            return Result(received,pairs,"FEL7 OFFSCREEN "+pairs+"/"+aus.size+" "+rate+"; changed "+changed+" low2 "+low+" hash "+lastDigest+"; missing RPU "+missing+" errors "+failed+"/"+lastError+"; DV OUT NOT ROUTED")
        }finally{
            bs.values.forEach{it.close()};es.values.forEach{it.close()}
            try{b?.close()}catch(_:Throwable){}
            try{e?.close()}catch(_:Throwable){}
        }
    }
}

@Keep
internal object TegraFelNative {
    val loaded=try{System.loadLibrary("dovi_bridge");System.loadLibrary("fel_gpu_probe");true}catch(_:Throwable){false}
    external fun residual(nal:ByteArray):IntArray?
    external fun mapping(nal:ByteArray):LongArray?
    external fun compose(bl:HardwareBuffer,el:HardwareBuffer,coeffs:LongArray,lut:IntArray):LongArray?
}
