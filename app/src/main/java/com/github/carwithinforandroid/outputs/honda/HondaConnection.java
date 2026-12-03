package com.github.carwithinforandroid.outputs.honda;

import android.util.Base64;

import com.github.carwithinforandroid.core.LogBus;
import com.github.carwithinforandroid.core.VideoFrame;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoIdentity;
import com.github.carwithinforandroid.outputs.zeeho.ZeehoProtocol;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 五羊本田 NWT150 的 PXC / EasyConn 会话。
 * 端口和命令对照 CarWithin-wuyang 的 PxcConnection：10922 控制、10921 媒体、10920 视频、10930 探测。
 * 帧格式复用极核移植过来的 TailingProtocol，不走极核 10710/10711 和同屏启动序列。
 */
public final class HondaConnection {

    public static final int CONTROL_PORT = 10922;
    public static final int MEDIA_PORT = 10921;
    public static final int VIDEO_PORT = 10920;
    public static final int DEFAULT_DISCOVERY_PORT = 10930;

    private static final int CMD_PROBE = 0x70000010;
    private static final int CMD_PROBE_ACK = 0x70000011;
    private static final int CMD_CLIENT_INFO = 0x10010;
    private static final int CMD_CHECK_SN = 0x103e0;
    private static final int CMD_TIME = 0x10450;
    private static final int CMD_NIGHT = 0x10200;
    private static final int CMD_SN_RESULT = 0x201c0;

    private static final int MEDIA_CONFIG = 16;
    private static final int MEDIA_VERSION = 48;
    private static final int MEDIA_HEARTBEAT = 64;
    private static final int MEDIA_EXTEND = 96;
    private static final int MEDIA_START = 112;
    private static final int MEDIA_NEXT = 114;

    private final int encodeWidth;
    private final int encodeHeight;
    private final boolean followDashboard;
    private final int discoveryPort;
    private final String localIp;
    private String targetIp;
    private final android.net.Network network;
    private final ZeehoIdentity identity;
    private final String packageName;
    private final String phoneModel;
    private final String osVersion;
    private final int versionCode;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<ServerSocket> servers = new CopyOnWriteArrayList<>();
    private final List<Socket> peers = new CopyOnWriteArrayList<>();
    private final BlockingQueue<Boolean> frameRequests = new LinkedBlockingQueue<>();

    private volatile boolean closed;
    private volatile boolean configured;
    private volatile boolean mediaReady;
    private volatile boolean sentPrefix;
    private volatile int negotiatedWidth;
    private volatile int negotiatedHeight;
    private volatile int framesSent;
    private volatile Socket videoSocket;
    private volatile String state = "IDLE";

    public HondaConnection(String localIp, String targetIp, ZeehoIdentity identity,
                           String packageName, int versionCode, String phoneModel, String osVersion,
                           int width, int height, int discoveryPort, android.net.Network network,
                           boolean followDashboard) {
        this.localIp = localIp;
        this.targetIp = targetIp;
        this.identity = identity;
        this.packageName = packageName;
        this.versionCode = versionCode;
        this.phoneModel = phoneModel;
        this.osVersion = osVersion;
        this.encodeWidth = width;
        this.encodeHeight = height;
        this.followDashboard = followDashboard;
        this.discoveryPort = discoveryPort > 0 ? discoveryPort : DEFAULT_DISCOVERY_PORT;
        this.network = network;
    }

    public void start() throws IOException, GeneralSecurityException {
        if (targetIp == null || targetIp.isEmpty()) {
            throw new IOException("没有仪表地址。请把手机连上 NWT150 仪表 Wi-Fi，或手填仪表 IP");
        }
        listen(CONTROL_PORT, this::handleControl);
        listen(MEDIA_PORT, this::handleMedia);
        listen(VIDEO_PORT, this::handleVideo);
        LogBus.log("NWT150 已监听 " + localIp + ":" + CONTROL_PORT + "/" + MEDIA_PORT + "/" + VIDEO_PORT);
        probe();
        long deadline = System.currentTimeMillis() + 20_000;
        while (!closed && System.currentTimeMillis() < deadline) {
            if (configured && mediaReady && videoSocket != null) {
                state = "STREAMING";
                LogBus.log("NWT150 媒体协商完成，等待仪表逐帧拉取");
                return;
            }
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待媒体协商被中断", e);
            }
        }
        throw new IOException("仪表未完成媒体协商。请确认 NWT150 停在「手机互联 / 投屏」页面，并退出官方投屏");
    }

    private void probe() throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 4; attempt++) {
            try (Socket socket = new Socket()) {
                pin(socket);
                socket.bind(new InetSocketAddress(localIp, 0));
                socket.connect(new InetSocketAddress(targetIp, discoveryPort), 3000);
                socket.setSoTimeout(4000);
                JSONObject body = new JSONObject();
                body.put("phoneType", "Android");
                body.put("packageName", packageName);
                write(socket, ZeehoProtocol.control(CMD_PROBE, 0, body.toString().getBytes(StandardCharsets.UTF_8)));
                ZeehoProtocol.Control reply = ZeehoProtocol.readControl(socket.getInputStream());
                String text = new String(reply.payload, StandardCharsets.UTF_8);
                LogBus.log("探测#" + attempt + " ← 0x" + Long.toHexString(reply.command) + " " + text);
                JSONObject object = new JSONObject(stripNul(reply.payload));
                if (reply.command != CMD_PROBE_ACK || !object.optBoolean("status")) {
                    throw new IOException("仪表拒绝了投屏探测：" + text);
                }
                LogBus.log("NWT150 同意投屏，等待回连");
                return;
            } catch (Exception e) {
                last = e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
                LogBus.log("探测第 " + attempt + " 次失败：" + e.getMessage());
                if (attempt < 4) {
                    try {
                        Thread.sleep(1200);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("探测被中断", interrupted);
                    }
                }
            }
        }
        throw last == null ? new IOException("探测仪表超时") : last;
    }

    private void handleControl(Socket socket) {
        try (socket) {
            while (!closed) {
                ZeehoProtocol.Control request = ZeehoProtocol.readControl(socket.getInputStream());
                int command = (int) request.command;
                switch (command) {
                    case CMD_CLIENT_INFO:
                        write(socket, ZeehoProtocol.control(command + 1, 0, clientInfo(request)));
                        break;
                    case CMD_CHECK_SN:
                        write(socket, ZeehoProtocol.control(command + 1, 0, new byte[0]));
                        write(socket, ZeehoProtocol.control(CMD_SN_RESULT, 0, snResult(request)));
                        LogBus.log("SN 校验通过");
                        break;
                    case CMD_TIME:
                        write(socket, ZeehoProtocol.control(command + 1, 0, timeReply()));
                        break;
                    case CMD_NIGHT:
                        logNight(request);
                        write(socket, ZeehoProtocol.control(command + 1, 0, new byte[0]));
                        break;
                    case 0x80000010:
                    case 0x20021:
                    case 0x20031:
                    case 0x204c1:
                    case 0x20491:
                    case 0x20051:
                    case 0x20591:
                    case 0x205a1:
                    case 0x70000001:
                        break;
                    default:
                        write(socket, ZeehoProtocol.control(command + 1, 0, new byte[0]));
                        break;
                }
            }
        } catch (Exception e) {
            if (!closed) LogBus.log("控制通道异常：" + e.getMessage());
        }
    }

    private byte[] clientInfo(ZeehoProtocol.Control request) throws IOException, GeneralSecurityException {
        JSONObject object = json(request.payload);
        String name = object.optString("HUName", object.optString("huName", "-"));
        String huid = object.optString("HUID", object.optString("huid", ""));
        if (huid.isEmpty()) throw new IOException("仪表自报身份缺少 HUID");
        JSONObject reply = new JSONObject();
        try {
            reply.put("pxcVersion", "1.0.2");
            reply.put("phoneUUID", identity.phoneId());
            reply.put("phoneBrand", "Android");
            reply.put("phoneModel", phoneModel);
            reply.put("phoneOsVersion", osVersion);
            reply.put("phoneOs", "Android");
            reply.put("package", packageName);
            reply.put("versionCode", versionCode);
            reply.put("token", 0);
            reply.put("pubkey", Base64.encodeToString(identity.publicKeyDer(), Base64.NO_WRAP));
            reply.put("encryptedHUID", Base64.encodeToString(identity.sign(huid), Base64.NO_WRAP));
            reply.put("bluetoothName", "NWT150");
            reply.put("supportH264IFrame", true);
            reply.put("supportFunction", 0);
            reply.put("appVersionFingerPrint", "nwt150-android");
        } catch (JSONException e) {
            throw new IOException("构造身份应答失败", e);
        }
        LogBus.log("仪表型号=" + name + " HUID=" + huid + "，已回应本机 RSA 身份");
        return reply.toString().getBytes(StandardCharsets.UTF_8);
    }

    private byte[] snResult(ZeehoProtocol.Control request) throws IOException {
        String sn = "";
        try {
            sn = json(request.payload).optString("sn", "");
        } catch (IOException ignored) {
            sn = "";
        }
        JSONObject result = new JSONObject();
        try {
            result.put("isOk", true);
            result.put("errCode", 0);
            result.put("errMsg", "");
            result.put("id", sn);
            result.put("client_set", "easy_conn");
        } catch (JSONException e) {
            throw new IOException("构造 SN 应答失败", e);
        }
        return result.toString().getBytes(StandardCharsets.UTF_8);
    }

    private byte[] timeReply() throws IOException {
        long now = System.currentTimeMillis();
        JSONObject reply = new JSONObject();
        try {
            reply.put("time", now);
            reply.put("currentTime", now + java.util.TimeZone.getDefault().getOffset(now));
            reply.put("currentTimeZone", java.util.TimeZone.getDefault().getID());
        } catch (JSONException e) {
            throw new IOException("构造时间应答失败", e);
        }
        return reply.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void logNight(ZeehoProtocol.Control request) {
        try {
            JSONObject object = json(request.payload);
            if (object.has("night")) {
                LogBus.log(object.getBoolean("night") ? "仪表切换为夜间" : "仪表切换为白天");
            }
        } catch (Exception ignored) {
            LogBus.log("收到日夜模式命令");
        }
    }

    private void handleMedia(Socket socket) {
        serveAuxiliary(socket, MEDIA_PORT);
    }

    private void handleVideo(Socket socket) {
        videoSocket = socket;
        serveAuxiliary(socket, VIDEO_PORT);
        videoSocket = null;
    }

    private void serveAuxiliary(Socket socket, int port) {
        try (socket) {
            while (!closed) {
                ZeehoProtocol.Auxiliary request = ZeehoProtocol.readAuxiliary(socket.getInputStream());
                switch (request.command) {
                    case MEDIA_CONFIG:
                        write(socket, ZeehoProtocol.auxiliary(MEDIA_CONFIG + 1, request.token, configReply(request)));
                        configured = true;
                        break;
                    case MEDIA_VERSION:
                        write(socket, ZeehoProtocol.auxiliary(MEDIA_VERSION + 1, request.token, versionPayload()));
                        break;
                    case MEDIA_HEARTBEAT:
                        write(socket, ZeehoProtocol.auxiliary(MEDIA_HEARTBEAT + 1, request.token, new byte[0]));
                        break;
                    case MEDIA_EXTEND:
                        write(socket, ZeehoProtocol.auxiliary(MEDIA_EXTEND + 1, request.token,
                                "{\"state\":0}".getBytes(StandardCharsets.UTF_8)));
                        break;
                    case MEDIA_START:
                        if (!configured) throw new IOException("仪表在媒体配置前请求开流");
                        mediaReady = true;
                        write(socket, ZeehoProtocol.auxiliary(MEDIA_START + 1, request.token, new byte[0]));
                        LogBus.log("仪表要求开流，已回 113");
                        break;
                    case MEDIA_NEXT:
                        frameRequests.offer(Boolean.TRUE);
                        break;
                    case 32:
                        LogBus.log("收到触摸命令。NWT150 通常没有触屏，已忽略");
                        break;
                    default:
                        LogBus.log("媒体 TCP" + port + " 未命名命令 " + request.command);
                        break;
                }
            }
        } catch (Exception e) {
            if (!closed) LogBus.log("TCP" + port + " 中断：" + e.getMessage());
        }
    }

    private byte[] configReply(ZeehoProtocol.Auxiliary request) {
        byte[] body = request.payload;
        int reportedW = body.length >= 2 ? ZeehoProtocol.u16(body, 0) : 0;
        int reportedH = body.length >= 4 ? ZeehoProtocol.u16(body, 2) : 0;
        int encoder = body.length >= 12 ? (int) ZeehoProtocol.u32(body, 8) : 2;
        if (encoder == 0) encoder = 2;
        int ext = body.length >= 30 ? body[29] & 0xff : 0;
        int width;
        int height;
        if (!followDashboard && encodeWidth >= 240 && encodeHeight >= 240) {
            width = encodeWidth & ~1;
            height = encodeHeight % 2 == 0 ? encodeHeight : encodeHeight + 1;
            LogBus.log("使用手动分辨率 " + width + "×" + height + "（仪表上报 " + reportedW + "×" + reportedH + "）");
        } else {
            // 自动适配：回仪表自己报的偶数尺寸。强行回更大的预设会黑屏。
            width = reportedW >= 240 && reportedW <= 1920 ? (reportedW & ~1) : (encodeWidth & ~1);
            height = reportedH >= 240 && reportedH <= 1080
                    ? (reportedH % 2 == 0 ? reportedH : reportedH + 1)
                    : (encodeHeight % 2 == 0 ? encodeHeight : encodeHeight + 1);
            LogBus.log("跟随仪表 " + reportedW + "×" + reportedH + "，回 " + width + "×" + height);
        }
        negotiatedWidth = width;
        negotiatedHeight = height;
        ByteBuffer buffer = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(encoder);
        buffer.putShort((short) width);
        buffer.putShort((short) height);
        byte[] payload = buffer.array();
        payload[8] = (byte) ext;
        return payload;
    }

    private static byte[] versionPayload() {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(3).putInt(1).array();
    }

    public void sendFrame(VideoFrame frame) throws IOException {
        Socket socket = videoSocket;
        if (!mediaReady || socket == null || closed) return;
        if (!sentPrefix && !frame.keyframe) return;
        boolean requested;
        try {
            requested = frameRequests.poll(2, TimeUnit.SECONDS) != null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等待仪表拉帧被中断", e);
        }
        if (!requested || closed) return;
        try {
            write(socket, ZeehoProtocol.h264(frame.accessUnit, !sentPrefix));
        } catch (IllegalArgumentException e) {
            LogBus.log("跳过无效画面：" + e.getMessage());
            return;
        }
        sentPrefix = true;
        framesSent++;
        if (framesSent <= 5 || framesSent % 60 == 0) {
            LogBus.log("已送第 " + framesSent + " 帧 " + frame.accessUnit.length + " 字节"
                    + (frame.keyframe ? " 关键帧" : ""));
        }
    }

    public int negotiatedWidth() {
        return negotiatedWidth;
    }

    public int negotiatedHeight() {
        return negotiatedHeight;
    }

    public String status() {
        return state;
    }

    public String targetIp() {
        return targetIp;
    }

    public void close() {
        closed = true;
        for (ServerSocket server : servers) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
        for (Socket peer : peers) {
            try {
                peer.close();
            } catch (IOException ignored) {
            }
        }
        pool.shutdownNow();
    }

    private void listen(int port, SocketHandler handler) throws IOException {
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(localIp, port));
        servers.add(server);
        pool.execute(() -> {
            while (!closed) {
                try {
                    Socket socket = server.accept();
                    pin(socket);
                    peers.add(socket);
                    LogBus.log("仪表回连 TCP" + port + " 来自 " + socket.getInetAddress().getHostAddress());
                    pool.execute(() -> handler.handle(socket));
                } catch (IOException e) {
                    if (!closed) LogBus.log("监听 " + port + " 结束：" + e.getMessage());
                }
            }
        });
    }

    private void pin(Socket socket) {
        if (network == null || socket == null) return;
        try {
            network.bindSocket(socket);
        } catch (Exception e) {
            LogBus.log("绑定网络失败（继续用默认路由）：" + e.getMessage());
        }
    }

    private static void write(Socket socket, byte[] data) throws IOException {
        OutputStream out = socket.getOutputStream();
        synchronized (out) {
            out.write(data);
            out.flush();
        }
    }

    private static JSONObject json(byte[] payload) throws IOException {
        try {
            return new JSONObject(stripNul(payload));
        } catch (JSONException e) {
            throw new IOException("控制 JSON 无效", e);
        }
    }

    private static String stripNul(byte[] payload) {
        int end = payload.length;
        while (end > 0 && payload[end - 1] == 0) end--;
        return new String(payload, 0, end, StandardCharsets.UTF_8);
    }

    private interface SocketHandler {
        void handle(Socket socket);
    }
}
