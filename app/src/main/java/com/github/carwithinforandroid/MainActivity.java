package com.github.carwithinforandroid;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.github.carwithinforandroid.core.CastSession;
import com.github.carwithinforandroid.core.CrashGuard;
import com.github.carwithinforandroid.core.FrameStats;
import com.github.carwithinforandroid.core.LogBus;
import com.github.carwithinforandroid.core.VehicleProfile;
import com.github.carwithinforandroid.core.VideoFrame;
import com.github.carwithinforandroid.launcher.CarAppLauncher;
import com.github.carwithinforandroid.media.H264Decoder;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoConnection;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoDiscovery;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoNetwork;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoP2p;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoPrefs;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoQr;
import com.github.carwithinforandroid.sources.screen.TestPatternSource;
import com.github.carwithinforandroid.ui.PreviewView;
import com.github.carwithinforandroid.ui.ScanActivity;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

/** 投屏控制台：车机界面拉起、投屏控制、车型调试配置、测试图与帧率监控。 */
public class MainActivity extends Activity {

    private static final String BG = "#0B1120";
    private static final String CARD = "#1E293B";
    private static final String BORDER = "#334155";
    private static final String TEXT = "#E2E8F0";
    private static final String MUTED = "#94A3B8";
    private static final String ACCENT = "#38BDF8";
    private static final String GREEN = "#4ADE80";
    private static final String AMBER = "#FBBF24";
    private static final String RED = "#F87171";

    private static final int REQUEST_CAST_PERMISSION = 1001;
    private static final int REQUEST_NOTIFICATION = 1002;
    private static final int REQUEST_SCAN_QR = 1003;

    private final CastSession session = CastSession.get();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<VehicleProfile> profiles = VehicleProfile.presets();

    /** 置顶向导：告诉用户「现在该点哪个」，避免 21 个按钮把人淹没。 */
    private TextView guideText;
    /** 高级调试区，默认折叠。 */
    private LinearLayout advancedContainer;

    private TextView stateValue;
    private TextView stateHint;
    private TextView detailValue;
    private TextView statsValue;
    private TextView launchResult;
    private TextView logValue;
    private EditText packageInput;
    private EditText activityInput;
    private EditText targetIpInput;
    private EditText widthInput;
    private EditText heightInput;
    private EditText fpsInput;
    private EditText bitrateInput;
    private EditText discoveryPortInput;
    private Spinner profileSpinner;
    private Spinner patternSpinner;
    private Spinner sizeSpinner;
    private EditText sizeWidthInput;
    private EditText sizeHeightInput;
    private boolean sizeSpinnerReady;
    private CheckBox autoLaunchCheck;
    private Button startButton;
    private Button carlifeButton;
    private Button stopButton;
    private Button testButton;
    private Button oneKeyButton;

    private PreviewView previewView;
    private TextView previewHint;
    /** 主界面根容器。全屏预览时会被换掉，退出时要还回来。 */
    private ScrollView contentScroll;
    /** 预览原本挂在哪、挂在第几个位置、尺寸多少 —— 退出全屏时按原样塞回去。 */
    private ViewGroup previewParent;
    private ViewGroup.LayoutParams previewParams;
    private int previewIndex;
    private boolean fullscreen;
    /** 状态卡里的网卡摘要（p2p0/wlan0=IP），2 秒刷一次，避免每帧枚举网卡。 */
    private String nicText = "";
    private long nicAt;
    private volatile long lastTouchWarnMs;
    private H264Decoder decoder;
    private volatile int previewFrames;
    private volatile int previewLuma = -1;

    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            FrameStats.get().sample();
            render();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 先装崩溃兜底，再回放上次崩溃堆栈（方便无 adb 时把日志复制回传）。
        CrashGuard.install(this);
        CrashGuard.restoreLastCrash(this);
        session.configure(this);
        // 每份日志首行带版本，避免"改了却没生效 / 装的是旧包"这类排查盲区。
        LogBus.log("CarWithin " + appVersion() + " · Android " + Build.VERSION.SDK_INT
                + " · " + Build.MODEL);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor(BG));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(32));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 先建折叠容器再建向导卡：向导里「直推」按钮会展开它。
        advancedContainer = new LinearLayout(this);
        advancedContainer.setOrientation(LinearLayout.VERTICAL);
        advancedContainer.setVisibility(View.GONE);

        // 首页只放「怎么投屏」+「实时状态」+「本地预览」——用户进来就知道点哪个。
        // 端口、扫码、热点、日志等 18 个调试按钮收进下面的高级区，默认不显示。
        addHeader(root);
        addGuideCard(root);
        addStatusCard(root);
        addPreviewCard(root);

        addLaunchCard(advancedContainer);
        addControlCard(advancedContainer);
        addStatsCard(advancedContainer);
        addVehicleCard(advancedContainer);
        addLogCard(advancedContainer);
        root.addView(advancedContainer);

        final Button advancedBtn = button("展开高级调试（端口 / 扫码 / 热点 / 日志）", "#475569");
        advancedBtn.setOnClickListener(safe("展开高级调试", () -> {
            boolean show = advancedContainer.getVisibility() != View.VISIBLE;
            advancedContainer.setVisibility(show ? View.VISIBLE : View.GONE);
            advancedBtn.setText(show ? "收起高级调试" : "展开高级调试（端口 / 扫码 / 热点 / 日志）");
        }));
        root.addView(advancedBtn);

        addFooter(root);
        contentScroll = scroll;
        setContentView(scroll);

        setupPreviewDecoder();
        session.setListener(() -> handler.post(this::render));
        requestRuntimePermissions();
        handler.post(refresher);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(refresher);
        session.setFrameTap(null);
        if (decoder != null) {
            decoder.release();
            decoder = null;
        }
        session.setListener(null);
        super.onDestroy();
    }

    /* ---------------- 头部 ---------------- */

    private void addHeader(LinearLayout root) {
        TextView title = new TextView(this);
        title.setText("CarWithin");
        title.setTextSize(28f);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(Color.parseColor(TEXT));
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("手机屏幕 / 测试图  →  电动两轮车仪表");
        subtitle.setTextSize(14f);
        subtitle.setTextColor(Color.parseColor(ACCENT));
        subtitle.setPadding(0, dp(4), 0, 0);
        root.addView(subtitle);

        TextView desc = new TextView(this);
        desc.setText("默认五羊本田 NWT150 · 也可切极核 AE4 · 社区实验项目");
        desc.setTextSize(11f);
        desc.setTextColor(Color.parseColor(MUTED));
        desc.setPadding(0, dp(5), 0, dp(10));
        root.addView(desc);
    }

    /* ---------------- 置顶向导：只回答「现在该点哪个」 ---------------- */

    private void addGuideCard(LinearLayout root) {
        LinearLayout card = card("怎么投屏？按这两步走");

        guideText = new TextView(this);
        guideText.setTextSize(13f);
        guideText.setTextColor(Color.parseColor(ACCENT));
        guideText.setLineSpacing(0, 1.4f);
        guideText.setText("第 1 步  点「①」，等到下面预览里出现 Car+ 车机桌面。\n"
                + "第 2 步  点「②镜像」，切到极核 App 点投屏 → 授权后立刻切回来。\n"
                + "这条是唯一真机出过画的路。「直推」还没跑通，别在上面耗时间。");
        card.addView(guideText);

        Button step1 = button("① 一键拿到 Car+ 画面", "#F59E0B");
        step1.setOnClickListener(safe("拿本地画面", () -> {
            guideText.setText("正在进行：后台连接 Car+ 的 7 个端口…\n"
                    + "看下面「实时状态」和「本地预览」。出现车机桌面再走第 2 步。");
            startCarlifeWithLaunch();
        }, false));
        card.addView(step1);

        Button step2 = button("② 镜像投屏（已跑通，推荐）", "#14B8A6");
        step2.setOnClickListener(safe("镜像投屏", () -> {
            if (!session.isActive()) {
                guideText.setText("还没有本地画面。先点「①」，等预览出现车机桌面再回来。");
                Toast.makeText(this, "先点①拿到画面，再点②", Toast.LENGTH_LONG).show();
                return;
            }
            enterFullscreen();
            guideText.setText("已全屏。现在切到极核 App → 点「投屏」→ 选镜像 → 授权后立刻切回本页。\n"
                    + "返回键退出全屏。慢一秒就会录到极核 App 自己。");
        }, false));
        card.addView(step2);

        Button step3 = button("② 直推仪表（实验性，未跑通）", "#64748B");
        step3.setOnClickListener(safe("直推说明", () -> {
            advancedContainer.setVisibility(View.VISIBLE);
            guideText.setText("直推目前没跑通：需要抓包取证。\n"
                    + "已展开高级区，依次用「扫仪表二维码」→「加入仪表热点」→「重连仪表」，\n"
                    + "把「运行日志」发我，才能定位断在哪一步。");
        }, false));
        card.addView(step3);

        TextView tip = new TextView(this);
        tip.setText("每个按钮点了都会立刻提示；详细过程见「实时状态」，高级区里有完整日志。");
        tip.setTextSize(11f);
        tip.setTextColor(Color.parseColor(MUTED));
        tip.setPadding(0, dp(8), 0, 0);
        card.addView(tip);

        root.addView(card);
    }

    /* ---------------- 车机界面启动卡 ---------------- */

    private void addLaunchCard(LinearLayout root) {
        LinearLayout card = card("① 拉起车机互联界面（投屏前）");

        TextView tip = new TextView(this);
        tip.setText("CarLife 全程在本机完成，不需要真车机：Car+ 的 CarLife 组件会在 127.0.0.1 监听 7 个端口，本 App 冒充车机（HU）连入收流。\n"
                + "操作顺序：①「尝试进 CarLife」自动逐个拉起入口并观察端口 → 端口 7/7 后 ②点「CarLife 直连」→ 画面应出现在下方本地预览。\n"
                + "录屏投屏不需要这一步。");
        tip.setTextSize(11f);
        tip.setTextColor(Color.parseColor(MUTED));
        tip.setLineSpacing(0, 1.3f);
        card.addView(tip);

        String savedPkg = VehicleProfile.launchPackage(this);
        packageInput = input("包名，如 com.oplus.ocar", savedPkg);
        card.addView(packageInput);
        activityInput = input("Activity（可留空，留空用系统入口）", "");
        card.addView(activityInput);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        Button launchBtn = button("拉起界面", "#6366F1");
        launchBtn.setOnClickListener(safe("拉起界面", this::doLaunch));
        Button diagBtn = button("诊断", "#0EA5E9");
        diagBtn.setOnClickListener(safe("诊断", this::doDiagnose));
        Button detectBtn = button("检测安装", "#475569");
        detectBtn.setOnClickListener(safe("检测安装", this::detectInstalled));
        launchBtn.setLayoutParams(rowParams());
        diagBtn.setLayoutParams(rowParams());
        detectBtn.setLayoutParams(rowParams());
        btnRow.addView(launchBtn);
        btnRow.addView(diagBtn);
        btnRow.addView(detectBtn);
        card.addView(btnRow);

        // 调试用：枚举 Car+ 真实组件 + 逐个尝试拉起，直到 7 端口开始监听。
        LinearLayout debugRow = new LinearLayout(this);
        debugRow.setOrientation(LinearLayout.HORIZONTAL);
        Button enumBtn = button("枚举组件", "#7C3AED");
        enumBtn.setOnClickListener(safe("枚举组件", this::doEnumerate));
        Button tryBtn = button("尝试进 CarLife", "#DB2777");
        tryBtn.setOnClickListener(safe("尝试进 CarLife", this::doTryEnterCarlife));
        enumBtn.setLayoutParams(rowParams());
        tryBtn.setLayoutParams(rowParams());
        debugRow.addView(enumBtn);
        debugRow.addView(tryBtn);
        card.addView(debugRow);

        launchResult = new TextView(this);
        launchResult.setTextSize(11f);
        launchResult.setTextColor(Color.parseColor(AMBER));
        launchResult.setPadding(0, dp(8), 0, 0);
        card.addView(launchResult);

        autoLaunchCheck = new CheckBox(this);
        autoLaunchCheck.setText("开始投屏前自动拉起上面的车机界面");
        autoLaunchCheck.setTextColor(Color.parseColor(TEXT));
        autoLaunchCheck.setTextSize(12f);
        autoLaunchCheck.setChecked(VehicleProfile.autoLaunch(this));
        autoLaunchCheck.setOnCheckedChangeListener((buttonView, isChecked) -> {
            try {
                VehicleProfile.setAutoLaunch(this, isChecked);
            } catch (Throwable e) {
                report("保存自动拉起设置", e);
            }
        });
        card.addView(autoLaunchCheck);

        root.addView(card);
    }

    private void doLaunch() {
        String pkg = packageInput.getText().toString().trim();
        String activity = activityInput.getText().toString().trim();
        VehicleProfile.setLaunchPackage(this, pkg);
        launchResult.setText("正在枚举入口并尝试拉起…\n（会依次试指定组件 → 疑似入口 → 全部组件）");
        // 枚举全部 Activity 可能要试几十个组件，放主线程会卡界面，必须丢后台。
        final Context app = getApplicationContext();
        new Thread(() -> {
            String text = CarAppLauncher.launch(app, pkg, activity);
            runOnUiThread(() -> launchResult.setText(text));
        }, "launch-ui").start();
    }

    private void doDiagnose() {
        String pkg = packageInput.getText().toString().trim();
        String activity = activityInput.getText().toString().trim();
        if (pkg.isEmpty()) {
            pkg = VehicleProfile.launchPackage(this);
            packageInput.setText(pkg);
        }
        final String pkgFinal = pkg;
        final String activityFinal = activity;
        final Context app = getApplicationContext();
        launchResult.setText("诊断中，正在探测本机 7 个端口（最多约 3 秒）…");
        // 端口探测是阻塞式 Socket 连接，绝不能放在主线程，否则抛 NetworkOnMainThreadException 直接闪退。
        new Thread(() -> {
            String text;
            try {
                text = CarAppLauncher.diagnose(app, pkgFinal, activityFinal);
            } catch (Throwable e) {
                StringWriter writer = new StringWriter();
                e.printStackTrace(new PrintWriter(writer));
                text = "诊断失败：" + e + "\n\n" + writer;
                LogBus.log("诊断失败：" + e.getClass().getSimpleName() + " " + e.getMessage());
            }
            final String out = text;
            runOnUiThread(() -> launchResult.setText(out));
        }, "diagnose").start();
    }

    /** 枚举 Car+ 声明的全部 Activity，用来找真实的 CarLife 入口类名。 */
    private void doEnumerate() {
        String pkg = packageInput.getText().toString().trim();
        if (pkg.isEmpty()) {
            pkg = VehicleProfile.launchPackage(this);
            packageInput.setText(pkg);
        }
        final String pkgFinal = pkg;
        if (pkgFinal.isEmpty()) {
            launchResult.setText("请先在上方填写包名，例如 com.oplus.ocar");
            return;
        }
        launchResult.setText("正在枚举 " + pkgFinal + " 的组件…");
        final Context app = getApplicationContext();
        new Thread(() -> {
            String text;
            try {
                text = CarAppLauncher.describeActivities(app, pkgFinal);
            } catch (Throwable e) {
                text = "枚举失败：" + e;
                LogBus.log("枚举组件失败：" + e);
            }
            final String out = text;
            runOnUiThread(() -> launchResult.setText(out));
        }, "enumerate-activities").start();
    }

    /** 逐个拉起疑似 CarLife 入口，命中 7 端口监听即停。 */
    private void doTryEnterCarlife() {
        String pkg = packageInput.getText().toString().trim();
        if (pkg.isEmpty()) {
            pkg = VehicleProfile.launchPackage(this);
            packageInput.setText(pkg);
        }
        final String pkgFinal = pkg;
        if (pkgFinal.isEmpty()) {
            launchResult.setText("请先在上方填写包名，例如 com.oplus.ocar");
            return;
        }
        launchResult.setText("开始逐个尝试拉起（每个约 2.5 秒，界面会跳到 Car+）…");
        final Context app = getApplicationContext();
        new Thread(() -> {
            String text;
            try {
                text = CarAppLauncher.tryEnterCarlife(app, pkgFinal, line ->
                        runOnUiThread(() -> launchResult.setText(line + "\n（进行中…）")));
            } catch (Throwable e) {
                text = "尝试失败：" + e;
                LogBus.log("尝试进入 CarLife 失败：" + e);
            }
            final String out = text;
            runOnUiThread(() -> launchResult.setText(out));
        }, "try-enter-carlife").start();
    }

    /**
     * 一键流程：<b>先</b>让 CarLife 来源在 7 个端口上等待，<b>再</b>去拉起 Car+。
     *
     * <p>顺序不能反。实测 Car+ 被拉起后端口只开很短一瞬，等它开完再手动点「直连」时
     * 早就关了，只能等到超时。
     */
    /**
     * 自己建 Wi-Fi Direct，看能不能不经过极核 App 就把 P2P 组建起来。
     *
     * <p>关键假设：仪表只要停在「扫码投屏」那一页，就会以 GO 身份对外可见。
     * 如果扫得到，就说明这条路能彻底甩掉极核 App；扫不到说明固件只在官方 App 下才开组，
     * 那就只能借极核 App 建好的网络（点完投屏不要停，回来点「重连仪表」）。
     */
    private void startOwnP2p() {
        if (!ZeehoP2p.hasPermission(this)) {
            LogBus.log("缺权限：Android 13+ 需要「附近的设备」");
            Toast.makeText(this, "请在系统设置里授予「附近的设备」权限", Toast.LENGTH_LONG).show();
            return;
        }
        if (ZeehoNetwork.hasDirect(this)) {
            LogBus.log("已有 p2p0（" + ZeehoNetwork.describe(this) + "），直接复用");
            Toast.makeText(this, "已经连着 Wi-Fi Direct 了", Toast.LENGTH_SHORT).show();
            return;
        }
        LogBus.log("=== 自建 Wi-Fi Direct 开始 ===");
        new Thread(() -> {
            ZeehoP2p link = new ZeehoP2p(this);
            String owner = link.connectToDashboard(20_000);
            if (owner == null) {
                LogBus.log("=== 没建成：仪表不在 P2P 可见状态 ===");
                return;
            }
            for (int i = 0; i < 20 && !ZeehoNetwork.hasDirect(this); i++) {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            LogBus.log("=== 成功：组主 " + owner + "，网卡 " + ZeehoNetwork.describe(this) + " ===");
            LogBus.log("现在点「重连仪表」，它会在这个网络上找 10930");
        }, "p2p-build").start();
    }

    private void startCarlifeWithLaunch() {
        if (!applySizeChoice()) return;
        if (session.isActive()) {
            // 之前这里直接 return，界面上什么反应都没有，用户会以为按钮坏了。
            String phase = session.sourcePhase();
            LogBus.log("已有会话在进行中（" + phase + "），忽略重复点击");
            launchResult.setText("已经在等待/投屏中，不必重复点。\n"
                    + "当前阶段：" + (phase.isEmpty() ? session.status() : phase) + "\n"
                    + "要重来一遍请先点「停止投屏」。");
            Toast.makeText(this, "已在等待/投屏中，先「停止投屏」再重试", Toast.LENGTH_SHORT).show();
            return;
        }
        String pkg = packageInput.getText().toString().trim();
        if (pkg.isEmpty()) {
            pkg = VehicleProfile.launchPackage(this);
            packageInput.setText(pkg);
        }
        if (pkg.isEmpty()) {
            launchResult.setText("请先在上方填写包名，例如 com.oplus.ocar");
            return;
        }
        final String pkgFinal = pkg;
        final String actFinal = activityInput.getText().toString().trim();

        LogBus.log("一键流程：先在后台连 7 个端口；连上了就不再拉起 Car+");
        launchResult.setText("已在后台连接 Car+ 的 7 个端口…\n"
                + "若 7 个端口本来就开着，会直接握手，不会拉起 Car+。\n"
                + "只有一直连不上时才会拉起 Car+（此时请停在 Car+ 里别退回桌面）。\n"
                + "看下方「运行日志」是否出现「七个通道全部连通」。");
        Toast.makeText(this, "后台已开始连端口", Toast.LENGTH_SHORT).show();

        session.startCarLife(this, null);

        // 实测（2026-11-27）：拉起 CarlifeActivity 会把正在监听的 CarLife 进程替换成
        // com.baidu.carlife.oppo，本机 socket 随即被 reset。所以端口已连通时绝不能再去拉起。
        handler.postDelayed(() -> retryLaunchCarPlus(pkgFinal, actFinal, "第 1 次", 0), 1500);
        // 之后只在「还在等端口」时补拉，且每次换一个疑似入口，避免把已握手的会话打断
        handler.postDelayed(() -> retryLaunchCarPlus(pkgFinal, actFinal, "第 2 次", 1), 4500);
        handler.postDelayed(() -> retryLaunchCarPlus(pkgFinal, actFinal, "第 3 次", 2), 9000);
    }

    private void retryLaunchCarPlus(String pkg, String act, String round, int index) {
        if (!session.isActive()) return;
        // 已经连上或已出画就别再拉：拉起 Car+ 会替换 CarLife 进程，把正在进行的会话 reset 掉
        String phase = session.sourcePhase();
        if (phase.contains("连通") || phase.contains("画布") || previewFrames > 0) {
            LogBus.log(round + "：端口已连通（" + phase + "），跳过拉起 Car+");
            return;
        }
        launchCarPlus(pkg, act, round, index);
    }

    /** 在后台解析入口并拉起 Car+，避免主线程做 PackageManager 查询。 */
    private void launchCarPlus(String pkg, String act, String round, int index) {
        new Thread(() -> {
            // 每次补拉换一个疑似入口，重复拉同一个类名没有意义
            String target = (index == 0 && act != null && !act.isEmpty()) ? act : null;
            if (target == null) target = CarAppLauncher.candidateAt(this, pkg, index);
            if (target == null) target = CarAppLauncher.bestCandidate(this, pkg);
            if (target == null) {
                LogBus.log(round + "：枚举不到疑似入口，改为全量尝试拉起 " + pkg);
                CarAppLauncher.launch(this, pkg, null);
                return;
            }
            LogBus.log(round + "拉起 " + pkg + " / " + target);
            String err = CarAppLauncher.launchExact(this, pkg, target);
            if (err != null) {
                LogBus.log(round + "失败（" + target + "）：" + err + "，继续用其它入口试");
            }
        }, "carplus-launch").start();
    }

    /** 包装点击事件：任何异常都记录并在界面提示，避免直接闪退。 */
    private View.OnClickListener safe(String label, Runnable action) {
        return safe(label, action, true);
    }

    /**
     * 按钮统一反馈。之前只有出错才 Toast，正常路径只往页面最底部的日志写一行，
     * 用户点完完全看不到反应，以为按钮坏了。现在每次点击都会：
     * ① 按钮文字短暂变成「✓ …」；② Toast 一句「已执行 …」。
     *
     * @param autoFeedback 传 false 表示 action 自己已经给了更确切的提示，避免两条 Toast 打架。
     */
    private View.OnClickListener safe(String label, Runnable action, boolean autoFeedback) {
        return v -> {
            try {
                action.run();
                if (v instanceof Button) {
                    Button b = (Button) v;
                    CharSequence original = b.getText();
                    b.setText("✓ " + label);
                    b.postDelayed(() -> b.setText(original), 1200);
                }
                if (autoFeedback) {
                    Toast.makeText(this, "已执行：" + label, Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable e) {
                report(label, e);
            }
        };
    }

    private void report(String label, Throwable e) {
        LogBus.log(label + " 出错：" + e.getClass().getSimpleName() + " " + e.getMessage());
        StringWriter writer = new StringWriter();
        e.printStackTrace(new PrintWriter(writer));
        String[] lines = writer.toString().split("\n");
        for (int i = 0; i < Math.min(lines.length, 8); i++) {
            LogBus.log(lines[i]);
        }
        try {
            Toast.makeText(this, label + " 出错：" + e.getClass().getSimpleName()
                    + "（详情见下方运行日志）", Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {
        }
        render();
    }

    private LinearLayout.LayoutParams rowParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(6);
        return lp;
    }

    private void detectInstalled() {
        List<CarAppLauncher.Target> installed = CarAppLauncher.installed(this);
        if (installed.isEmpty()) {
            launchResult.setText("未检测到已知车机互联 App。可在系统设置里查看包名后手动填写。");
            return;
        }
        StringBuilder sb = new StringBuilder("已安装：");
        for (CarAppLauncher.Target t : installed) {
            sb.append("\n· ").append(t.label).append("  ").append(t.packageName);
        }
        launchResult.setText(sb.toString());
    }

    /* ---------------- 投屏控制卡 ---------------- */

    private void addControlCard(LinearLayout root) {
        LinearLayout card = card("② 投屏控制");
        addSizePicker(card);

        startButton = button("开始投屏（录屏）", "#0EA5E9");
        startButton.setOnClickListener(safe("开始投屏", () -> {
            if (VehicleProfile.autoLaunch(this)) {
                doLaunch();
            }
            requestCastPermission();
        }));
        card.addView(startButton);

        carlifeButton = button("CarLife 直连（自动拉起 Car+ 并抢端口）", "#14B8A6");
        // 走一键流程，而不是「先 doLaunch 再直连」：顺序反了就必然错过 Car+ 的端口窗口。
        carlifeButton.setOnClickListener(safe("CarLife 投屏", this::startCarlifeWithLaunch));
        card.addView(carlifeButton);

        // 关键按钮：先让 CarLifeLink 在 7 个端口上等，再去拉起 Car+。
        // Car+ 的端口窗口只有一两秒，手动「先拉起再点直连」必然错过。
        oneKeyButton = button("一键：拉起 Car+ 并直连（推荐先试这个）", "#F59E0B");
        oneKeyButton.setOnClickListener(safe("拉起并直连", this::startCarlifeWithLaunch));
        card.addView(oneKeyButton);

        testButton = button("用测试图验证出画（无需录屏授权）", "#8B5CF6");
        testButton.setOnClickListener(safe("测试图投屏", () -> {
            if (!applySizeChoice()) return;
            session.startTest(this, null);
        }));
        card.addView(testButton);

        // 忘了先连仪表 Wi-Fi 时用这个：只补连仪表，CarLife 会话不重开。
        Button retryOutBtn = button("重连仪表（不改 CarLife 会话）", "#22C55E");
        retryOutBtn.setOnClickListener(safe("重连仪表", () -> session.retryOutput(this)));
        card.addView(retryOutBtn);

        // 极核 App 是唯一会「建」Wi-Fi Direct 的东西，但它顺带把画面录走了。
        // 这两个按钮验证：不带极核 App，我们自己能不能把 P2P 组和组主地址拿到。
        Button p2pBtn = button("自建 Wi-Fi Direct（不经过极核 App）", "#0EA5E9");
        p2pBtn.setOnClickListener(safe("自建 Wi-Fi Direct", this::startOwnP2p));
        card.addView(p2pBtn);

        Button p2pScanBtn = button("只扫描 P2P 设备（看仪表在不在）", "#64748B");
        p2pScanBtn.setOnClickListener(safe("扫描 P2P", () -> {
            new Thread(() -> new ZeehoP2p(this).connectToDashboard(15_000), "p2p-scan").start();
        }));
        card.addView(p2pScanBtn);

        // 用扫码/adb 存好的凭据加入仪表普通热点（不是 P2P）—— CarWithin iOS 走的就是这条。
        Button joinHotspotBtn = button("加入仪表热点（用已存的热点名/密码）", "#0891B2");
        joinHotspotBtn.setOnClickListener(safe("加入热点", this::joinSavedHotspot));
        card.addView(joinHotspotBtn);

        stopButton = button("停止投屏", "#475569");
        stopButton.setEnabled(false);
        stopButton.setOnClickListener(safe("停止投屏", () -> stopService(
                new Intent(this, CastService.class).setAction(CastService.ACTION_STOP))));
        card.addView(stopButton);

        TextView hint = new TextView(this);
        hint.setText("排查顺序（每步都看下方「运行日志」和「本地预览」）：\n"
                + "① 点「用测试图验证出画」——不需要仪表也不需要 Car+，本地预览应出现彩条。\n"
                + "    出彩条 = 编码/解码/预览这条链路没问题；不出 = 问题在这一段，先别管车机。\n"
                + "② 点任意一个 CarLife 按钮（两个都是「先等端口再拉起 Car+」）。\n"
                + "    日志出现「七个通道全部连通」才算抢到窗口；一直「第 N 次…」就是没抢到。\n"
                + "③ 预览出画面后再去管极核：连上仪表 Wi-Fi 重试，日志会显示仪表输出是否就绪。");
        hint.setTextSize(11f);
        hint.setTextColor(Color.parseColor(MUTED));
        hint.setLineSpacing(0, 1.35f);
        hint.setPadding(0, dp(10), 0, 0);
        card.addView(hint);

        root.addView(card);
    }

    /* ---------------- 状态卡 ---------------- */

    private void addStatusCard(LinearLayout root) {
        LinearLayout card = card("实时状态");

        stateValue = new TextView(this);
        stateValue.setTextSize(20f);
        stateValue.setTypeface(null, Typeface.BOLD);
        stateValue.setTextColor(Color.parseColor(MUTED));
        stateValue.setPadding(0, dp(4), 0, 0);
        card.addView(stateValue);

        stateHint = new TextView(this);
        stateHint.setTextSize(12f);
        stateHint.setTextColor(Color.parseColor(MUTED));
        stateHint.setPadding(0, dp(6), 0, 0);
        card.addView(stateHint);

        detailValue = new TextView(this);
        detailValue.setTextSize(11f);
        detailValue.setTypeface(Typeface.MONOSPACE);
        detailValue.setTextColor(Color.parseColor(MUTED));
        detailValue.setPadding(0, dp(8), 0, 0);
        card.addView(detailValue);

        root.addView(card);
    }

    /* ---------------- 本地预览卡 ---------------- */

    private void addPreviewCard(LinearLayout root) {
        LinearLayout card = card("Car+ 本地预览（不接极核也能验证出画）");

        previewView = new PreviewView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(170));
        lp.topMargin = dp(10);
        previewView.setLayoutParams(lp);
        // 触控回传：预览上的手指动作换算成 CarLife 画布像素，走 TOUCH 通道发回手机。
        // 没有 CarLife 会话时（录屏/测试图/未连通）静默丢弃，最多 3 秒提示一次。
        previewView.setTouchSink((action, x, y) -> {
            boolean ok = session.touch(action, x, y);
            if (!ok && action == android.view.MotionEvent.ACTION_DOWN
                    && System.currentTimeMillis() - lastTouchWarnMs > 3000) {
                lastTouchWarnMs = System.currentTimeMillis();
                LogBus.log("触控未发送：当前没有可触控的 CarLife 会话（先让它连通出画）");
            }
            return ok;
        });
        card.addView(previewView);

        previewHint = new TextView(this);
        previewHint.setTextSize(11f);
        previewHint.setTypeface(Typeface.MONOSPACE);
        previewHint.setTextColor(Color.parseColor(MUTED));
        previewHint.setPadding(0, dp(8), 0, 0);
        previewHint.setText("尚未收到 Car+ 画面。CarLife 链路一旦收到帧，这里会直接显示。");
        card.addView(previewHint);

        // 曲线救国：全屏之后这块画面就是普通系统窗口，系统录屏/极核 App 的录屏都能录到它。
        // 不用碰 PXC 协议，也不用管组网 —— 让极核 App 自己去连仪表。
        Button fullBtn = new Button(this);
        fullBtn.setText("全屏预览（给录屏投屏用）");
        fullBtn.setAllCaps(false);
        fullBtn.setOnClickListener(v -> enterFullscreen());
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = dp(8);
        card.addView(fullBtn, flp);

        TextView fullTip = new TextView(this);
        fullTip.setTextSize(10f);
        fullTip.setTextColor(Color.parseColor(MUTED));
        fullTip.setPadding(0, dp(4), 0, 0);
        fullTip.setText("全屏时：横屏 + 常亮 + 隐藏状态栏，画面按实际协商的画布尺寸等比居中。"
                + "按返回键退出。\n"
                + "用法：先全屏 → 再去极核 App 点「投屏」选「整个屏幕」授权 → 切回本页。"
                + "录制的是这块画面，触控仍可作用于车机（手机相当于触控板）。\n"
                + "想满屏：车机有上下任务栏时，把「宽度/高度」填成"
                + "车机屏幕减去安全区后的可用区尺寸（见「③ 车型与调试选项」）。");
        card.addView(fullTip);

        root.addView(card);
    }

    /* ---------------- 全屏预览 ---------------- */

    /**
     * 把预览从卡片里摘出来铺满整个窗口。
     *
     * <p>为什么这样做能绕开协议：Car+ 的画原本在它自己的虚拟显示里，系统录屏录不到；
     * 但经过我们解码后画在普通 View 上，就变成了普通的系统屏幕内容，
     * MediaProjection（极核 App 点投屏时弹的那个授权）就能录到。
     */
    private void enterFullscreen() {
        if (fullscreen || previewView == null) return;
        android.view.ViewParent parent = previewView.getParent();
        if (!(parent instanceof ViewGroup)) return;

        previewParent = (ViewGroup) parent;
        previewIndex = previewParent.indexOfChild(previewView);
        previewParams = previewView.getLayoutParams();
        previewParent.removeView(previewView);

        FrameLayout stage = new FrameLayout(this);
        stage.setBackgroundColor(Color.BLACK);
        previewView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        stage.addView(previewView);

        fullscreen = true;
        setContentView(stage);
        // 录屏最怕息屏和状态栏：一个把画面掐了，一个录进去很丑
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        hideSystemBars();

        Toast.makeText(this, previewFrames > 0
                        ? "已全屏。录屏授权后要立刻切回本页，否则录到的是极核 App 自己"
                        : "已全屏，但还没收到 Car+ 画面。建议先回主界面连上再进来",
                Toast.LENGTH_LONG).show();
        LogBus.log("已进入全屏预览（返回键退出）。顺序：极核 App 点「投屏」→ 选「整个屏幕」→ 授权"
                + "→ 立刻切回本页。录的是整个屏幕，本页在前台才会被录到。");
    }

    private void exitFullscreen() {
        if (!fullscreen) return;
        fullscreen = false;

        android.view.ViewParent parent = previewView == null ? null : previewView.getParent();
        if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(previewView);
        if (previewView != null && previewParent != null) {
            previewView.setLayoutParams(previewParams);
            int at = Math.max(0, Math.min(previewIndex, previewParent.getChildCount()));
            previewParent.addView(previewView, at);
        }
        previewParent = null;
        previewParams = null;

        if (contentScroll != null) setContentView(contentScroll);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        showSystemBars();
        LogBus.log("已退出全屏预览");
    }

    private void hideSystemBars() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN);
        }
    }

    private void showSystemBars() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(true);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) controller.show(WindowInsets.Type.systemBars());
        } else {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    @Override
    public void onBackPressed() {
        // 全屏时返回键是唯一的出口：预览上的触摸全给车机了，不能拿它当退出按钮
        if (fullscreen) {
            exitFullscreen();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 从极核 App 授权完切回来时，系统栏会自己冒出来 —— 那会被一起录进去。
        // 每次重新拿到焦点都再隐藏一次，这是沉浸式全屏的标准做法。
        if (hasFocus && fullscreen) hideSystemBars();
    }

    /** 接好「CarLife 帧 → 本地 H.264 解码 → 预览位图」的通路。 */
    private void setupPreviewDecoder() {
        decoder = new H264Decoder(new H264Decoder.Listener() {
            @Override
            public void onDecoderReady(int w, int h) {
                handler.post(() -> {
                    if (previewView != null) previewView.setAspect(w, h);
                });
            }

            @Override
            public void onFrameRendered(long totalFrames, int luminance) {
                previewFrames = (int) totalFrames;
                previewLuma = luminance;
            }

            @Override
            public void onBitmap(android.graphics.Bitmap bitmap) {
                PreviewView view = previewView;
                if (view != null) view.setFrame(bitmap);
            }

            @Override
            public void onDecoderError(String message) {
                handler.post(() -> {
                    if (previewHint != null) previewHint.setText("本地预览解码失败：" + message);
                });
            }
        });
        session.setFrameTap(this::onSourceFrame);
    }

    /** 采集线程回调：把 Annex-B 帧喂给本地解码器。 */
    private void onSourceFrame(VideoFrame frame) {
        H264Decoder d = decoder;
        if (d == null || frame == null || frame.accessUnit == null) return;
        // 尺寸优先用 CarLife 实际协商出来的画布（848x480），
        // 不能用车型 profile 的 1024x480——两者比例不同，配错了预览会被拉伸。
        int w = session.carlifeCanvasWidth();
        int h = session.carlifeCanvasHeight();
        if (w <= 0 || h <= 0) {
            VehicleProfile p = session.profile();
            w = p == null ? 848 : p.width;
            h = p == null ? 480 : p.height;
        }
        d.feed(frame.accessUnit, 0, frame.accessUnit.length, frame.ptsMs * 1000L, w, h);
    }

    /* ---------------- 帧率统计卡 ---------------- */

    private void addStatsCard(LinearLayout root) {
        LinearLayout card = card("帧率与码率（每秒刷新）");
        statsValue = new TextView(this);
        statsValue.setTextSize(12f);
        statsValue.setTypeface(Typeface.MONOSPACE);
        statsValue.setTextColor(Color.parseColor(GREEN));
        statsValue.setPadding(0, dp(2), 0, 0);
        card.addView(statsValue);
        root.addView(card);
    }

    /* ---------------- 车型配置卡 ---------------- */

    private void addVehicleCard(LinearLayout root) {
        LinearLayout card = card("③ 车型与调试选项");

        profileSpinner = new Spinner(this);
        List<String> labels = new ArrayList<>();
        for (VehicleProfile p : profiles) labels.add(p.shortLabel() + " [" + p.status + "]");
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        profileSpinner.setAdapter(adapter);
        card.addView(profileSpinner);

        widthInput = input("宽度（px）", String.valueOf(session.profile().width));
        heightInput = input("高度（px）", String.valueOf(session.profile().height));
        fpsInput = input("帧率（FPS）", String.valueOf(session.profile().fps));
        bitrateInput = input("码率（kbps）", String.valueOf(session.profile().bitrateKbps));
        discoveryPortInput = input("发现端口", String.valueOf(session.profile().discoveryPort));
        targetIpInput = input("仪表 IP（可留空自动发现）", VehicleProfile.targetIp(this));
        card.addView(widthInput);
        card.addView(heightInput);

        TextView sizeTip = new TextView(this);
        sizeTip.setText("镜像投屏满屏要点：上面的宽高是请求 Car+ 渲染的画布尺寸，"
                + "应填「车机屏幕减去上下任务栏安全区」后的可用区尺寸，"
                + "不是车机整屏尺寸——按整屏填，投到仪表会被任务栏挤小。"
                + "改完点下方「保存配置」，下次投屏生效。"
                + "若日志显示协商尺寸仍是 848×480（请求被无视），需在 Car+ 一侧改。");
        sizeTip.setTextSize(10f);
        sizeTip.setTextColor(Color.parseColor(MUTED));
        sizeTip.setPadding(0, dp(4), 0, 0);
        sizeTip.setLineSpacing(0, 1.25f);
        card.addView(sizeTip);

        card.addView(fpsInput);
        card.addView(bitrateInput);
        card.addView(discoveryPortInput);
        card.addView(targetIpInput);

        // 扫仪表投屏页的二维码，直接读出 ssid/pwd/mac，省得现场手抄。
        Button scanBtn = button("扫仪表二维码（自动填热点）", "#0369A1");
        scanBtn.setOnClickListener(safe("扫码", this::startScan));
        card.addView(scanBtn);

        TextView scanTip = new TextView(this);
        scanTip.setText("二维码在仪表投屏页，扫出来是极核的下载页链接，"
                + "里面带 ssid/pwd。识别后会自动填好并提示是否连热点。");
        scanTip.setTextSize(10f);
        scanTip.setTextColor(Color.parseColor(MUTED));
        scanTip.setPadding(0, dp(4), 0, 0);
        card.addView(scanTip);

        int selected = 0;
        for (int i = 0; i < profiles.size(); i++) {
            if (profiles.get(i).id.equals(session.profile().id)) selected = i;
        }
        profileSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                applyProfileToFields(profiles.get(position));
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        profileSpinner.setSelection(selected);

        TextView patternLabel = new TextView(this);
        patternLabel.setText("测试图模式：");
        patternLabel.setTextSize(12f);
        patternLabel.setTextColor(Color.parseColor(TEXT));
        patternLabel.setPadding(0, dp(8), 0, dp(2));
        card.addView(patternLabel);

        patternSpinner = new Spinner(this);
        String[] patternNames = {"关闭（用真实屏幕）", "彩条", "棋盘格", "运动帧"};
        ArrayAdapter<String> pAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, patternNames);
        pAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        patternSpinner.setAdapter(pAdapter);
        patternSpinner.setSelection(session.testPattern());
        card.addView(patternSpinner);

        Button saveBtn = button("保存配置（下次投屏生效）", "#0D9488");
        saveBtn.setOnClickListener(safe("保存配置", this::saveConfig));
        card.addView(saveBtn);

        TextView warn = new TextView(this);
        VehicleProfile p = session.profile();
        warn.setText("当前车型协议：" + p.codecName() + " / " + p.transportName()
                + "\n状态：" + p.status + " — " + p.note
                + "\n注：NWT150 走本田 PXC（10920/10921/10922）。极核仍走 10710/10711。其他车型只保留参数。");
        warn.setTextSize(11f);
        warn.setTextColor(Color.parseColor(p.implemented ? GREEN : AMBER));
        warn.setPadding(0, dp(8), 0, 0);
        warn.setLineSpacing(0, 1.3f);
        card.addView(warn);

        root.addView(card);
    }

    private void applyProfileToFields(VehicleProfile p) {
        widthInput.setText(String.valueOf(p.width));
        heightInput.setText(String.valueOf(p.height));
        fpsInput.setText(String.valueOf(p.fps));
        bitrateInput.setText(String.valueOf(p.bitrateKbps));
        discoveryPortInput.setText(String.valueOf(p.discoveryPort));
    }

    private void saveConfig() {
        VehicleProfile p = profiles.get(profileSpinner.getSelectedItemPosition());
        try {
            p.width = parseInt(widthInput, p.width);
            p.height = parseInt(heightInput, p.height);
            p.fps = parseInt(fpsInput, p.fps);
            p.bitrateKbps = parseInt(bitrateInput, p.bitrateKbps);
            p.discoveryPort = parseInt(discoveryPortInput, p.discoveryPort);
            p.save(this);
            VehicleProfile.setTargetIp(this, targetIpInput.getText().toString().trim());
            VehicleProfile.setTestPattern(this, patternSpinner.getSelectedItemPosition());
            session.configure(this);
            if (p.implemented) {
                launchResult.setText("已保存：" + p.shortLabel() + " 协议已实现。");
            } else {
                launchResult.setText("已保存：" + p.shortLabel() + " 协议待实现，参数仅用于调试。");
            }
            LogBus.log("配置已保存 " + p.id + " " + p.width + "×" + p.height
                    + "@" + p.fps + " discovery=" + p.discoveryPort);
        } catch (NumberFormatException e) {
            launchResult.setText("参数格式错误，请检查数字输入。");
        }
    }

    private int parseInt(EditText field, int fallback) {
        String s = field.getText().toString().trim();
        return s.isEmpty() ? fallback : Integer.parseInt(s);
    }

    /* ---------------- 日志卡 ---------------- */

    private void addLogCard(LinearLayout root) {
        LinearLayout card = card("运行日志");
        logValue = new TextView(this);
        logValue.setTextSize(11f);
        logValue.setTypeface(Typeface.MONOSPACE);
        logValue.setTextColor(Color.parseColor(MUTED));
        logValue.setPadding(0, dp(4), 0, 0);
        logValue.setTextIsSelectable(true);
        card.addView(logValue);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button copyBtn = button("复制日志", "#0EA5E9");
        copyBtn.setOnClickListener(safe("复制日志", this::copyLog));
        Button clearBtn = button("清空日志", "#475569");
        clearBtn.setOnClickListener(safe("清空日志", this::clearLog));
        copyBtn.setLayoutParams(rowParams());
        clearBtn.setLayoutParams(rowParams());
        row.addView(copyBtn);
        row.addView(clearBtn);
        card.addView(row);

        Button exportBtn = button("导出运行日志文件", "#0D9488");
        exportBtn.setOnClickListener(safe("导出运行日志", this::exportLog));
        card.addView(exportBtn);

        TextView exportTip = new TextView(this);
        exportTip.setText("运行过程会持续写入日志文件，不只有屏幕上这几行。"
                + "点导出后文件在「下载/NWT150」，也可分享出去再拿来对代码。");
        exportTip.setTextSize(11f);
        exportTip.setTextColor(Color.parseColor(MUTED));
        exportTip.setPadding(0, dp(4), 0, 0);
        card.addView(exportTip);
        root.addView(card);
    }

    private void exportLog() {
        try {
            android.net.Uri uri = com.github.carwithinforandroid.core.LogFile.export(this);
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType("text/plain");
            share.putExtra(Intent.EXTRA_STREAM, uri);
            share.putExtra(Intent.EXTRA_SUBJECT, "NWT150 运行日志");
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(share, "导出运行日志"));
            String saved = "日志已导出到 下载/NWT150";
            LogBus.log(saved);
            Toast.makeText(this, saved, Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            LogBus.log("导出日志失败：" + e.getMessage());
            Toast.makeText(this, "导出失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 把运行日志复制到剪贴板，方便没有 adb 时把崩溃信息发回。 */
    private void copyLog() {
        StringBuilder sb = new StringBuilder();
        for (String line : LogBus.lines()) {
            sb.append(line).append('\n');
        }
        ClipboardManager manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager == null) {
            Toast.makeText(this, "当前系统不支持剪贴板", Toast.LENGTH_SHORT).show();
            return;
        }
        manager.setPrimaryClip(ClipData.newPlainText("CarWithin 日志", sb.toString()));
        Toast.makeText(this, "已复制 " + LogBus.lines().size() + " 行日志", Toast.LENGTH_SHORT).show();
    }

    private void clearLog() {
        LogBus.clear();
        CrashGuard.clearLastCrash(this);
        render();
        Toast.makeText(this, "屏幕日志已清空，文件记录仍保留", Toast.LENGTH_SHORT).show();
    }

    private void addFooter(LinearLayout root) {
        TextView footer = new TextView(this);
        footer.setText("v" + appVersion() + "  ·  AGPL-3.0\n独立社区项目 · 与厂商无官方关联");
        footer.setTextSize(11f);
        footer.setTextColor(Color.parseColor(BORDER));
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, dp(18), 0, 0);
        root.addView(footer);
    }

    /* ---------------- 权限与投屏控制 ---------------- */

    private void requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATION);
        }
    }

    private void addSizePicker(LinearLayout card) {
        TextView label = new TextView(this);
        label.setText("仪表分辨率");
        label.setTextSize(13f);
        label.setTypeface(null, Typeface.BOLD);
        label.setTextColor(Color.parseColor(TEXT));
        label.setPadding(0, 0, 0, dp(4));
        card.addView(label);

        sizeSpinner = new Spinner(this);
        List<VehicleProfile.FrameSize> choices = VehicleProfile.sizeChoices();
        ArrayAdapter<VehicleProfile.FrameSize> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, choices);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sizeSpinner.setAdapter(adapter);
        card.addView(sizeSpinner);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        sizeWidthInput = input("宽", "");
        sizeHeightInput = input("高", "");
        sizeWidthInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        sizeHeightInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half.rightMargin = dp(6);
        sizeWidthInput.setLayoutParams(half);
        sizeHeightInput.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(sizeWidthInput);
        row.addView(sizeHeightInput);
        card.addView(row);

        TextView tip = new TextView(this);
        tip.setText("「跟随仪表」按车机上报的尺寸编码，换尺码不用手填。"
                + "选 7寸、竖屏或自定义后，投屏会固定用这个分辨率。"
                + "自定义填偶数宽高，范围 240–1920。改完直接点开始投屏即可。");
        tip.setTextSize(11f);
        tip.setTextColor(Color.parseColor(MUTED));
        tip.setLineSpacing(0, 1.25f);
        tip.setPadding(0, dp(4), 0, dp(8));
        card.addView(tip);

        VehicleProfile current = session.profile();
        int index = VehicleProfile.sizeChoiceIndex(this,
                current == null ? 1024 : current.width,
                current == null ? 600 : current.height);
        sizeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                refreshSizeFields(position);
                if (!sizeSpinnerReady) return;
                try {
                    applySizeChoice();
                } catch (NumberFormatException e) {
                    LogBus.log("自定义分辨率还没填完，或超出 240–1920");
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        sizeSpinner.setSelection(index);
        refreshSizeFields(index);
        sizeSpinner.post(() -> sizeSpinnerReady = true);
    }

    private void refreshSizeFields(int index) {
        List<VehicleProfile.FrameSize> choices = VehicleProfile.sizeChoices();
        if (index < 0 || index >= choices.size()) return;
        VehicleProfile.FrameSize choice = choices.get(index);
        boolean custom = choice.custom();
        sizeWidthInput.setEnabled(custom);
        sizeHeightInput.setEnabled(custom);
        if (choice.follow()) {
            sizeWidthInput.setText("");
            sizeHeightInput.setText("");
            sizeWidthInput.setHint("自动");
            sizeHeightInput.setHint("自动");
        } else if (!custom) {
            sizeWidthInput.setText(String.valueOf(choice.width));
            sizeHeightInput.setText(String.valueOf(choice.height));
        }
    }

    /** 把页面上的尺码写入配置。返回 false 表示自定义数字无效，调用方应停止投屏。 */
    private boolean applySizeChoice() {
        if (sizeSpinner == null) return true;
        List<VehicleProfile.FrameSize> choices = VehicleProfile.sizeChoices();
        int index = sizeSpinner.getSelectedItemPosition();
        if (index < 0 || index >= choices.size()) return true;
        VehicleProfile.FrameSize choice = choices.get(index);
        if (choice.follow()) {
            VehicleProfile.setFollowDashboard(this, true);
            if (!session.isActive()) session.configure(this);
            LogBus.log("分辨率：跟随仪表自动适配");
            return true;
        }
        int width;
        int height;
        try {
            if (choice.custom()) {
                width = Integer.parseInt(sizeWidthInput.getText().toString().trim());
                height = Integer.parseInt(sizeHeightInput.getText().toString().trim());
            } else {
                width = choice.width;
                height = choice.height;
            }
        } catch (NumberFormatException e) {
            LogBus.log("请先填写自定义宽高，例如 1024 和 600");
            return false;
        }
        if (width < 240 || height < 240 || width > 1920 || height > 1080) {
            LogBus.log("分辨率超出范围，宽高需在 240–1920 之间");
            return false;
        }
        width = width & ~1;
        if (height % 2 != 0) height++;
        VehicleProfile.setFollowDashboard(this, false);
        VehicleProfile profile = session.profile();
        if (profile != null) {
            profile.width = width;
            profile.height = height;
            profile.save(this);
        }
        if (widthInput != null) widthInput.setText(String.valueOf(width));
        if (heightInput != null) heightInput.setText(String.valueOf(height));
        sizeWidthInput.setText(String.valueOf(width));
        sizeHeightInput.setText(String.valueOf(height));
        if (!session.isActive()) session.configure(this);
        LogBus.log("分辨率：手动 " + width + "×" + height);
        return true;
    }

    private void requestCastPermission() {
        if (!applySizeChoice()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQUEST_CAST_PERMISSION);
            return;
        }
        launchProjectionConsent();
    }

    private void launchProjectionConsent() {
        MediaProjectionManager manager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (manager == null) {
            LogBus.log("系统不支持屏幕采集");
            return;
        }
        // 只弹录屏授权；前台服务要等拿到令牌后再启动（Android 14 的顺序要求）。
        try {
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAST_PERMISSION);
        } catch (Throwable e) {
            report("请求录屏授权", e);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_SCAN_QR) {
            onScanResult(resultCode, data);
            return;
        }
        if (requestCode != REQUEST_CAST_PERMISSION) return;
        if (resultCode != RESULT_OK || data == null) {
            LogBus.log("用户取消录屏授权");
            render();
            return;
        }
        try {
            // 录屏令牌交给前台服务：Android 14+ 必须先启动 mediaProjection 类型前台服务，
            // 再调用 getMediaProjection()，顺序在 CastService 内部保证。
            Intent service = new Intent(this, CastService.class)
                    .setAction(CastService.ACTION_START)
                    .putExtra(CastService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(CastService.EXTRA_RESULT_DATA, data);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(service);
            else startService(service);
            LogBus.log("已提交录屏授权，正在启动前台服务");
        } catch (Throwable e) {
            report("启动录屏服务", e);
        }
        render();
    }

    /** 用已保存的热点凭据加入仪表网络；阻塞式 API 丢后台线程。 */
    private void joinSavedHotspot() {
        if (!ZeehoPrefs.hasHotspot(this)) {
            Toast.makeText(this, "还没有热点凭据，先扫二维码或用 adb hotspot 命令写入",
                    Toast.LENGTH_LONG).show();
            return;
        }
        final Context app = getApplicationContext();
        new Thread(() -> {
            try {
                LogBus.log("[hotspot] 加入仪表热点 " + ZeehoPrefs.hotspotSsid(app) + " …");
                ZeehoP2p link = new ZeehoP2p(app);
                boolean ok = link.joinDashboardHotspot(ZeehoPrefs.hotspotSsid(app),
                        ZeehoPrefs.hotspotPsk(app), null, 25_000);
                LogBus.log("[hotspot] 加入结果 " + (ok ? "成功" : "失败"));
                if (ok) {
                    String gw = ZeehoNetwork.guessGateway(app);
                    ZeehoNetwork.Nic nic = ZeehoNetwork.best(app);
                    LogBus.log("[hotspot] 网关 " + gw + "，当前网卡 " + nic);
                    if (gw != null && nic != null) {
                        boolean hit = ZeehoDiscovery.probe(gw,
                                ZeehoConnection.DEFAULT_DISCOVERY_PORT, nic.network, 1500);
                        LogBus.log("[hotspot] 仪表 " + gw + " 探针 " + (hit ? "有响应 ✅" : "无响应（仪表没进投屏页？）"));
                    }
                }
                runOnUiThread(() -> Toast.makeText(this,
                        ok ? "已加入仪表热点，看日志里的网关探针结果" : "加入失败，看日志",
                        Toast.LENGTH_LONG).show());
            } catch (Throwable e) {
                LogBus.log("[hotspot] 异常 " + e);
            }
        }, "join-hotspot-ui").start();
    }

    /** 打开扫码页。相机权限由 ScanActivity 自己申请。 */
    private void startScan() {
        try {
            startActivityForResult(new Intent(this, ScanActivity.class), REQUEST_SCAN_QR);
        } catch (Throwable e) {
            report("打开扫码", e);
        }
    }

    /** 扫码回来：解析热点凭据 → 存入配置 → 提示是否立刻连。 */
    private void onScanResult(int resultCode, Intent data) {
        if (resultCode != RESULT_OK || data == null) return;
        String raw = data.getStringExtra(ScanActivity.EXTRA_QR);
        ZeehoQr.Result qr = ZeehoQr.parse(raw);
        if (qr == null || !qr.hasCredentials()) {
            Toast.makeText(this, "二维码能识别，但不是仪表热点链接", Toast.LENGTH_LONG).show();
            LogBus.log("[扫码] 不是极核热点二维码：" + (raw == null ? "空" : raw.substring(0, Math.min(120, raw.length()))));
            return;
        }
        // 密码 ~/.android 之类的地方不要打 logcat，只打长度和 MAC
        ZeehoPrefs.saveHotspot(this, qr.ssid, qr.password);
        LogBus.log("[扫码] 已读取热点凭据：" + qr.describe());
        Toast.makeText(this,
                "已读到热点 " + qr.ssid + "\n" + (qr.password == null ? "开放网络" : "密码 " + qr.password.length() + " 位")
                        + "，已保存。点「加入仪表热点」即可连",
                Toast.LENGTH_LONG).show();
        // 更新状态卡的配置摘要（如果已经渲染过）
        if (stateHint != null) render();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CAST_PERMISSION && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            launchProjectionConsent();
        }
    }

    /* ---------------- 渲染 ---------------- */

    private void render() {
        String status = session.status();
        stateValue.setText(status);
        stateHint.setText(hintFor(status));
        stateValue.setTextColor(Color.parseColor(colorFor(status)));
        // 网卡列表要显示出来：极核走 Wi-Fi Direct，只有 p2p0 才通得到仪表，
        // 但 wlan0 永远有地址，不显示的话「没连上车机」这件事肉眼看不出来。
        long now = System.currentTimeMillis();
        if (now - nicAt > 2000) {
            nicText = ZeehoNetwork.describe(this);
            nicAt = now;
        }
        detailValue.setText(session.detail() + "\n网卡 " + nicText);
        statsValue.setText(FrameStats.get().report());

        boolean active = session.isActive();
        startButton.setEnabled(!active);
        carlifeButton.setEnabled(!active);
        oneKeyButton.setEnabled(!active);
        testButton.setEnabled(!active);
        stopButton.setEnabled(active);

        List<String> lines = LogBus.lines();
        StringBuilder builder = new StringBuilder();
        int from = Math.max(0, lines.size() - 20);
        for (int i = from; i < lines.size(); i++) {
            builder.append(lines.get(i)).append('\n');
        }
        logValue.setText(builder.length() == 0 ? "暂无日志。" : builder.toString());

        renderPreviewHint();
    }

    private void renderPreviewHint() {
        if (previewHint == null) return;
        // 画布尺寸以手机实际协商出来的为准（848x480），否则等比绘制和触控坐标都会偏。
        int cw = session.carlifeCanvasWidth();
        int chh = session.carlifeCanvasHeight();
        if (cw > 0 && chh > 0 && previewView != null) previewView.setAspect(cw, chh);
        String push = session.outputReady() ? "推仪表：开" : "推仪表：关（仅本地预览）";
        if (previewFrames > 0) {
            previewHint.setText("已解码 " + previewFrames + " 帧 · 平均亮度 " + previewLuma
                    + " · " + push + "\n在画面上直接点/滑即可操作车机（触控回传 TOUCH 通道）");
        } else if (!session.isActive()) {
            previewHint.setText("尚未收到 Car+ 画面。CarLife 链路一旦收到帧，这里会直接显示。");
        } else if (decoder != null && decoder.isStarted()) {
            previewHint.setText("解码器已就绪，等待首个关键帧… · " + push);
        } else {
            previewHint.setText("等待 SPS/PPS（首个关键帧）… · " + push);
        }
    }

    private static String hintFor(String status) {
        if ("STREAMING".equals(status)) return "视频流已推送至仪表，操作请在手机上完成。";
        if ("RUNNING_LOCAL_ONLY".equals(status)) {
            return "仪表未连上，当前只在本地预览。预览卡出画说明「采集→编码→解码→显示」这段是通的（测试图也走同一段）；连上仪表 Wi-Fi 后会自动继续推流。";
        }
        if ("RUNNING".equals(status)) return "采集已启动，等待首帧。";
        if (status.startsWith("FRAME_ERROR")) return "推帧中断，本地预览仍在继续，请看下方日志。";
        if (status.startsWith("ERROR")) return "发生错误，请查看下方运行日志与 docs/TEST-PLAN.md。";
        if (status.startsWith("CARLIFE")) {
            return "CarLife 链路：正在等 Car+ 在 127.0.0.1 打开 7 个端口。"
                    + "用②的「一键：拉起 Car+ 并直连」成功率最高——它先等端口再拉起 Car+，抢那一两秒的窗口。";
        }
        if ("STARTING".equals(status) || "WAITING_DASHBOARD".equals(status)) {
            return "正在与仪表协商，请确认仪表已开启投屏且未连其他手机。";
        }
        return "尚未开始。可先用测试图验证出画，再选择录屏或 CarLife 投屏。";
    }

    private static String colorFor(String status) {
        if ("STREAMING".equals(status)) return GREEN;
        if ("RUNNING_LOCAL_ONLY".equals(status) || "RUNNING".equals(status)) return GREEN;
        if (status.startsWith("ERROR") || status.startsWith("FRAME_ERROR")) return RED;
        if ("IDLE".equals(status)) return MUTED;
        return AMBER;
    }

    /* ---------------- 工具 ---------------- */

    /** 从包管理器读取构建时注入的真实版本号，避免硬编码导致界面版本不更新。 */
    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "unknown";
        }
    }

    private LinearLayout card(String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(CARD));
        bg.setCornerRadius(dp(16));
        bg.setStroke(1, Color.parseColor(BORDER));
        card.setBackground(bg);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));

        TextView label = new TextView(this);
        label.setText(title);
        label.setTextSize(12f);
        label.setTypeface(null, Typeface.BOLD);
        label.setTextColor(Color.parseColor(ACCENT));
        card.addView(label);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        card.setLayoutParams(lp);
        return card;
    }

    private EditText input(String hint, String value) {
        EditText edit = new EditText(this);
        edit.setHint(hint);
        edit.setText(value);
        edit.setTextColor(Color.parseColor(TEXT));
        // 反白看不清的根因：AppTheme 是浅色 Theme.Material，系统默认 edit_text 背景也是浅色，
        // 配上深色字/浅色字都糊。这里显式给输入框套深色底 + 亮边，和卡片配色一致。
        // hint 原来用 BORDER(#334155)，在 #1E293B 底上几乎看不见，提到 MUTED(#94A3B8)。
        edit.setHintTextColor(Color.parseColor(MUTED));
        edit.setTextSize(13f);
        edit.setSingleLine(true);
        GradientDrawable box = new GradientDrawable();
        box.setColor(Color.parseColor("#0F172A"));
        box.setStroke(1, Color.parseColor(BORDER));
        box.setCornerRadius(dp(8));
        edit.setBackground(box);
        edit.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        edit.setLayoutParams(lp);
        return edit;
    }

    private Button button(String text, String color) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14f);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(color));
        bg.setCornerRadius(dp(10));
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }
}
