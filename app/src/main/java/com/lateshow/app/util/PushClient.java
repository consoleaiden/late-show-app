package com.lateshow.app.util;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 「一键推送」客户端：把手机正在播的 m3u8 链接 POST 给同一局域网里的 Selene-TV。
 *
 * <p>协议见电视端 {@code server/RemoteControlServer.kt} 的 {@code POST /api/push}：
 * 请求体 JSON（url / title / positionMs / headers / source / ts），
 * 响应 {@code {"success":bool,"code":int,"msg":string}}。
 *
 * <p>三个能力：
 * <ul>
 *   <li>{@link #push} 推送播放链接（播放页按钮）</li>
 *   <li>{@link #ping} 单端口探活（设置页「测试连接」）</li>
 *   <li>{@link #scanPorts} 端口段扫描 —— 电视端端口从 28256 起、被占用自动 +1，
 *       用户填死一个端口迟早连不上，探活失败时扫一遍最省事</li>
 * </ul>
 *
 * <p>安全约束：因为 {@code network_security_config} 为局域网推送放开了明文，
 * 这里用 {@link #isPrivateHost} 把出口收敛到 RFC1918 私网 / 回环 / 链路本地 / .local 主机名，
 * 公网目标一律拒绝，避免变成任意 HTTP 明文发送器。
 */
public final class PushClient {

    private static final String TAG = "LateShowPush";
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    /** 电视端起始端口（Selene-TV 的 START_PORT）。 */
    public static final int DEFAULT_PORT = 28256;
    /** 扫描范围与电视端的 MAX_PORT_ATTEMPTS=100 对齐。 */
    public static final int SCAN_FROM = 28256;
    public static final int SCAN_TO = 28355;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 推送用：局域网往返，给足余量。 */
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .writeTimeout(7, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build();

    /** 探活/扫描用：电视没开时要快速失败，不能让人干等。 */
    private static final OkHttpClient PROBE = CLIENT.newBuilder()
            .connectTimeout(700, TimeUnit.MILLISECONDS)
            .readTimeout(900, TimeUnit.MILLISECONDS)
            .writeTimeout(900, TimeUnit.MILLISECONDS)
            .build();

    private static final ExecutorService SCAN_POOL = Executors.newFixedThreadPool(16, r -> {
        Thread t = new Thread(r, "push-scan");
        t.setDaemon(true);
        return t;
    });

    private PushClient() { }

    /** 推送结果回调（主线程）。 */
    public interface Cb {
        void onOk(String msg);
        void onErr(String msg);
    }

    /** 探活/扫描结果回调（主线程）。 */
    public interface ProbeCb {
        /**
         * @param port 命中的端口（扫描时用于回填设置，单端口探活即入参本身）
         * @param ms   往返耗时
         */
        void onOk(int port, long ms);
        void onErr(String msg);
    }

    // ==================== 推送 ====================

    /**
     * 推送一条播放链接到电视。
     *
     * @param host      电视 IP（容忍 {@code http://}、路径、{@code :port} 等粘贴残留）
     * @param port      电视端口，非法值回退 {@link #DEFAULT_PORT}
     * @param url       真正在播的 m3u8 地址（{@code decorate} 之后的 streamUrl）
     * @param title     标题，电视播放页顶部展示
     * @param userAgent 手机端浏览器 UA；源站常按 UA 防盗链，不带头电视端大概率 403
     */
    public static void push(String host, int port, String url, String title,
                            String userAgent, Cb cb) {
        final String h = normalizeHost(host);
        if (h.isEmpty()) {
            done(cb, false, "还没设置电视地址");
            return;
        }
        if (!isPrivateHost(h)) {
            done(cb, false, "只支持局域网地址（" + h + " 不像内网 IP）");
            return;
        }
        if (url == null || url.isEmpty()) {
            done(cb, false, "当前没有可推送的播放地址");
            return;
        }
        final int p = (port > 0 && port <= 65535) ? port : DEFAULT_PORT;

        JsonObject body = new JsonObject();
        body.addProperty("url", url);
        body.addProperty("title", title == null ? "" : title);
        // 产品策略「总是从头播」：恒传 0。将来要开接力续播，这里改成传入播放位置即可。
        body.addProperty("positionMs", 0);
        body.addProperty("source", "late-show");
        body.addProperty("ts", System.currentTimeMillis());
        if (userAgent != null && !userAgent.isEmpty()) {
            JsonObject headers = new JsonObject();
            headers.addProperty("User-Agent", userAgent);
            body.add("headers", headers);
        }

        Request req = new Request.Builder()
                .url("http://" + h + ":" + p + "/api/push")
                .post(RequestBody.create(body.toString(), JSON))
                .build();

        CLIENT.newCall(req).enqueue(new Callback() {
            @Override public void onFailure(Call call, IOException e) {
                Log.w(TAG, "push 失败 " + h + ":" + p + " -> " + e);
                done(cb, false, "连不上电视 " + h + ":" + p);
            }

            @Override public void onResponse(Call call, Response resp) {
                int code = resp.code();
                String text = "";
                try {
                    text = resp.body() != null ? resp.body().string() : "";
                } catch (IOException ignored) {
                    // 读不到响应体不影响判断，下面按状态码兜底
                } finally {
                    resp.close();
                }
                boolean ok = code >= 200 && code < 300;
                String msg = "";
                try {
                    JsonObject o = JsonParser.parseString(text).getAsJsonObject();
                    if (o.has("success")) ok = o.get("success").getAsBoolean();
                    if (o.has("msg")) msg = o.get("msg").getAsString();
                } catch (Exception ignored) {
                    // 非 JSON 响应：保持按状态码判断
                }
                Log.i(TAG, "push " + h + ":" + p + " code=" + code + " ok=" + ok + " msg=" + msg);
                done(cb, ok, ok ? "已推送到电视" : ("电视未受理" + (msg.isEmpty() ? "" : "：" + msg)));
            }
        });
    }

    // ==================== 探活 / 扫描 ====================

    /** 单端口探活：GET /api/ping，2xx 且含 "pong" 视为在线。 */
    public static void ping(String host, int port, ProbeCb cb) {
        final String h = normalizeHost(host);
        if (h.isEmpty()) {
            probeErr(cb, "还没设置电视地址");
            return;
        }
        if (!isPrivateHost(h)) {
            probeErr(cb, "只支持局域网地址（" + h + " 不像内网 IP）");
            return;
        }
        final int p = (port > 0 && port <= 65535) ? port : DEFAULT_PORT;
        final long t0 = System.currentTimeMillis();

        PROBE.newCall(new Request.Builder()
                .url("http://" + h + ":" + p + "/api/ping")
                .get()
                .build()).enqueue(new Callback() {
            @Override public void onFailure(Call call, IOException e) {
                probeErr(cb, "无响应（电视端没开或 IP 不对）");
            }

            @Override public void onResponse(Call call, Response resp) {
                long ms = System.currentTimeMillis() - t0;
                boolean ok = false;
                try {
                    String t = resp.body() != null ? resp.body().string() : "";
                    ok = resp.isSuccessful() && t.contains("pong");
                } catch (IOException ignored) {
                    // 读失败按不通处理
                } finally {
                    resp.close();
                }
                if (ok) probeOk(cb, p, ms);
                else probeErr(cb, "端口 " + p + " 有响应但不是 Selene-TV");
            }
        });
    }

    /**
     * 扫描 {@link #SCAN_FROM}~{@link #SCAN_TO}，命中第一个就回调并停止。
     * 电视端端口是动态的（被占用自动 +1），用户填死的端口经常已经失效，
     * 「测试连接」失败后自动扫一遍比让人手动改端口友好得多。
     */
    public static void scanPorts(String host, ProbeCb cb) {
        final String h = normalizeHost(host);
        if (h.isEmpty()) {
            probeErr(cb, "还没设置电视地址");
            return;
        }
        if (!isPrivateHost(h)) {
            probeErr(cb, "只支持局域网地址（" + h + " 不像内网 IP）");
            return;
        }

        final AtomicBoolean settled = new AtomicBoolean(false);
        for (int i = SCAN_FROM; i <= SCAN_TO; i++) {
            final int p = i;
            SCAN_POOL.execute(() -> {
                if (settled.get()) return;
                final long t0 = System.currentTimeMillis();
                try (Response resp = PROBE.newCall(new Request.Builder()
                        .url("http://" + h + ":" + p + "/api/ping")
                        .get()
                        .build()).execute()) {
                    String t = resp.body() != null ? resp.body().string() : "";
                    if (resp.isSuccessful() && t.contains("pong")) {
                        if (settled.compareAndSet(false, true)) {
                            probeOk(cb, p, System.currentTimeMillis() - t0);
                        }
                    }
                } catch (Exception ignored) {
                    // 端口没开：正常情况，继续扫下一个
                }
            });
        }

        // 兜底：全部扫完仍未命中就报失败。16 线程 × 100 端口 × 0.9s 上限 ≈ 6s，
        // 局域网内 connection refused 通常毫秒级返回，实际远快于此。
        MAIN.postDelayed(() -> {
            if (settled.compareAndSet(false, true)) {
                probeErr(cb, "在 " + SCAN_FROM + "-" + SCAN_TO + " 没找到电视，确认电视端 App 正在运行");
            }
        }, 6000);
    }

    // ==================== 工具 ====================

    /** 归一化用户输入的地址：去掉 scheme / 路径 / 端口，只留 host。 */
    public static String normalizeHost(String host) {
        if (host == null) return "";
        String h = host.trim();
        if (h.startsWith("http://")) h = h.substring(7);
        else if (h.startsWith("https://")) h = h.substring(8);
        int slash = h.indexOf('/');
        if (slash >= 0) h = h.substring(0, slash);
        int colon = h.indexOf(':');
        if (colon > 0 && colon == h.lastIndexOf(':')) h = h.substring(0, colon);
        return h.trim();
    }

    /**
     * 是否允许明文推送到该主机。
     *
     * <p>只放行 RFC1918 私网、回环、链路本地，以及 {@code .local} / 无点主机名（mDNS 常见形态）。
     * 这条校验是「全局放开明文」之后唯一的出口约束，改动前请先读
     * {@code res/xml/network_security_config.xml} 的说明。
     */
    public static boolean isPrivateHost(String host) {
        String h = normalizeHost(host).toLowerCase();
        if (h.isEmpty()) return false;
        if ("localhost".equals(h)) return true;

        String[] parts = h.split("\\.");
        if (parts.length == 4) {
            try {
                int a = Integer.parseInt(parts[0]);
                int b = Integer.parseInt(parts[1]);
                if (a == 10) return true;                       // 10.0.0.0/8
                if (a == 127) return true;                      // 回环
                if (a == 192 && b == 168) return true;          // 192.168.0.0/16
                if (a == 172 && b >= 16 && b <= 31) return true; // 172.16.0.0/12
                if (a == 169 && b == 254) return true;          // 链路本地
            } catch (NumberFormatException ignored) {
                // 不是点分十进制，往下按主机名处理
            }
            return false;
        }
        // 主机名：只接受 .local 或单段名（如 nas、tv），其余视为公网
        return h.endsWith(".local") || h.indexOf('.') < 0;
    }

    private static void done(final Cb cb, final boolean ok, final String msg) {
        if (cb == null) return;
        MAIN.post(() -> {
            if (ok) cb.onOk(msg);
            else cb.onErr(msg);
        });
    }

    private static void probeOk(final ProbeCb cb, final int port, final long ms) {
        if (cb == null) return;
        MAIN.post(() -> cb.onOk(port, ms));
    }

    private static void probeErr(final ProbeCb cb, final String msg) {
        if (cb == null) return;
        MAIN.post(() -> cb.onErr(msg));
    }
}
