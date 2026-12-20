package org.shining.sidebandprobe;

import android.app.Activity;
import android.os.Bundle;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.graphics.Color;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ProbeActivity extends Activity {
    private final AtomicBoolean started = new AtomicBoolean();
    private TextView status, detail;
    private volatile boolean cancelled;
    private static final String HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC;
    private static final String TUNNEL = MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback;
    private static final AudioAttributes ATTR = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .setFlags(AudioAttributes.FLAG_HW_AV_SYNC).build();

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(5894);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(48, 24, 48, 24);
        panel.setBackgroundColor(Color.BLACK);
        status = label("Checking Shield hardware…", 32);
        detail = label("This silent test does not change your settings.", 17);
        panel.addView(status);
        panel.addView(detail);
        root.addView(panel, new FrameLayout.LayoutParams(-1, -1));
        // Keep SurfaceView attached: tunneled MediaCodec requires a real native window.
        setContentView(root);
        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder holder) {
                if (started.compareAndSet(false, true)) {
                    new Thread(() -> runProbe(holder.getSurface()), "sideband-probe").start();
                }
            }
            public void surfaceChanged(SurfaceHolder holder,int f,int w,int h) {}
            public void surfaceDestroyed(SurfaceHolder holder) { cancelled = true; }
        });
    }

    private TextView label(String text, int size) {
        TextView v = new TextView(this);
        v.setText(text); v.setTextColor(Color.WHITE); v.setTextSize(size);
        v.setGravity(Gravity.CENTER); v.setPadding(0, 12, 0, 12);
        return v;
    }

    private static boolean main10(MediaCodecInfo.CodecCapabilities c) {
        for (MediaCodecInfo.CodecProfileLevel p : c.profileLevels) {
            if (p.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                p.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                p.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus) return true;
        }
        return false;
    }

    private static List<String> hevcCandidates() {
        List<String> names = new ArrayList<>();
        for (MediaCodecInfo c : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
            if (c.isEncoder() || !c.isHardwareAccelerated()) continue;
            try {
                MediaCodecInfo.CodecCapabilities caps = c.getCapabilitiesForType(HEVC);
                if (caps.isFeatureSupported(TUNNEL) && main10(caps)
                    && caps.getVideoCapabilities().areSizeAndRateSupported(3840,2160,23.976)) {
                    names.add(c.getName());
                }
            } catch (RuntimeException ignored) {}
        }
        return names;
    }

    private boolean canConfigure(Surface surface, String decoder, int encoding, int rate, int mask) {
        if (cancelled || !surface.isValid()) return false;
        AudioTrack track = null;
        MediaCodec codec = null;
        try {
            AudioFormat audio = new AudioFormat.Builder().setEncoding(encoding)
                    .setSampleRate(rate).setChannelMask(mask).build();
            if (!AudioTrack.isDirectPlaybackSupported(audio, ATTR)) return false;
            AudioManager audioManager = (AudioManager)getSystemService(AUDIO_SERVICE);
            int session = audioManager.generateAudioSessionId();
            if (session <= 0) return false;
            track = new AudioTrack.Builder().setAudioAttributes(ATTR)
                    .setAudioFormat(audio).setSessionId(session)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(262144).build();
            if (track.getState() != AudioTrack.STATE_INITIALIZED ||
                    track.getAudioSessionId() != session) return false;
            if (track.getAudioFormat() != encoding) return false;
            MediaFormat video = MediaFormat.createVideoFormat(HEVC,3840,2160);
            video.setInteger(MediaFormat.KEY_PROFILE,MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
            video.setFloat(MediaFormat.KEY_FRAME_RATE,23.976f);
            video.setInteger(MediaFormat.KEY_COLOR_STANDARD,MediaFormat.COLOR_STANDARD_BT2020);
            video.setInteger(MediaFormat.KEY_COLOR_TRANSFER,MediaFormat.COLOR_TRANSFER_ST2084);
            video.setInteger(MediaFormat.KEY_COLOR_RANGE,MediaFormat.COLOR_RANGE_LIMITED);
            video.setInteger(MediaFormat.KEY_AUDIO_SESSION_ID,session);
            video.setFeatureEnabled(TUNNEL,true);
            codec = MediaCodec.createByCodecName(decoder);
            codec.configure(video,surface,null,0);
            codec.start();
            return !cancelled;
        } catch (Exception failure) {
            android.util.Log.i("SidebandProbe", "Rejected configuration: "+decoder+" encoding="+encoding+" rate="+rate+" mask="+mask, failure);
            return false;
        } finally {
            if (codec != null) { try { codec.release(); } catch (Exception ignored) {} }
            if (track != null) { try { track.release(); } catch (Exception ignored) {} }
        }
    }

    private boolean tryAudio(Surface surface, List<String> decoders, int encoding) {
        for (String decoder : decoders) {
            for (int rate : new int[]{48000, 96000, 192000}) {
                for (int mask : new int[]{AudioFormat.CHANNEL_OUT_7POINT1_SURROUND,AudioFormat.CHANNEL_OUT_5POINT1}) {
                    if (canConfigure(surface,decoder,encoding,rate,mask)) return true;
                    if (cancelled) return false;
                }
            }
        }
        return false;
    }

    private void runProbe(Surface surface) {
        boolean codec = false, truehd = false, dts = false;
        try {
            List<String> names = hevcCandidates();
            codec = !names.isEmpty();
            if (codec) {
                // Codec and compressed track are opened together; no audio is played.
                truehd = tryAudio(surface,names,AudioFormat.ENCODING_DOLBY_TRUEHD);
                dts = tryAudio(surface,names,AudioFormat.ENCODING_DTS_HD);
            }
        } catch (RuntimeException e) {
            android.util.Log.w("SidebandProbe","Capability probe failed",e);
        }
        final boolean videoOk = codec, truehdOk = truehd, dtsOk = dts;
        if (cancelled) return;
        runOnUiThread(() -> {
            if (cancelled) return;
            boolean ok = videoOk && truehdOk && dtsOk;
            status.setText(ok ? "PASS — configuration accepted" : "NOT CONFIRMED");
            status.setTextColor(ok ? 0xff75e2ac : 0xffffd27a);
            detail.setText("4K Main10 tunnel: " + (videoOk?"YES":"NO") +
                "\nTrueHD + tunnel: " + (truehdOk?"YES":"NOT CONFIRMED") +
                "\nDTS-HD + tunnel: " + (dtsOk?"YES":"NOT CONFIRMED") +
                "\n\nConfiguration only — actual sideband, HDMI and bitstream playback not measured.");
        });
    }
    @Override protected void onDestroy() { cancelled = true; super.onDestroy(); }
}