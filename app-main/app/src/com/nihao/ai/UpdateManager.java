package com.nihao.ai;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 云更新 + 公告客户端。
 * 更新清单：GET updateUrl
 * 公告：GET 同域名 /announcement.json
 * 判定：当前 < minSupported，或（forceUpdate 且当前 < latest）→ 强制；
 *       否则当前 < latest → 可选。强制状态持久化，断网/杀进程后仍拦截。
 */
public final class UpdateManager {

    public static final class Manifest {
        public int latestVersionCode;
        public String latestVersionName = "";
        public int minSupportedVersionCode;
        public boolean forceUpdate;
        public String title = "";
        public String changelog = "";
        public String apkUrl = "";
        public long apkSize;
        public String sha256 = "";
        public String publishedAt = "";
        public String rawJson = "";

        static Manifest parse(String json) throws Exception {
            JSONObject o = new JSONObject(json);
            Manifest m = new Manifest();
            m.latestVersionCode = o.optInt("latestVersionCode", 0);
            m.latestVersionName = o.optString("latestVersionName", "");
            m.minSupportedVersionCode = o.optInt("minSupportedVersionCode", 0);
            m.forceUpdate = o.optBoolean("forceUpdate", false);
            m.title = o.optString("title", "");
            m.changelog = o.optString("changelog", "");
            m.apkUrl = o.optString("apkUrl", "");
            m.apkSize = o.optLong("apkSize", 0);
            m.sha256 = o.optString("sha256", "");
            m.publishedAt = o.optString("publishedAt", "");
            m.rawJson = json;
            return m;
        }

        public boolean isForcedFor(int currentCode) {
            return currentCode < minSupportedVersionCode
                    || (forceUpdate && currentCode < latestVersionCode);
        }

        public boolean isOptionalFor(int currentCode) {
            return !isForcedFor(currentCode) && currentCode < latestVersionCode;
        }
    }

    public static final class Announcement {
        public String id = "";
        public String title = "";
        public String content = "";
        public String updatedAt = "";
        public boolean enabled;

        static Announcement parse(String json) throws Exception {
            JSONObject o = new JSONObject(json);
            Announcement a = new Announcement();
            a.id = o.optString("id", "");
            a.title = o.optString("title", "");
            a.content = o.optString("content", "");
            a.updatedAt = o.optString("updatedAt", "");
            a.enabled = o.optBoolean("enabled", false);
            return a;
        }

        public boolean hasContent() {
            return enabled && (!title.trim().isEmpty() || !content.trim().isEmpty());
        }
    }

    public interface ManifestCallback {
        void onResult(Manifest manifest);   // 后台线程回调
        void onError(String humanMessage);
    }

    public interface AnnouncementCallback {
        void onResult(Announcement announcement);
        void onError(String humanMessage);
    }

    public interface DownloadCallback {
        void onProgress(int percent, long done, long total); // 后台线程
        void onReady(File apk);
        void onError(String humanMessage);
    }

    private final Context ctx;
    private final Store store;

    public UpdateManager(Context ctx, Store store) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
    }

    public int currentVersionCode() {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return (int) info.getLongVersionCode();
        } catch (Exception e) {
            return 1;
        }
    }

    public String currentVersionName() {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return info.versionName != null ? info.versionName : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** 已持久化的强制清单（且当前版本仍不达标）则返回它，否则 null 并清状态。 */
    public Manifest persistedForce() {
        String json = store.forceManifestJson();
        if (json == null || json.isEmpty()) return null;
        try {
            Manifest m = Manifest.parse(json);
            if (m.isForcedFor(currentVersionCode())) return m;
            store.setForceManifestJson(""); // 已装上新版，自动解除
            return null;
        } catch (Exception e) {
            store.setForceManifestJson("");
            return null;
        }
    }

    public void checkUpdate(ManifestCallback cb) {
        new Thread(() -> {
            try {
                String json = httpGet(store.updateUrl());
                Manifest m = Manifest.parse(json);
                if (m.isForcedFor(currentVersionCode())) {
                    store.setForceManifestJson(m.rawJson);
                } else if (!store.forceManifestJson().isEmpty()) {
                    store.setForceManifestJson("");
                }
                cb.onResult(m);
            } catch (Exception e) {
                cb.onError("检查更新失败，请检查网络后重试。");
            }
        }, "update-check").start();
    }

    public void fetchAnnouncement(AnnouncementCallback cb) {
        new Thread(() -> {
            try {
                String json = httpGet(store.announcementUrl());
                Announcement a = Announcement.parse(json);
                if (a.hasContent()) store.setCachedAnnouncementJson(json);
                cb.onResult(a);
            } catch (Exception e) {
                cb.onError("公告拉取失败");
            }
        }, "announcement").start();
    }

    public Announcement cachedAnnouncement() {
        String json = store.cachedAnnouncementJson();
        if (json == null || json.isEmpty()) return null;
        try {
            Announcement a = Announcement.parse(json);
            return a.hasContent() ? a : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String httpGet(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(12000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("X-App-Version",
                currentVersionName() + " (" + currentVersionCode() + ")");
        conn.setRequestProperty("Accept", "application/json");
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        } finally {
            conn.disconnect();
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 下载与安装
    public File updateDir() {
        File dir = new File(ctx.getCacheDir(), "updates");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public void downloadApk(Manifest m, DownloadCallback cb) {
        new Thread(() -> {
            File out = new File(updateDir(), "nihao-ai-update.apk");
            HttpURLConnection conn = null;
            try {
                if (m.apkUrl == null || m.apkUrl.isEmpty()) {
                    cb.onError("更新清单里没有下载地址，请稍后再试。");
                    return;
                }
                conn = (HttpURLConnection) new URL(m.apkUrl).openConnection();
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(60000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("X-App-Version",
                        currentVersionName() + " (" + currentVersionCode() + ")");
                int code = conn.getResponseCode();
                if (code != 200) {
                    cb.onError("下载失败（HTTP " + code + "），请稍后重试。");
                    return;
                }
                long total = conn.getContentLengthLong();
                if (total <= 0) total = m.apkSize;
                long done = 0;
                int lastPercent = -1;
                try (InputStream in = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        fos.write(buf, 0, n);
                        done += n;
                        int percent = total > 0 ? (int) (done * 100 / total) : 0;
                        if (percent != lastPercent) {
                            lastPercent = percent;
                            cb.onProgress(percent, done, total);
                        }
                    }
                }
                if (m.sha256 != null && !m.sha256.trim().isEmpty()) {
                    String actual = sha256Of(out);
                    if (!actual.equalsIgnoreCase(m.sha256.trim())) {
                        out.delete();
                        cb.onError("安装包校验不通过（sha256 不一致），已拒绝安装，请重新下载。");
                        return;
                    }
                }
                cb.onReady(out);
            } catch (Exception e) {
                cb.onError("下载失败，检查网络后点「重试」。");
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "update-download").start();
    }

    private String sha256Of(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public boolean canInstall() {
        return Build.VERSION.SDK_INT < 26
                || ctx.getPackageManager().canRequestPackageInstalls();
    }

    /** 未授权时跳系统设置引导用户允许「安装未知应用」。 */
    public void requestInstallPermission(Activity activity) {
        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + ctx.getPackageName()));
        activity.startActivity(intent);
    }

    /** 通过自写 ContentProvider 提供 content:// URI 拉起系统安装器。 */
    public void installApk(Activity activity, File apk) {
        Uri uri = Uri.parse("content://com.nihao.ai.updateprovider/updates/" + apk.getName());
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_ACTIVITY_NEW_TASK);
        activity.startActivity(intent);
    }
}
