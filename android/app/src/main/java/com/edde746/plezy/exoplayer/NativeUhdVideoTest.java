package com.edde746.plezy.exoplayer;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Experimental video-only direct-play path. No alternate decoder or audio output. */
public final class NativeUhdVideoTest {
    public interface Listener {
        void prepared(int width, int height, long durationMs, String codec, boolean hdr);
        void frame(long positionMs, boolean first);
        void ended(long positionMs);
        void failed(String reason);
    }
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SurfaceHolder holder;
    private final String uri;
    private final Map<String,String> headers;
    private final Listener listener;
    private final AtomicLong seek = new AtomicLong(-1);
    private final AtomicLong seekSerial = new AtomicLong();
    private final AtomicLong lastSeekNs = new AtomicLong();
    private final ArrayList<Runnable> closeCallbacks = new ArrayList<>();
    private volatile boolean closed, paused;
    private boolean finished;
    private Thread worker;
    private final long startUs;

    public NativeUhdVideoTest(SurfaceHolder holder, String uri, Map<String,String> headers,
                              long startMs, boolean autoPlay, Listener listener) {
        this.holder=holder; this.uri=uri;
        this.headers=headers==null?Collections.emptyMap():headers;
        this.startUs=Math.max(0,startMs)*1000; this.paused=!autoPlay; this.listener=listener;
    }
    public synchronized void start() {
        if (worker!=null || closed) return;
        worker=new Thread(this::run,"Shining-native-4k");
        worker.start();
    }
    public void setPaused(boolean value) { paused=value; }
    public void seekTo(long positionMs) {
        lastSeekNs.set(System.nanoTime());
        seekSerial.incrementAndGet();
        seek.set(Math.max(0,positionMs)*1000);
    }

    /** Collapse a fast-forward burst rather than flushing the hardware per remote repeat. */
    private long takeLatestSeek() throws InterruptedException {
        final long deadline=System.nanoTime()+250_000_000L;
        while(!closed && System.nanoTime()<deadline &&
              System.nanoTime()-lastSeekNs.get()<80_000_000L) Thread.sleep(10);
        return seek.getAndSet(-1);
    }
    public synchronized void close(Runnable onClosed) {
        closed=true;
        if(onClosed!=null) {
            if(finished || worker==null) main.post(onClosed);
            else closeCallbacks.add(onClosed);
        }
        if(worker!=null) worker.interrupt();
    }
    private void post(Runnable r) { main.post(()->{if(!closed)r.run();}); }

    private void run() {
        MediaExtractor extractor=null;
        MediaCodec decoder=null;
        try {
            long deadline=System.nanoTime()+5_000_000_000L;
            Surface surface=holder.getSurface();
            while(!closed && (surface==null || !surface.isValid()) && System.nanoTime()<deadline){
                Thread.sleep(25); surface=holder.getSurface();
            }
            if(closed)return;
            if(surface==null || !surface.isValid()) throw new IllegalStateException("Output surface unavailable");
            extractor=new MediaExtractor();
            // Preserve Plex's URI (including any query token) and HTTP authentication headers.
            extractor.setDataSource(uri,headers);
            if(closed)return;
            MediaFormat format=null;
            for(int n=0;n<extractor.getTrackCount();n++){
                MediaFormat f=extractor.getTrackFormat(n);
                if("video/hevc".equals(f.getString(MediaFormat.KEY_MIME)) &&
                   f.getInteger(MediaFormat.KEY_WIDTH)>=3800){
                    format=f; extractor.selectTrack(n); break;
                }
            }
            if(format==null)throw new IllegalArgumentException("Native test requires 4K HEVC; Dolby Vision not validated");
            final int w=format.getInteger(MediaFormat.KEY_WIDTH);
            final int h=format.getInteger(MediaFormat.KEY_HEIGHT);
            final long duration=format.containsKey(MediaFormat.KEY_DURATION)?format.getLong(MediaFormat.KEY_DURATION)/1000:0;
            final boolean hdr=format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)
                && format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)==MediaFormat.COLOR_TRANSFER_ST2084;
            String hardware=null;
            for(MediaCodecInfo info:new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()){
                if(info.isEncoder())continue;
                if(Build.VERSION.SDK_INT>=29 && !info.isHardwareAccelerated())continue;
                String lower=info.getName().toLowerCase(Locale.ROOT);
                if(lower.startsWith("omx.google.")||lower.startsWith("c2.android.")||lower.contains("software"))continue;
                try{
                    if(info.getCapabilitiesForType("video/hevc").isFormatSupported(format)){
                        hardware=info.getName();break;
                    }
                }catch(IllegalArgumentException ignored){}
            }
            if(hardware==null)throw new IllegalStateException("No hardware HEVC decoder");
            if(closed)return;
            decoder=MediaCodec.createByCodecName(hardware);
            decoder.configure(format,surface,null,0);
            decoder.start();
            final String codec=hardware;
            post(()->listener.prepared(w,h,duration,codec,hdr));
            long target=startUs;
            if(target>0)extractor.seekTo(target,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            long basePts=Long.MIN_VALUE, baseNs=0, lastPos=target/1000, lastReportNs=0;
            boolean inputEnd=false,outputEnd=false,first=true,preview=true;
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            long activeSeekSerial=0;
            while(!closed && surface.isValid()){
                if(seek.get()>=0){
                    long requested=takeLatestSeek();
                    if(closed)break;
                    if(requested>=0){
                        // Reinitialize only the video decoder on seek. A repeated early flush can
                        // leave vendor HEVC decoders without codec-specific data. Retain the same
                        // Surface and HDMI mode; configure resubmits the original CSD.
                        decoder.stop();
                        decoder.release();
                        decoder=null;
                        // Absorb a newer request arriving during decoder teardown, if present.
                        if(seek.get()>=0){
                            long newer=takeLatestSeek();
                            if(newer>=0)requested=newer;
                        }
                        if(closed)break;
                        activeSeekSerial=seekSerial.get();
                        extractor.seekTo(requested,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        if(closed)break;
                        decoder=MediaCodec.createByCodecName(codec);
                        decoder.configure(format,surface,null,0);
                        decoder.start();
                        target=requested;inputEnd=false;outputEnd=false;basePts=Long.MIN_VALUE;
                        first=true;preview=true;lastPos=requested/1000;lastReportNs=0;
                        // If another jump arrived during network seek, don't feed obsolete frames.
                        if(seek.get()>=0)continue;
                    }
                }
                if(outputEnd)break;
                if(paused && !preview){
                    basePts=Long.MIN_VALUE;
                    Thread.sleep(15);continue;
                }
                if(!inputEnd){
                    int in=decoder.dequeueInputBuffer(5000);
                    if(in>=0){
                        ByteBuffer b=decoder.getInputBuffer(in);
                        if(b==null)throw new IllegalStateException("Input buffer unavailable");
                        b.clear();
                        int size=extractor.readSampleData(b,0);
                        if(size<0){
                            decoder.queueInputBuffer(in,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnd=true;
                        }else{
                            decoder.queueInputBuffer(in,0,size,extractor.getSampleTime(),0);
                            extractor.advance();
                        }
                    }
                }
                int out=decoder.dequeueOutputBuffer(info,5000);
                if(out<0)continue;
                outputEnd=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
                boolean render=info.size>0 && (info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)==0
                    && info.presentationTimeUs>=target;
                if(!render){decoder.releaseOutputBuffer(out,false);continue;}
                if(basePts==Long.MIN_VALUE){
                    basePts=info.presentationTimeUs; baseNs=System.nanoTime()+30_000_000L;
                }
                long presentationNs=baseNs+(info.presentationTimeUs-basePts)*1000L;
                while(!closed && !paused && seek.get()<0 && presentationNs-System.nanoTime()>35_000_000L)Thread.sleep(5);
                if(closed || seek.get()>=0){
                    decoder.releaseOutputBuffer(out,false);continue;
                }
                // Never schedule a backlog of late frames. Anchor again after a network stall.
                if(System.nanoTime()-presentationNs>150_000_000L){
                    basePts=info.presentationTimeUs; baseNs=System.nanoTime();
                    presentationNs=baseNs;
                }
                // A seek preview should be visible immediately, while subsequent frames
                // retain the movie's source timestamps and ordinary pacing.
                decoder.releaseOutputBuffer(out,first?System.nanoTime():Math.max(presentationNs,System.nanoTime()));
                lastPos=info.presentationTimeUs/1000;
                long now=System.nanoTime();
                if(first || preview || now-lastReportNs>=200_000_000L){
                    final long pos=lastPos; final boolean initial=first;
                    final long serial=activeSeekSerial;
                    post(()->{
                        if(serial==seekSerial.get() && seek.get()<0)listener.frame(pos,initial);
                    });
                    lastReportNs=now;
                }
                first=false;preview=false;
            }
            if(!closed){
                if(!outputEnd)throw new IllegalStateException("Output surface lost");
                final long end=duration>0 && Math.abs(duration-lastPos)<1000?duration:lastPos;
                post(()->listener.ended(end));
            }
        } catch(Exception e){
            // Do not expose authenticated URLs or exception messages containing them.
            if(!closed)post(()->listener.failed("Native 4K video test failed ("+e.getClass().getSimpleName()+")"));
        }finally{
            if(decoder!=null){
                try{decoder.stop();}catch(Exception ignored){}
                try{decoder.release();}catch(Exception ignored){}
            }
            if(extractor!=null)try{extractor.release();}catch(Exception ignored){}
            synchronized(this){finished=true;for(Runnable r:closeCallbacks)main.post(r);closeCallbacks.clear();}
        }
    }
}
