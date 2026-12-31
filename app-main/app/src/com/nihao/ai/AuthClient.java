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
 * 账号接口客户端：注册/登录/退出/异常验证。
 * 请求带应用签名（HMAC）；登录和注册无需人机验证，异常验证仍带 token。
 * 同步方法，调用方放后台线程。
 */
public final class AuthClient {
    private AuthClient() {}

    public static final class Result {
        public boolean ok;
        public String message = "";
        public String username = "";
        public String token = "";
        // 备用 PoW 验证挑战字段
        public String captchaId = "";
        public String salt = "";
        public String signature = "";
        public int difficulty = 0;
        public int retryAfter = 0;
    }

    public static Result register(Store store, String username, String password, int age) {
        return authPost(store, "/api/auth/register", username, password, null, false, age);
    }

    public static Result login(Store store, String username, String password) {
        return authPost(store, "/api/auth/login", username, password, null, false);
    }

    /** 异常弹窗过人机验证后解除限制。 */
    public static Result verify(Store store, String turnstileToken) {
        return authPost(store, "/api/auth/verify", null, null, turnstileToken, true);
    }

    /** 备用验证：向服务器取 PoW 挑战（随机盐+难度+签名，5 分钟过期）。 */
    public static Result captchaChallenge(Store store, int difficulty) {
        Result r = new Result();
        try {
            JSONObject body = new JSONObject();
            if (difficulty > 0) body.put("difficulty", difficulty);
            Object[] resp = signedPost(store, "/api/captcha/challenge", body.toString(), false);
            int code = (Integer) resp[0];
            JSONObject o = new JSONObject((String) resp[1]);
            if (code >= 200 && code < 300) {
                r.ok = true;
                r.captchaId = o.optString("id", "");
                r.salt = o.optString("salt", "");
                r.signature = o.optString("signature", "");
                r.difficulty = o.optInt("difficulty", 19);
            } else {
                JSONObject err = o.optJSONObject("error");
                r.message = err != null ? err.optString("message", "") : "";
                if (r.message.isEmpty()) r.message = "验证服务暂时不可用，请重试";
            }
        } catch (Exception e) {
            Diag.record(store.appContext, "备用验证取挑战异常",
                    e.getClass().getName() + ": " + e.getMessage());
            r.message = "网络连接失败，请检查网络后重试";
        }
        return r;
    }

    /** 备用验证：提交本地算出的 nonce，服务器验签+验算后发一次性通过标记。 */
    public static Result captchaVerify(Store store, String id, long nonce, String signature) {
        Result r = new Result();
        try {
            JSONObject body = new JSONObject();
            body.put("id", id);
            body.put("nonce", nonce);
            body.put("signature", signature);
            Object[] resp = signedPost(store, "/api/captcha/verify", body.toString(), false);
            int code = (Integer) resp[0];
            JSONObject o = new JSONObject((String) resp[1]);
            if (code >= 200 && code < 300) {
                r.ok = true;
                r.token = o.optString("token", "");
            } else {
                JSONObject err = o.optJSONObject("error");
                r.message = err != null ? err.optString("message", "") : "";
                if (r.message.isEmpty()) r.message = "本地验证未通过，请重试";
            }
        } catch (Exception e) {
            Diag.record(store.appContext, "备用验证提交异常",
                    e.getClass().getName() + ": " + e.getMessage());
            r.message = "网络连接失败，请检查网络后重试";
        }
        return r;
    }

    /** 低版跳过验证：向服务器申请一次性跳过令牌（同 IP+设备 30 秒一次）。 */
    public static Result captchaSkip(Store store) {
        Result r = new Result();
        try {
            JSONObject body = new JSONObject();
            body.put("edition", store.isLowEdition() ? "low" : "main");
            body.put("deviceId", store.deviceId());
            Object[] resp = signedPost(store, "/api/captcha/skip", body.toString(), false);
            int code = (Integer) resp[0];
            JSONObject o = new JSONObject((String) resp[1]);
            if (code >= 200 && code < 300) {
                r.ok = true;
                r.token = o.optString("token", "");
            } else {
                r.retryAfter = o.optInt("retryAfter", 0);
                JSONObject err = o.optJSONObject("error");
                r.message = err != null ? err.optString("message", "") : "";
                if (r.message.isEmpty()) r.message = "跳过验证失败，请重试";
            }
        } catch (Exception e) {
            Diag.record(store.appContext, "跳过验证异常",
                    e.getClass().getName() + ": " + e.getMessage());
            r.message = "网络连接失败，请检查网络后重试";
        }
        return r;
    }

    /** 带应用签名的 POST，返回 {状态码, 响应文本}。 */
    private static Object[] signedPost(Store store, String path, String payload,
                                       boolean withAuth) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(store.serverBase() + path).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (withAuth && !store.authToken().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + store.authToken());
            }
            String ts = String.valueOf(System.currentTimeMillis() / 1000L);
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    store.signingKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sig = mac.doFinal(("POST\n" + path + "\n" + ts + "\n" + payload).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : sig) hex.append(String.format("%02x", b));
            conn.setRequestProperty("X-App-Timestamp", ts);
            conn.setRequestProperty("X-App-Sign", hex.toString());
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            String text = readAll(code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream());
            return new Object[]{code, text.isEmpty() ? "{}" : text};
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static void logout(Store store) {
        authPost(store, "/api/auth/logout", null, null, null, true);
    }

    private static Result authPost(Store store, String path, String username,
                                   String password, String turnstileToken, boolean withAuth) {
        return authPost(store, path, username, password, turnstileToken, withAuth, -1);
    }

    private static Result authPost(Store store, String path, String username,
                                   String password, String turnstileToken, boolean withAuth,
                                   int age) {
        Result r = new Result();
        HttpURLConnection conn = null;
        try {
            JSONObject body = new JSONObject();
            if (username != null) body.put("username", username);
            if (password != null) body.put("password", password);
            if (turnstileToken != null) body.put("turnstileToken", turnstileToken);
            if (age >= 0) body.put("age", age);
            String payload = body.toString();

            conn = (HttpURLConnection) new URL(store.serverBase() + path).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (withAuth && !store.authToken().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + store.authToken());
            }
            String ts = String.valueOf(System.currentTimeMillis() / 1000L);
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    store.signingKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sig = mac.doFinal(("POST\n" + path + "\n" + ts + "\n" + payload).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : sig) hex.append(String.format("%02x", b));
            conn.setRequestProperty("X-App-Timestamp", ts);
            conn.setRequestProperty("X-App-Sign", hex.toString());
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            String text = readAll(code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream());
            JSONObject o = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            if (code >= 200 && code < 300) {
                r.ok = true;
                r.username = o.optString("username", "");
                r.token = o.optString("token", "");
            } else {
                Diag.record(store.appContext, "账号接口" + path,
                        "HTTP " + code + " 响应:" + text);
                JSONObject err = o.optJSONObject("error");
                r.message = err != null ? err.optString("message", "") : "";
                if (r.message.isEmpty()) r.message = "请求失败，请稍后再试";
            }
        } catch (Exception e) {
            Diag.record(store.appContext, "账号网络异常" + path,
                    e.getClass().getName() + ": " + e.getMessage());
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
            while ((line = reader.readLine()) != null && sb.length() < 8000) sb.append(line);
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
