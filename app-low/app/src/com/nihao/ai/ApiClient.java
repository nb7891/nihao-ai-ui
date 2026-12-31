package com.nihao.ai;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * API Key 管理客户端：列表/创建（过人机验证）/删除/禁用。
 * 带登录 token + 应用签名。同步方法，调用方放后台线程。
 */
public final class ApiClient {
    private ApiClient() {}

    public static final class Result {
        public boolean ok;
        public String message = "";
        public JSONObject data = new JSONObject();
    }

    public static Result listKeys(Store store) {
        return request(store, "GET", "/api/keys", null);
    }

    /** 每日签到领 API 额度（登录态即可，每账号每天一次）。 */
    public static Result checkin(Store store) {
        return request(store, "POST", "/api/keys/checkin", "{}");
    }

    public static Result createKey(Store store, String name, String turnstileToken) {
        try {
            JSONObject body = new JSONObject();
            body.put("name", name == null ? "" : name);
            body.put("turnstileToken", turnstileToken == null ? "" : turnstileToken);
            return request(store, "POST", "/api/keys/create", body.toString());
        } catch (Exception e) {
            return fail("请求失败，请重试");
        }
    }

    public static Result deleteKey(Store store, String id) {
        try {
            JSONObject body = new JSONObject();
            body.put("id", id);
            return request(store, "POST", "/api/keys/delete", body.toString());
        } catch (Exception e) {
            return fail("请求失败，请重试");
        }
    }

    public static Result toggleKey(Store store, String id, boolean disabled) {
        try {
            JSONObject body = new JSONObject();
            body.put("id", id);
            body.put("disabled", disabled);
            return request(store, "POST", "/api/keys/toggle", body.toString());
        } catch (Exception e) {
            return fail("请求失败，请重试");
        }
    }

    /** AI 播放音乐：服务器搜歌（酷我主源+网易云备源），返回可播列表。 */
    public static Result musicSearch(Store store, String query) {
        try {
            String q = java.net.URLEncoder.encode(query == null ? "" : query, "UTF-8");
            return request(store, "GET", "/api/music/search?q=" + q, null);
        } catch (Exception e) {
            return fail("搜歌失败，请重试");
        }
    }

    private static Result fail(String message) {
        Result r = new Result();
        r.ok = false;
        r.message = message;
        return r;
    }

    private static Result request(Store store, String method, String path, String payload) {
        Result r = new Result();
        HttpURLConnection conn = null;
        try {
            String body = payload == null ? "" : payload;
            conn = (HttpURLConnection) new URL(store.serverBase() + path).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (!store.authToken().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + store.authToken());
            }
            String ts = String.valueOf(System.currentTimeMillis() / 1000L);
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    store.signingKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sig = mac.doFinal((method + "\n" + path.split("\\?")[0] + "\n" + ts + "\n" + body).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : sig) hex.append(String.format("%02x", b));
            conn.setRequestProperty("X-App-Timestamp", ts);
            conn.setRequestProperty("X-App-Sign", hex.toString());
            if ("POST".equals(method)) {
                conn.setDoOutput(true);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = conn.getResponseCode();
            String text = readAll(code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream());
            JSONObject o = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            if (code >= 200 && code < 300) {
                r.ok = true;
                r.data = o;
            } else {
                JSONObject err = o.optJSONObject("error");
                r.message = err != null ? err.optString("message", "") : "";
                if (r.message.isEmpty()) r.message = "请求失败，请稍后再试";
            }
        } catch (Exception e) {
            r.ok = false;
            r.message = "网络连接失败，请检查网络后重试";
        } finally {
            if (conn != null) conn.disconnect();
        }
        return r;
    }

    private static String readAll(InputStream in) {
        if (in == null) return "";
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null && sb.length() < 200000) sb.append(line);
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
