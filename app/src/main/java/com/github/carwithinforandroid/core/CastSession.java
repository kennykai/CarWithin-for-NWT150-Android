package com.github.carwithinforandroid.core;

import android.content.Context;
import android.media.projection.MediaProjection;

import com.github.carwithinforandroid.outputs.honda.HondaOutput;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoOutput;
import com.github.carwithinforandroid.sources.carlife.CarLifePhoneSource;
import com.github.carwithinforandroid.sources.screen.ScreenCaptureSource;
import com.github.carwithinforandroid.sources.screen.TestPatternSource;

import java.util.concurrent.atomic.AtomicBoolean;

/** 单例投屏会话：按车型配置串联采集源（录屏或测试图）、极核输出与界面状态。 */
public final class CastSession {

    private static final CastSession INSTANCE = new CastSession();

    private final CastEngine engine = new CastEngine();
    private final ScreenCaptureSource screenSource = new ScreenCaptureSource();
    private DashboardOutput output = new HondaOutput();
    private final AtomicBoolean active = new AtomicBoolean(false);

    private PhoneVideoSource currentSource;
    private VehicleProfile profile;
    private int testPattern = TestPatternSource.PATTERN_NONE;
    private Thread worker;
    private Listener listener;

    private CastSession() {
    }

    public static CastSession get() {
        return INSTANCE;
    }

    public interface Listener {
        void onChanged();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** 注册本地预览帧旁路（不需要仪表在线，CarLife 收到的帧会先走这里）。 */
    public void setFrameTap(CastEngine.FrameTap tap) {
        engine.setFrameTap(tap);
    }

    /** 应用车型配置与测试图设置；仅在空闲时生效。 */
    public void configure(Context context) {
        if (active.get()) return;
        profile = VehicleProfile.load(context);
        testPattern = VehicleProfile.testPattern(context);
        output = createOutput(profile);
        configureOutput(output, profile);
        screenSource.configure(profile.width, profile.height, profile.fps, profile.bitrateKbps);
    }

    /** 用手机屏幕采集启动投屏。 */
    public void start(Context context, MediaProjection projection, Listener listener) {
        if (active.get()) return;
        if (listener != null) this.listener = listener;
        if (profile == null) configure(context);
        if (projection == null) {
            LogBus.log("未获得录屏授权，无法开始屏幕投屏");
            return;
        }
        screenSource.bind(projection);
        currentSource = screenSource;
        engine.setOutputSize(profile.width, profile.height, profile.fps);
        begin(context, "屏幕采集");
    }

    /** 用 CarLife 车机端来源启动投屏：接收 Car+ 推出的 H.264，不需要录屏授权。 */
    public void startCarLife(Context context, Listener listener) {
        if (active.get()) return;
        if (listener != null) this.listener = listener;
        if (profile == null) configure(context);
        // 画布尺寸必须用 CarLife 的标准值 848x480，不能用极核的 1024x480：
        // CarLife 的 VIDEO_INIT 只认白名单画布，传 1024x480 大概率协商不成、收不到帧。
        currentSource = new CarLifePhoneSource(CarLifePhoneSource.CARLIFE_WIDTH,
                CarLifePhoneSource.CARLIFE_HEIGHT, CarLifePhoneSource.CARLIFE_FPS);
        // 申报尺寸跟着真实画布走，仪表才不会按 1024×480 去解 848×480 的流。
        engine.setOutputSize(CarLifePhoneSource.CARLIFE_WIDTH,
                CarLifePhoneSource.CARLIFE_HEIGHT, CarLifePhoneSource.CARLIFE_FPS);
        begin(context, "CarLife 车机端 " + CarLifePhoneSource.CARLIFE_WIDTH + "x"
                + CarLifePhoneSource.CARLIFE_HEIGHT + "@" + CarLifePhoneSource.CARLIFE_FPS);
    }

    /** 用测试图启动投屏，不需要录屏授权。 */
    public void startTest(Context context, Listener listener) {
        if (active.get()) return;
        if (listener != null) this.listener = listener;
        if (profile == null) configure(context);
        int pattern = testPattern == TestPatternSource.PATTERN_NONE
                ? TestPatternSource.PATTERN_BARS : testPattern;
        currentSource = new TestPatternSource(pattern, profile.width, profile.height,
                profile.fps, profile.bitrateKbps);
        engine.setOutputSize(profile.width, profile.height, profile.fps);
        begin(context, "测试图 " + TestPatternSource.patternName(pattern));
    }

    private static DashboardOutput createOutput(VehicleProfile profile) {
        if (profile != null && profile.transport == VehicleProfile.TRANSPORT_HONDA_PXC) {
            return new HondaOutput();
        }
        return new ZeehoOutput();
    }

    private static void configureOutput(DashboardOutput output, VehicleProfile profile) {
        if (output instanceof HondaOutput) {
            ((HondaOutput) output).configure(profile);
        } else if (output instanceof ZeehoOutput) {
            ((ZeehoOutput) output).configure(profile);
        }
    }

    private void begin(Context context, String sourceLabel) {
        engine.attach(currentSource, output);
        // 采集源自己失败（典型：CarLife 等端口 30s 超时）时自动收尾，
        // 否则 active 一直为 true，按钮全部禁用，用户只能干看着没法重试。
        engine.setFatalHandler(this::finishOnFailure);
        active.set(true);
        FrameStats.get().reset();
        LogBus.log("开始投屏协商（" + sourceLabel + " → " + profile.shortLabel() + "）");
        if (!profile.implemented) {
            LogBus.log("注意：该车型输出协议尚未实现，当前只保留参数，可能不出画");
        } else if (profile.transport == VehicleProfile.TRANSPORT_HONDA_PXC) {
            LogBus.log("输出栈：五羊本田 PXC（10922/10921/10920）");
        }
        worker = new Thread(() -> {
            try {
                engine.start(context.getApplicationContext());
                LogBus.log("投屏已启动");
            } catch (Throwable e) {
                LogBus.log("投屏启动失败：" + e.getMessage());
            } finally {
                notifyChanged();
            }
        }, "cast-session");
        worker.setDaemon(true);
        worker.start();
        notifyChanged();
    }

    public void stop() {
        if (!active.get()) return;
        active.set(false);
        engine.stop();
        worker = null;
        currentSource = null;
        LogBus.log("投屏已停止");
        notifyChanged();
    }

    /**
     * 采集源致命失败后的收尾：在独立线程里做，避免在采集线程内部 join 自己。
     * 结束后 active 归 false，界面按钮恢复可用，用户可直接重试。
     */
    private void finishOnFailure() {
        Thread t = new Thread(() -> {
            if (!active.compareAndSet(true, false)) return;
            engine.stop();
            worker = null;
            currentSource = null;
            LogBus.log("会话已结束（采集源失败）：可以直接重新点击，或改用「录屏投屏」");
            notifyChanged();
        }, "cast-fail-cleanup");
        t.setDaemon(true);
        t.start();
    }

    public boolean isActive() {
        return active.get();
    }

    /** 仪表输出是否已建立；false 表示当前只在本地预览、不推极核。 */
    public boolean outputReady() {
        return engine.isOutputReady();
    }

    /**
     * 只重连仪表，不动已经建立的 CarLife 会话。
     *
     * <p>CarLife 的端口窗口很窄、重连一次要重新拉起 Car+，所以「忘连 Wi-Fi」这种情况
     * 不应该逼用户把整条链路推倒重来。
     */
    public void retryOutput(Context context) {
        if (!active.get()) {
            LogBus.log("当前没有进行中的投屏，请先开始 CarLife 直连");
            return;
        }
        engine.retryOutput(context.getApplicationContext());
        notifyChanged();
    }

    public VehicleProfile profile() {
        return profile;
    }

    public int testPattern() {
        return testPattern;
    }

    public String status() {
        if (!active.get()) return "IDLE";
        String state = engine.status();
        if ("STREAMING".equals(output.status())) return "STREAMING";
        return state;
    }

    public String detail() {
        String source = currentSource == null ? "无" : currentSource.status();
        String target = output.targetIp() == null ? "" : "  ·  仪表 " + output.targetIp();
        return "来源 " + source + "  ·  输出 " + output.status() + target;
    }

    /** 采集源自己的阶段文本（不受引擎状态覆盖），用于判断 CarLife 是否已连上。 */
    public String sourcePhase() {
        return currentSource == null ? "" : currentSource.status();
    }

    /* ---------------- CarLife 画布与触控 ---------------- */

    private CarLifePhoneSource carlifeSource() {
        PhoneVideoSource s = currentSource;
        return s instanceof CarLifePhoneSource ? (CarLifePhoneSource) s : null;
    }

    /** 手机实际画布宽度（未协商出来时返回 0）。预览按它等比绘制，触控按它换算坐标。 */
    public int carlifeCanvasWidth() {
        CarLifePhoneSource s = carlifeSource();
        return s == null ? 0 : s.canvasWidth();
    }

    public int carlifeCanvasHeight() {
        CarLifePhoneSource s = carlifeSource();
        return s == null ? 0 : s.canvasHeight();
    }

    /**
     * 把预览上的手指动作回传给手机。坐标必须是画布像素。
     *
     * @return false 表示当前没有可触控的 CarLife 会话（录屏/测试图/CarLife 未连上）
     */
    public boolean touch(int action, int x, int y) {
        CarLifePhoneSource s = carlifeSource();
        return s != null && s.touch(action, x, y);
    }

    private void notifyChanged() {
        Listener current = listener;
        if (current != null) {
            try {
                current.onChanged();
            } catch (Exception ignored) {
                // 界面销毁时忽略回调异常
            }
        }
    }
}
