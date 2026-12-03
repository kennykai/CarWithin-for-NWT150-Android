package com.github.carwithinforandroid.sources.screen;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.view.Surface;

import com.github.carwithinforandroid.core.FrameStats;
import com.github.carwithinforandroid.core.LogBus;
import com.github.carwithinforandroid.core.PhoneVideoSource;
import com.github.carwithinforandroid.core.VideoFrame;
import com.github.carwithinforandroid.sources.carlife.H264;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * 手机屏幕采集源。用 MediaProjection 抓屏，MediaCodec 编成 1024×480 H.264 Annex-B。
 * 对应官方极核 App 的「点击投屏 → 录制屏幕内容」行为。
 */
public final class ScreenCaptureSource implements PhoneVideoSource {

    private static final String TAG = "ScreenCapture";
    private static final int DENSITY = 160;

    private int width = 1024;
    private int height = 480;
    private int fps = 25;
    private int bitrate = 2_500_000;

    private MediaProjection projection;
    private VirtualDisplay.Callback displayCallback;
    private MediaCodec codec;
    private VirtualDisplay virtualDisplay;
    private Thread encoderThread;
    private volatile boolean running;
    private Callback callback;
    private byte[] pendingConfig;

    public void bind(MediaProjection projection) {
        this.projection = projection;
    }

    /** 应用车型配置：分辨率、帧率、码率。 */
    public void configure(int width, int height, int fps, int bitrateKbps) {
        this.width = width;
        this.height = height;
        this.fps = fps > 0 ? fps : 25;
        this.bitrate = bitrateKbps > 0 ? bitrateKbps * 1000 : 2_500_000;
    }

    @Override
    public void start(android.content.Context context, Callback callback) {
        if (projection == null) throw new IllegalStateException("尚未获得录屏授权");
        this.callback = callback;

        try {
            codec = createEncoder();
            Surface surface = codec.createInputSurface();
            codec.start();

            displayCallback = new VirtualDisplay.Callback() {
                @Override
                public void onStopped() {
                    LogBus.log("系统停止了录屏虚拟显示");
                }
            };
            virtualDisplay = projection.createVirtualDisplay(
                    "CarWithinCast", width, height, DENSITY,
                    android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface, displayCallback, null);

            running = true;
            encoderThread = new Thread(this::encodeLoop, "h264-encoder");
            encoderThread.start();
            callback.onState("SCREEN_CAPTURE_RUNNING");
            LogBus.log("屏幕采集已启动 " + width + "×" + height + "@" + fps + " " + (bitrate / 1000) + "kbps");
        } catch (Exception e) {
            releaseCodec();
            callback.onError(e);
            throw new IllegalStateException("启动屏幕采集失败：" + e.getMessage(), e);
        }
    }

    private void encodeLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            int index;
            try {
                index = codec.dequeueOutputBuffer(info, 200_000);
            } catch (Exception e) {
                if (running) notifyError(e);
                return;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                LogBus.log("编码器输出格式：" + codec.getOutputFormat());
                continue;
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER || index < 0) continue;

            byte[] data;
            ByteBuffer buffer = codec.getOutputBuffer(index);
            if (buffer == null) {
                codec.releaseOutputBuffer(index, false);
                continue;
            }
            try {
                data = new byte[info.size];
                buffer.position(info.offset);
                buffer.limit(info.offset + info.size);
                buffer.get(data);
            } finally {
                codec.releaseOutputBuffer(index, false);
            }

            boolean configFrame = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            if (configFrame) {
                pendingConfig = data;
                continue;
            }
            boolean keyframe = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            byte[] accessUnit = buildAccessUnit(data, keyframe);
            if (accessUnit == null) continue;
            FrameStats.get().onEncoded(accessUnit.length);
            if (callback != null) callback.onFrame(new VideoFrame(accessUnit, System.currentTimeMillis(), keyframe));
        }
    }

    /** 规范成 00 00 00 01 开头的 Annex-B。每个关键帧都带上 SPS/PPS，仪表才能开始解码。 */
    private byte[] buildAccessUnit(byte[] data, boolean keyframe) {
        byte[] payload = normalize(H264.toAnnexB(data));
        if (payload == null) return null;
        boolean hasSps = payload.length > 4 && (payload[4] & 0x1f) == H264.NAL_SPS;
        if (keyframe && pendingConfig != null && !hasSps) {
            byte[] config = normalize(H264.toAnnexB(pendingConfig));
            if (config != null) {
                ByteArrayOutputStream merged = new ByteArrayOutputStream(config.length + payload.length);
                merged.write(config, 0, config.length);
                merged.write(payload, 0, payload.length);
                payload = merged.toByteArray();
            }
        }
        return payload;
    }

    private static byte[] normalize(byte[] payload) {
        if (payload == null || payload.length < 5) return null;
        if (startsWith4(payload, 0)) return payload;
        if (startsWith3(payload, 0)) {
            byte[] normalized = new byte[payload.length + 1];
            System.arraycopy(payload, 0, normalized, 1, payload.length);
            return normalized;
        }
        return null;
    }

    /** 仪表报出真实尺寸后重开采集。不能停掉 MediaProjection，否则要重新授权。 */
    public void restart(int newWidth, int newHeight) {
        int w = newWidth & ~1;
        int h = newHeight % 2 == 0 ? newHeight : newHeight + 1;
        if (w == width && h == height && running) {
            requestKeyFrame();
            return;
        }
        LogBus.log("按仪表尺寸重启录屏 " + w + "×" + h);
        running = false;
        Thread thread = encoderThread;
        if (thread != null) {
            try {
                thread.join(1200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        encoderThread = null;
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        releaseCodec();
        pendingConfig = null;
        width = w;
        height = h;
        start(null, callback);
    }

    public void requestKeyFrame() {
        MediaCodec encoder = codec;
        if (encoder == null) return;
        Bundle params = new Bundle();
        params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        try {
            encoder.setParameters(params);
        } catch (Exception ignored) {
            // 部分机型不支持中途请求关键帧，下一秒的周期 I 帧仍会到来
        }
    }

    private MediaCodec createEncoder() throws Exception {
        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            encoder.configure(videoFormat(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return encoder;
        } catch (Exception first) {
            encoder.release();
            LogBus.log("Baseline 编码档不可用，改用默认档：" + first.getMessage());
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(videoFormat(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return encoder;
        }
    }

    private MediaFormat videoFormat(boolean baseline) {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
        if (baseline) {
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31);
        }
        return format;
    }

    private static boolean startsWith4(byte[] data, int offset) {
        return offset + 4 <= data.length && data[offset] == 0 && data[offset + 1] == 0
                && data[offset + 2] == 0 && data[offset + 3] == 1;
    }

    private static boolean startsWith3(byte[] data, int offset) {
        return offset + 3 <= data.length && data[offset] == 0 && data[offset + 1] == 0
                && data[offset + 2] == 1;
    }

    private void notifyError(Throwable error) {
        if (callback != null) callback.onError(error);
        LogBus.log("编码线程异常：" + error.getMessage());
    }

    @Override
    public void stop() {
        running = false;
        Thread thread = encoderThread;
        if (thread != null) {
            try {
                thread.join(1200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        encoderThread = null;
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        releaseCodec();
        if (projection != null) {
            try {
                projection.stop();
            } catch (Exception ignored) {
                // 授权已失效时无需强行停止
            }
            projection = null;
        }
        LogBus.log("屏幕采集已停止");
    }

    private void releaseCodec() {
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception ignored) {
            }
            try {
                codec.release();
            } catch (Exception ignored) {
            }
            codec = null;
        }
    }

    @Override
    public String status() {
        return running ? "SCREEN_CAPTURE_RUNNING" : "SCREEN_CAPTURE_IDLE";
    }
}
