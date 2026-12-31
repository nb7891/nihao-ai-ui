package com.nihao.ai;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.StatFs;
import android.provider.Settings;
import android.webkit.WebView;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;

/**
 * 高级诊断：记录最近一次完整错误，一键检测网络/登录/签名/WebView 等并生成可复制报告。
 * 报告不含密码、登录 token、API Key（只报有无与长度）。
 */
public final class Diag {
    private Diag() {}

    public interface Callback { void onReport(String report); }

    // ------------------------------------------------------------ 错误记录
    public static void record(Context ctx, String where, String detail) {
        try {
            String clean = sanitize(detail == null ? "" : detail);
            if (clean.length() > 3000) clean = clean.substring(0, 3000) + "…";
            ctx.getSharedPreferences("nihao_ai", Context.MODE_PRIVATE).edit()
                    .putString("diag_last_where", where)
                    .putString("diag_last_detail", clean)
                    .putLong("diag_last_time", System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignored) {}
    }

    public static String sanitize(String s) {
        if (s == null) return "";
        // 去掉疑似 token/key 长串，保留可读错误信息
        return s.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._\\-]{12,}", "$1***")
                .replaceAll("(?i)\"(token|password|api[_-]?key)\"\\s*:\\s*\"[^\"]*\"", "\"$1\":\"***\"")
                .replaceAll("[A-Za-z0-9_\\-]{48,}", "***");
    }

    private static String lastError(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("nihao_ai", Context.MODE_PRIVATE);
        long t = p.getLong("diag_last_time", 0);
        if (t == 0) return "无记录";
        return fmtTime(t) + " [" + p.getString("diag_last_where", "?") + "] "
                + p.getString("diag_last_detail", "");
    }

    private static String fmtTime(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date(ms));
    }

    // ------------------------------------------------------------ 快速摘要（聊天失败复制用，同步无网络）
    public static String quickSummary(Context ctx, Store store) {
        StringBuilder sb = new StringBuilder();
        sb.append("【妳好AI诊断摘要】\n");
        appendBasic(ctx, store, sb);
        sb.append("最近错误: ").append(lastError(ctx)).append('\n');
        return sb.toString();
    }

    private static void appendBasic(Context ctx, Store store, StringBuilder sb) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            int minSdk = pi.applicationInfo != null ? pi.applicationInfo.minSdkVersion : 0;
            sb.append("应用: 妳好AI ").append(pi.versionName)
                    .append(" (vc").append(pi.versionCode).append(") ")
                    .append(minSdk >= 33 ? "主版(安卓13+)" : "低版(安卓10-12)")
                    .append(" minSdk=").append(minSdk)
                    .append(" targetSdk=").append(pi.applicationInfo.targetSdkVersion).append('\n');
        } catch (Throwable e) {
            sb.append("应用: 读取失败 ").append(e).append('\n');
        }
        sb.append("系统: Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(") ")
                .append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" / ").append(Build.DEVICE).append('\n');
        sb.append("CPU架构: ").append(String.join(",", Build.SUPPORTED_ABIS)).append('\n');
        sb.append("本机时间: ").append(fmtTime(System.currentTimeMillis()))
                .append(" 时区=").append(java.util.TimeZone.getDefault().getID())
                .append(" 自动校时=").append(autoTime(ctx)).append('\n');
        sb.append("登录: ").append(store.isLoggedIn()
                        ? "已登录 用户=" + store.username() + " token长度=" + store.authToken().length()
                        : "未登录")
                .append(" 当前模型=").append(store.modelChoice())
                .append(" 搜索=").append(store.webSearch()).append('\n');
        sb.append("签名校验: ").append(verifySignature(ctx) ? "通过" : "失败/异常").append('\n');
        sb.append("WebView: ").append(webViewInfo(ctx)).append('\n');
        sb.append("网络类型: ").append(networkType(ctx)).append('\n');
    }

    private static String autoTime(Context ctx) {
        try {
            return Settings.Global.getInt(ctx.getContentResolver(),
                    Settings.Global.AUTO_TIME, -1) == 1 ? "开" : "关/未知";
        } catch (Throwable e) { return "未知"; }
    }

    private static boolean verifySignature(Context ctx) {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(
                    ctx.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            android.content.pm.Signature[] sigs = info.signingInfo.getApkContentsSigners();
            if (sigs == null || sigs.length == 0) return false;
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(sigs[0].toByteArray());
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02X", b));
            String expected = Store.d(
                    "GW5sGWJraxxva29qaG9pYxwbHGhjahhiHmMcHhloa2JsbxxibBkZYmwbaW1vGRtibhwfHG4ea2xuHxweaxhsaA==");
            return expected.equals(hex.toString());
        } catch (Throwable e) { return false; }
    }

    private static String webViewInfo(Context ctx) {
        try {
            PackageInfo wv = WebView.getCurrentWebViewPackage();
            if (wv == null) return "无可用WebView(人机验证/浏览器会失败)";
            return wv.packageName + " " + wv.versionName;
        } catch (Throwable e) {
            return "读取失败 " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    private static String networkType(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "未知";
            Network n = cm.getActiveNetwork();
            if (n == null) return "无网络";
            NetworkCapabilities cap = cm.getNetworkCapabilities(n);
            if (cap == null) return "未知";
            String type = cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "WiFi"
                    : cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "移动数据"
                    : cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "以太网" : "其他";
            return type + (cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ? "(系统判定可上网)" : "(系统判定未验证上网)")
                    + (cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? " +VPN/代理" : "");
        } catch (Throwable e) { return "未知 " + e.getClass().getSimpleName(); }
    }

    // ------------------------------------------------------------ 完整报告（后台线程跑网络检测）
    public static void buildReport(Context ctx, Store store, Callback cb) {
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            StringBuilder hints = new StringBuilder();
            sb.append("【妳好AI高级诊断报告】").append(fmtTime(System.currentTimeMillis())).append('\n');
            appendBasic(ctx, store, sb);

            // 权限与存储
            try {
                sb.append("悬浮窗权限: ").append(Settings.canDrawOverlays(ctx) ? "已开" : "未开")
                        .append(" 通知权限: ").append(Build.VERSION.SDK_INT >= 33
                                ? (ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                                        == PackageManager.PERMISSION_GRANTED ? "已开" : "未开")
                                : "安卓12及以下无需")
                        .append(" 允许安装: ").append(ctx.getPackageManager()
                                .canRequestPackageInstalls() ? "已开" : "未开").append('\n');
                StatFs fs = new StatFs(ctx.getFilesDir().getAbsolutePath());
                sb.append("存储剩余: ").append(fs.getAvailableBytes() / 1024 / 1024).append("MB")
                        .append(" 应用数据目录可写: ").append(ctx.getFilesDir().canWrite()).append('\n');
            } catch (Throwable e) {
                sb.append("权限/存储读取失败: ").append(e).append('\n');
            }

            // 三个域名连通性
            String host = hostOf(store.serverBase());
            String domain = host.contains(".") ? host.substring(host.indexOf('.') + 1) : host;
            long skew = checkHost(sb, hints, "更新/账号服务器", store.serverBase() + "/version.json");
            checkHost(sb, hints, "API服务器", "https://api." + domain + "/v1/models");
            checkHost(sb, hints, "自动模型服务器", "https://auto." + domain + "/v1/models");
            if (skew != Long.MIN_VALUE) {
                sb.append("服务器时间偏差: ").append(skew / 1000).append("秒")
                        .append(Math.abs(skew) > 240_000 ? " ← 超过签名容忍(±300秒)，会登录/聊天失败，请开自动校时" : "")
                        .append('\n');
                if (Math.abs(skew) > 240_000) hints.append("· 本机时间不准，开自动校时\n");
            }

            sb.append("最近错误: ").append(lastError(ctx)).append('\n');

            // 自动结论
            try {
                PackageInfo wv = WebView.getCurrentWebViewPackage();
                if (wv == null) hints.append("· 没有可用WebView，人机验证过不了，去应用商店更新WebView/Chrome\n");
                else {
                    String v = wv.versionName == null ? "" : wv.versionName;
                    int major = 0;
                    try { major = Integer.parseInt(v.split("\\.")[0]); } catch (Throwable ignored) {}
                    if (major > 0 && major < 100)
                        hints.append("· WebView版本太旧(").append(v).append(")，人机验证可能白屏/过不了，更新WebView或Chrome\n");
                }
            } catch (Throwable ignored) {}
            if (!store.isLoggedIn()) hints.append("· 当前未登录，先登录再聊天\n");
            if (!verifySignature(ctx)) hints.append("· 签名校验失败，安装包可能被改过，重新下载官方包\n");
            sb.append("结论提示:\n").append(hints.length() == 0
                    ? "· 各项正常。若仍失败，把本报告整段发给开发者\n" : hints.toString());
            cb.onReport(sb.toString());
        }, "diag").start();
    }

    private static String hostOf(String url) {
        try { return new URL(url).getHost(); } catch (Throwable e) { return ""; }
    }

    /** 返回服务器时间偏差ms（拿不到返回 Long.MIN_VALUE）。 */
    private static long checkHost(StringBuilder sb, StringBuilder hints, String label, String urlStr) {
        long skew = Long.MIN_VALUE;
        try {
            URL url = new URL(urlStr);
            long t0 = System.currentTimeMillis();
            InetAddress[] addrs = InetAddress.getAllByName(url.getHost());
            long dnsMs = System.currentTimeMillis() - t0;
            StringBuilder ips = new StringBuilder();
            for (InetAddress a : addrs) {
                if (ips.length() > 0) ips.append(',');
                ips.append(a.getHostAddress());
            }
            t0 = System.currentTimeMillis();
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("User-Agent", "NihaoAI-Diag");
            int code = conn.getResponseCode();
            long httpMs = System.currentTimeMillis() - t0;
            String tls = "";
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection https = (HttpsURLConnection) conn;
                try {
                    tls = " TLS套件=" + https.getCipherSuite();
                    Certificate[] certs = https.getServerCertificates();
                    if (certs.length > 0 && certs[0] instanceof X509Certificate) {
                        tls += " 证书到期=" + fmtTime(
                                ((X509Certificate) certs[0]).getNotAfter().getTime());
                    }
                } catch (Throwable ignored) {}
            }
            long serverDate = conn.getDate();
            if (serverDate > 0) skew = System.currentTimeMillis() - serverDate;
            // 读一点响应确认不是拦截页
            String body = "";
            try {
                InputStream in = code >= 200 && code < 400
                        ? conn.getInputStream() : conn.getErrorStream();
                if (in != null) {
                    byte[] buf = new byte[300];
                    int n = in.read(buf);
                    if (n > 0) body = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8)
                            .replaceAll("\\s+", " ");
                    in.close();
                }
            } catch (Throwable ignored) {}
            conn.disconnect();
            sb.append(label).append(' ').append(url.getHost())
                    .append(": DNS ").append(dnsMs).append("ms [").append(ips).append("]")
                    .append(" HTTPS ").append(code).append(' ').append(httpMs).append("ms")
                    .append(tls).append(" 响应:").append(sanitize(body)).append('\n');
            if (code >= 500) hints.append("· ").append(label).append("返回").append(code)
                    .append("，服务器侧问题，稍后再试\n");
        } catch (Throwable e) {
            sb.append(label).append(' ').append(urlStr).append(": 失败 ")
                    .append(e.getClass().getName()).append(": ").append(e.getMessage()).append('\n');
            String m = String.valueOf(e.getMessage());
            if (e instanceof java.net.UnknownHostException)
                hints.append("· ").append(label).append(" DNS解析失败，换网络/关代理/换DNS试试\n");
            else if (e instanceof javax.net.ssl.SSLException)
                hints.append("· ").append(label).append(" TLS握手失败，查本机时间、代理证书或网络拦截\n");
            else if (e instanceof java.net.SocketTimeoutException)
                hints.append("· ").append(label).append(" 连接超时，网络到服务器不通，换WiFi/流量试试\n");
            else hints.append("· ").append(label).append(" 连不上: ").append(m).append('\n');
        }
        return skew;
    }
}
