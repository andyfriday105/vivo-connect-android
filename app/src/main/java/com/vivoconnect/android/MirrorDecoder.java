package com.vivoconnect.android;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.view.Surface;

import com.vivoconnect.android.protocol.MirrorProtocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * H.264 / H.265 Annex-B -> MediaCodec -> SurfaceView decoder.
 * Handles SPS/PPS/VPS codec-specific data, IDR gating, resolution/rotation changes
 * and keyframe requests via a callback to the /mirror/control channel.
 */
public final class MirrorDecoder {
    private static final long KEYFRAME_RETRY_MS = 2500L;
    private static final byte[] START = {0, 0, 0, 1};

    public interface Callback {
        void onLog(String line);
        void onResolution(int width, int height);
        void onNeedKeyFrame();
    }

    private volatile Surface surface;
    private final Callback callback;
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>(16);
    private volatile boolean running;
    private volatile int videoWidth = 720;
    private volatile int videoHeight = 1280;
    private Thread thread;

    private MediaCodec codec;
    private String configuredCodec = "";
    private volatile boolean waitingForKeyFrame = true;
    private long lastKeyFrameRequestAt = 0L;
    private byte[] cachedSps;
    private byte[] cachedPps;
    private byte[] cachedVps;
    // Frame accounting for the periodic "镜像统计" log line (separates network vs decode limits).
    private final AtomicLong droppedWindow = new AtomicLong();
    private final AtomicLong droppedTotal = new AtomicLong();
    private long statFramesIn, statBytesIn, statFramesOut, statWindowAt;

    public MirrorDecoder(Surface surface, Callback callback) {
        this.surface = surface;
        this.callback = callback;
    }

    public void setVideoSize(int w, int h) {
        if (w > 0 && h > 0) {
            this.videoWidth = w;
            this.videoHeight = h;
        }
    }

    /** Replace the target surface after rotation / full-screen transition and reconfigure codec. */
    public void replaceSurface(Surface newSurface) {
        if (newSurface == null) return;
        if (surface == newSurface) return;
        surface = newSurface;
        releaseCodec();
        waitingForKeyFrame = true;
        callback.onLog("目标 Surface 已更换，等待下一个关键帧重建解码器");
    }

    /** Surface destroyed (rotation / leaving full-screen): stop outputting to the stale surface. */
    public void detachSurface() {
        surface = null;
        releaseCodec();
        waitingForKeyFrame = true;
        callback.onLog("目标 Surface 已销毁，解码器已暂停并等待重建");
    }

    public int getVideoWidth() { return videoWidth; }
    public int getVideoHeight() { return videoHeight; }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "vivo-mirror-decoder");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        queue.clear();
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
        releaseCodec();
    }

    public void offer(byte[] annexB) {
        if (!running || annexB == null || annexB.length < 4) return;
        if (!queue.offer(annexB)) {
            queue.poll();
            queue.offer(annexB); // keep newest frame for low latency
            droppedWindow.incrementAndGet();
            droppedTotal.incrementAndGet();
            // A dropped frame breaks the reference chain: the decoder can only resync on an IDR.
            waitingForKeyFrame = true;
        }
    }

    private void loop() {
        long startNs = System.nanoTime();
        try {
            while (running) {
                byte[] raw;
                try {
                    raw = queue.poll(300, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
                if (raw == null) continue;
                byte[] annexB = MirrorProtocol.extractAnnexBPayload(raw);
                if (annexB == null) continue;
                MirrorProtocol.NaluInfo info = MirrorProtocol.parseNalus(annexB, configuredCodec);
                if (!info.hasVcl) {
                    // Codec-config-only packet (SPS/PPS/VPS): cache and continue.
                    cacheConfig(info);
                    continue;
                }
                cacheConfig(info);
                if (surface == null) {
                    // No valid Surface yet (rotating / entering full-screen); wait for replaceSurface.
                    waitingForKeyFrame = true;
                    continue;
                }
                boolean configChanged = ensureConfigured(info);
                if (codec == null) continue;
                // A freshly (re)configured MediaCodec still needs an IDR picture; only
                // an actual IDR frame clears the waiting flag.
                if (info.hasIdr) waitingForKeyFrame = false;
                if (waitingForKeyFrame) {
                    long now = System.currentTimeMillis();
                    if (now - lastKeyFrameRequestAt >= KEYFRAME_RETRY_MS) {
                        lastKeyFrameRequestAt = now;
                        callback.onNeedKeyFrame();
                    }
                    continue;
                }
                byte[] payload = injectCachedConfig(annexB, info);
                statFramesIn++;
                statBytesIn += payload.length;
                if (!queueInput(payload, (System.nanoTime() - startNs) / 1000L)) {
                    resetCodec("解码输入队列异常，等待下一关键帧");
                    waitingForKeyFrame = true;
                }
                maybeLogStats();
            }
        } finally {
            releaseCodec();
        }
    }

    /** Periodic decode-pipeline accounting so network vs decode limits can be told apart on-device. */
    private void maybeLogStats() {
        long now = System.currentTimeMillis();
        if (statWindowAt == 0) {
            statWindowAt = now;
            return;
        }
        if (now - statWindowAt < 5000) return;
        long dt = now - statWindowAt;
        long drops = droppedWindow.getAndSet(0);
        long fpsIn = statFramesIn * 1000 / dt;
        long fpsOut = statFramesOut * 1000 / dt;
        long kbps = statBytesIn * 8 / dt;
        callback.onLog(String.format(Locale.US, "镜像统计: 入 %d 帧/s (%d kbps) 出 %d 帧/s 丢帧 %d (累计 %d)",
                fpsIn, kbps, fpsOut, drops, droppedTotal.get()));
        statFramesIn = 0;
        statBytesIn = 0;
        statFramesOut = 0;
        statWindowAt = now;
    }

    private void cacheConfig(MirrorProtocol.NaluInfo info) {
        if (info.sps != null) cachedSps = info.sps;
        if (info.pps != null) cachedPps = info.pps;
        if (info.vps != null) cachedVps = info.vps;
    }

    /** Returns true when the codec was (re)created and requires an IDR frame. */
    private boolean ensureConfigured(MirrorProtocol.NaluInfo info) {
        String wantCodec = info.codec;
        byte[] csd0 = null;
        byte[] csd1 = null;
        if (MirrorProtocol.CODEC_HEVC.equals(wantCodec)) {
            csd0 = MirrorProtocol.buildHvcC(cachedVps, cachedSps, cachedPps);
            if (csd0 != null) csd1 = cachedVps;
        } else {
            csd0 = MirrorProtocol.buildAvcC(cachedSps, cachedPps);
        }
        boolean configReady = csd0 != null;
        boolean needRebuild = codec == null
            || !wantCodec.equals(configuredCodec)
            || (configReady && !Arrays.equals(csd0, currentCsd0));

        if (!needRebuild) return false;
        releaseCodec();
        try {
            MediaFormat fmt = MediaFormat.createVideoFormat(wantCodec, videoWidth, videoHeight);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024);
            if (configReady) {
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd0));
                if (csd1 != null) fmt.setByteBuffer("csd-1", ByteBuffer.wrap(csd1));
            }
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0); // realtime
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE);
            }
            codec = pickDecoder(wantCodec);
            configuredCodec = wantCodec;
            currentCsd0 = csd0;
            codec.configure(fmt, surface, null, 0);
            codec.start();
            waitingForKeyFrame = !info.hasIdr;
            callback.onLog("解码器已配置: " + wantCodec + " " + videoWidth + "x" + videoHeight
                + " [" + (isHardwareName(codec.getName()) ? "硬解" : "软解") + " " + codec.getName() + "]"
                + (configReady ? " (含 SPS/PPS" + (cachedVps != null ? "/VPS" : "") + ")" : " (等待 SPS/PPS)"));
            return true;
        } catch (Exception e) {
            callback.onLog("MediaCodec 配置失败 (" + wantCodec + "): " + e.getMessage());
            releaseCodec();
            return false;
        }
    }

    private byte[] currentCsd0;

    /**
     * Prefer a hardware-accelerated decoder (MediaCodecList scan); software codecs
     * like c2.android.* cannot keep up with 1080p-class mirror streams and turn the
     * mirror into a slideshow. Falls back to createDecoderByType on any problem.
     */
    private MediaCodec pickDecoder(String mime) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            MediaCodecInfo fallback = null;
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                boolean supports = false;
                for (String t : info.getSupportedTypes()) {
                    if (t.equalsIgnoreCase(mime)) { supports = true; break; }
                }
                if (!supports) continue;
                if (isHardwareName(info.getName())) {
                    return MediaCodec.createByCodecName(info.getName());
                }
                if (fallback == null) fallback = info;
            }
            if (fallback != null) return MediaCodec.createByCodecName(fallback.getName());
        } catch (Exception e) {
            callback.onLog("解码器枚举失败，回退默认选择: " + e.getMessage());
        }
        return MediaCodec.createDecoderByType(mime);
    }

    /** Hardware decoders are vendor-named (c2.qti.*, c2.exynos.*, omx.qcom.*); c2.android.* / google.* are software. */
    private static boolean isHardwareName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        return !n.contains("android") && !n.contains("google") && !n.contains(".sw.") && !n.endsWith(".sw");
    }

    private byte[] injectCachedConfig(byte[] annexB, MirrorProtocol.NaluInfo info) {
        if (!info.hasIdr) return annexB;
        if ((info.sps != null && info.pps != null) || cachedSps == null || cachedPps == null) return annexB;
        ByteArrayOutputStream out = new ByteArrayOutputStream(annexB.length + cachedSps.length + cachedPps.length + 16);
        if (cachedVps != null) {
            out.write(START, 0, 4);
            out.write(cachedVps, 0, cachedVps.length);
        }
        out.write(START, 0, 4);
        out.write(cachedSps, 0, cachedSps.length);
        out.write(START, 0, 4);
        out.write(cachedPps, 0, cachedPps.length);
        out.write(annexB, 0, annexB.length);
        return out.toByteArray();
    }

    private boolean queueInput(byte[] data, long ptsUs) {
        try {
            int idx = codec.dequeueInputBuffer(200_000);
            if (idx < 0) return true;
            ByteBuffer buf = codec.getInputBuffer(idx);
            if (buf == null) return false;
            buf.clear();
            buf.put(data);
            codec.queueInputBuffer(idx, 0, data.length, ptsUs, 0);
            drainOutput();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void drainOutput() {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (running && codec != null) {
            int idx;
            try { idx = codec.dequeueOutputBuffer(bi, 0); } catch (Exception e) { return; }
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat out = codec.getOutputFormat();
                int w = out.getInteger(MediaFormat.KEY_WIDTH);
                int h = out.getInteger(MediaFormat.KEY_HEIGHT);
                if (w > 0 && h > 0 && (w != videoWidth || h != videoHeight)) {
                    videoWidth = w;
                    videoHeight = h;
                    callback.onResolution(w, h);
                    callback.onLog("视频分辨率变化: " + w + "x" + h);
                }
            } else if (idx >= 0) {
                try {
                    codec.releaseOutputBuffer(idx, true);
                    statFramesOut++;
                } catch (Exception ignored) { /* stale surface */ }
                if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        }
    }

    private void resetCodec(String reason) {
        releaseCodec();
        waitingForKeyFrame = true;
        callback.onLog(reason);
    }

    private void releaseCodec() {
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) {}
            try { codec.release(); } catch (Exception ignored) {}
            codec = null;
        }
        currentCsd0 = null;
    }
}
