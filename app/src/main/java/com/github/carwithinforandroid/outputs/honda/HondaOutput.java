package com.github.carwithinforandroid.outputs.honda;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Network;
import android.os.Build;

import com.github.carwithinforandroid.core.DashboardOutput;
import com.github.carwithinforandroid.core.FrameStats;
import com.github.carwithinforandroid.core.LogBus;
import com.github.carwithinforandroid.core.VehicleProfile;
import com.github.carwithinforandroid.core.VideoFrame;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoDiscovery;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoIdentity;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoNetwork;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoP2p;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoPrefs;

import java.io.IOException;
import java.security.GeneralSecurityException;

/** NWT150 输出。组网和发现复用极核工程里已经写好的网卡扫描，会话本身走本田 PXC。 */
public final class HondaOutput implements DashboardOutput {

    private HondaConnection connection;
    private ZeehoP2p p2p;
    private VehicleProfile profile;

    public void configure(VehicleProfile profile) {
        this.profile = profile;
    }

    @Override
    public void start(Context context, int width, int height, int fps) throws IOException {
        int localWidth = width > 0 ? width : (profile == null ? 1024 : profile.width);
        int localHeight = height > 0 ? height : (profile == null ? 600 : profile.height);
        ZeehoIdentity identity;
        try {
            identity = ZeehoIdentity.load(context);
        } catch (GeneralSecurityException e) {
            throw new IOException("本机身份初始化失败", e);
        }
        LogBus.log("本机网卡：" + ZeehoNetwork.describe(context));
        String configuredTarget = VehicleProfile.targetIp(context);
        if (configuredTarget != null && configuredTarget.trim().isEmpty()) configuredTarget = null;
        int discoveryPort = profile == null ? HondaConnection.DEFAULT_DISCOVERY_PORT : profile.discoveryPort;
        String autoTarget = configuredTarget == null ? probeExisting(context, discoveryPort) : null;
        if (autoTarget == null && configuredTarget == null && ZeehoPrefs.hasHotspot(context)) {
            LogBus.log("现有网卡找不到仪表，尝试加入仪表热点 " + ZeehoPrefs.hotspotSsid(context));
            ZeehoP2p hotspotLink = new ZeehoP2p(context);
            p2p = hotspotLink;
            if (hotspotLink.joinDashboardHotspot(ZeehoPrefs.hotspotSsid(context),
                    ZeehoPrefs.hotspotPsk(context), null, 25_000)) {
                autoTarget = probeExisting(context, discoveryPort);
                if (autoTarget == null) autoTarget = ZeehoNetwork.guessGateway(context);
            }
        }
        ZeehoNetwork.Nic nic = ZeehoNetwork.best(context);
        if (nic == null) {
            throw new IOException("当前没有局域网。请先把手机连上 NWT150 仪表 Wi-Fi");
        }
        Network network = p2p != null && p2p.network() != null ? p2p.network() : nic.network;
        String targetIp = configuredTarget != null ? configuredTarget : autoTarget;
        if (targetIp == null || targetIp.isEmpty()) {
            targetIp = ZeehoNetwork.guessGateway(context);
        }
        boolean follow = VehicleProfile.followDashboard(context);
        LogBus.log("NWT150 目标 " + targetIp + "，编码 " + localWidth + "×" + localHeight
                + (follow ? "，跟随仪表" : "，手动尺寸"));
        HondaConnection created = new HondaConnection(nic.ip, targetIp, identity,
                context.getPackageName(), versionCode(context),
                Build.MODEL, String.valueOf(Build.VERSION.SDK_INT),
                localWidth, localHeight, discoveryPort, network, follow);
        connection = created;
        try {
            created.start();
            ZeehoPrefs.saveLastTarget(context, created.targetIp());
        } catch (IOException e) {
            created.close();
            connection = null;
            throw e;
        } catch (GeneralSecurityException e) {
            created.close();
            connection = null;
            throw new IOException("仪表会话握手失败", e);
        }
    }

    @Override
    public void onFrame(VideoFrame frame) throws IOException {
        if (connection != null) {
            connection.sendFrame(frame);
            FrameStats.get().onSent();
        }
    }

    @Override
    public void stop() {
        if (connection != null) {
            connection.close();
            connection = null;
        }
        if (p2p != null) {
            p2p.close();
            p2p = null;
        }
    }

    @Override
    public String status() {
        return connection == null ? "IDLE" : connection.status();
    }

    @Override
    public String targetIp() {
        return connection == null ? null : connection.targetIp();
    }

    public int negotiatedWidth() {
        return connection == null ? 0 : connection.negotiatedWidth();
    }

    public int negotiatedHeight() {
        return connection == null ? 0 : connection.negotiatedHeight();
    }

    private static String probeExisting(Context context, int port) {
        ZeehoNetwork.Nic nic = ZeehoNetwork.best(context);
        if (nic == null) return null;
        String last = ZeehoPrefs.lastTarget(context);
        if (last != null && ZeehoDiscovery.probe(last, port, nic.network, 800)) {
            LogBus.log("上次的仪表地址 " + last + " 仍然通");
            return last;
        }
        String gateway = ZeehoNetwork.guessGateway(context);
        if (gateway != null && ZeehoDiscovery.probe(gateway, port, nic.network, 800)) {
            LogBus.log("网关 " + gateway + " 接受投屏探测");
            return gateway;
        }
        LogBus.log("在 " + nic.ip + " 网段找 " + port + " …");
        java.util.List<String> found = ZeehoDiscovery.discover(nic.ip, port, nic.network);
        return found.isEmpty() ? null : found.get(0);
    }

    private static int versionCode(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            return 1;
        }
    }
}
