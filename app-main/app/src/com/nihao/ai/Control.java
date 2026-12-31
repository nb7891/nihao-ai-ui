package com.nihao.ai;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * AI 操控手机控制器：截图+节点树 → 服务器决策下一步动作 JSON → 无障碍执行，循环至完成。
 * 顶部悬浮窗：进度 + 立即停止 + 敏感动作是/否询问卡（进度条下方）+ 插话输入框。
 * 架构借鉴开源 mobile-agent（Apache-2.0）的感知-决策-执行循环与安全闸思路，代码原创。
 */
public final class Control {
    private Control() {}

    public interface Listener { void onFinished(String summary); }

    private static final int MAX_STEPS = 30;
    private static final String[] SENSITIVE = {
            "支付", "付款", "转账", "删除", "发送", "下单", "购买", "确认订单", "注销", "清空"};

    private static volatile boolean running = false;
    private static volatile boolean stopFlag = false;
    private static volatile int genCounter = 0;
    private static volatile int activeGen = 0;
    private static volatile Thread worker;
    private static volatile HttpURLConnection currentConn;
    private static volatile CountDownLatch confirmLatch;
    private static volatile boolean confirmResult = false;
    /** 用户中途插话队列：下一步决策前并入任务上下文。 */
    private static final ConcurrentLinkedQueue<String> interjections = new ConcurrentLinkedQueue<>();

    private static WindowManager wm;
    private static LinearLayout overlayView;
    private static TextView overlayText;
    private static LinearLayout confirmCard;
    private static TextView confirmText;
    private static EditText inputBox;
    private static WindowManager.LayoutParams overlayLp;
    private static Activity overlayActivity;
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static volatile String overlayBase = "";
    private static volatile long phaseStartMs = 0;
    private static volatile boolean heartbeatOn = false;

    /** 心跳：长等待（决策/重试）时每秒刷新已等待秒数，不再看起来卡死。 */
    private static void startHeartbeat(String base) {
        overlayBase = base;
        phaseStartMs = System.currentTimeMillis();
        if (heartbeatOn) return;
        heartbeatOn = true;
        new Thread(() -> {
            while (heartbeatOn && running) {
                long sec = (System.currentTimeMillis() - phaseStartMs) / 1000;
                setOverlayText(overlayBase + "（已等待 " + sec + " 秒，可插话或点停止）");
                try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
            }
        }, "nh-control-heartbeat").start();
    }
    private static void stopHeartbeat() { heartbeatOn = false; }

    public static boolean isRunning() { return running; }
    public static boolean accessibilityOn() { return ControlService.instance != null; }
    public static boolean overlayOn(Activity a) { return Settings.canDrawOverlays(a); }

    public static void openAccessibilitySettings(Activity a) {
        try { a.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
        catch (Exception ignored) { }
    }

    public static void openOverlaySettings(Activity a) {
        try {
            a.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + a.getPackageName())));
        } catch (Exception ignored) { }
    }

    private static boolean stopped(int gen) {
        return gen != activeGen || stopFlag;
    }

    public static void start(Activity activity, Store store, String task, Listener listener) {
        if (running) return;
        final int gen = ++genCounter;
        activeGen = gen;
        running = true;
        stopFlag = false;
        interjections.clear();
        showOverlay(activity, "妳好AI 操控中：准备…");
        Thread t = new Thread(() -> {
            String summary;
            try {
                summary = loop(gen, activity, store, task);
            } catch (InterruptedException e) {
                summary = "已停止操控";
            } catch (Exception e) {
                summary = stopped(gen) ? "已停止操控" : "操控中断：" + e.getMessage();
            }
            if (gen != activeGen) return; // 已被新任务取代，旧线程静默退出
            final String result = summary;
            running = false;
            stopHeartbeat();
            hideOverlay();
            ui.post(() -> {
                try {
                    Intent back = new Intent(activity, A.class);
                    back.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                            | Intent.FLAG_ACTIVITY_NEW_TASK);
                    activity.startActivity(back);
                } catch (Exception ignored) { }
                if (listener != null) listener.onFinished(result);
            });
        }, "nh-control");
        worker = t;
        t.start();
    }

    /** 立即停止：断决策请求、唤醒确认等待、中断循环、关悬浮窗，不等当前步走完。 */
    public static void stop() {
        stopHeartbeat();
        stopFlag = true;
        running = false;
        HttpURLConnection c = currentConn;
        if (c != null) { try { c.disconnect(); } catch (Exception ignored) { } }
        CountDownLatch latch = confirmLatch;
        if (latch != null) { confirmResult = false; latch.countDown(); }
        Thread t = worker;
        if (t != null) t.interrupt();
        hideOverlay();
    }

    /** 用户插话：并入任务上下文，下一步决策按新指令调整；确认等待中插话则取消本次确认改走新指令。 */
    private static void submitInterjection(String text) {
        String s = text == null ? "" : text.trim();
        if (s.isEmpty() || !running) return;
        interjections.add(s);
        CountDownLatch latch = confirmLatch;
        if (latch != null) { confirmResult = false; latch.countDown(); }
        setOverlayText("已收到插话，下一步按新指令调整：" + s);
    }

    private static String loop(int gen, Activity activity, Store store, String task)
            throws Exception {
        List<String> history = new ArrayList<>();
        List<String> supplements = new ArrayList<>();
        android.util.DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int screenW = dm.widthPixels, screenH = dm.heightPixels;
        for (int step = 1; step <= MAX_STEPS; step++) {
            if (stopped(gen)) return "已停止操控";
            drainInterjections(supplements, history);
            ControlService svc = ControlService.instance;
            for (int wait = 0; svc == null && wait < 3 && !stopped(gen); wait++) {
                setOverlayText("无障碍服务断开，正在等待恢复…（" + (wait + 1) + "/3）");
                Thread.sleep(2000);
                svc = ControlService.instance;
            }
            if (svc == null) return "无障碍服务已断开，操控停止。请在系统设置里重新开启「妳好AI 操控」无障碍服务后，再发一次指令继续。";
            setOverlayText("妳好AI 操控中 · 第 " + step + "/" + MAX_STEPS + " 步：观察屏幕…");
            JSONObject screen = new JSONObject();
            screen.put("pkg", svc.currentPackage());
            screen.put("width", screenW);
            screen.put("height", screenH);
            screen.put("nodes", svc.dumpNodes(screenW, screenH));
            String image = null;
            Bitmap shot = screenshotHidingOverlay(svc);
            if (stopped(gen)) return "已停止操控";
            if (shot != null) {
                image = encodeShot(shot);
                shot.recycle();
            } else {
                history.add("第" + step + "步 截图失败，本步只靠控件列表决策");
            }
            JSONObject body = new JSONObject();
            body.put("task", effectiveTask(task, supplements));
            body.put("step", step);
            body.put("history", new JSONArray(history));
            if (!supplements.isEmpty()) body.put("interjections", new JSONArray(supplements));
            body.put("screen", screen);
            if (image != null) body.put("image", image);
            startHeartbeat("第 " + step + "/" + MAX_STEPS + " 步：AI 思考下一步…");
            JSONObject resp = decide(gen, store, body);
            if (resp == null && !stopped(gen) && interjections.isEmpty()) {
                overlayBase = "第 " + step + "/" + MAX_STEPS + " 步：决策超时，正在重试…";
                phaseStartMs = System.currentTimeMillis();
                resp = decide(gen, store, body);
            }
            stopHeartbeat();
            if (stopped(gen)) return "已停止操控";
            // 决策期间用户插话：本步动作作废，带新指令重新决策
            if (!interjections.isEmpty()) {
                drainInterjections(supplements, history);
                history.add("第" + step + "步 因用户插话重新决策");
                continue;
            }
            if (resp == null) return "服务器决策超时（已自动重试一次），操控停止。网络恢复后重新发指令即可继续。";
            if (!resp.optBoolean("ok", false)) {
                return resp.optString("message", "服务器决策失败，操控停止。");
            }
            JSONObject act = resp.optJSONObject("action");
            if (act == null) return "决策结果不合法，操控停止。";
            String type = act.optString("action", "fail");
            String reason = act.optString("reason", "");
            setOverlayText("第 " + step + " 步：" + describe(type, act)
                    + (reason.isEmpty() ? "" : "（" + reason + "）"));
            if ("done".equals(type)) {
                return "操控完成：" + (reason.isEmpty() ? task : reason);
            }
            if ("fail".equals(type)) {
                return "操控未完成：" + (reason.isEmpty() ? "无法继续" : reason);
            }
            // 敏感动作安全闸：顶部进度条下方弹是/否询问卡
            if (isSensitive(svc, act, screenW, screenH)) {
                boolean ok = confirmOverlay(gen, act, type, reason);
                if (stopped(gen)) return "已停止操控";
                if (!interjections.isEmpty()) { // 确认期间插话：不执行，按新指令重新决策
                    drainInterjections(supplements, history);
                    history.add("第" + step + "步 确认期间用户插话，跳过原动作重新决策");
                    continue;
                }
                if (!ok) return "你选择了否，已取消该操作，操控停止。";
                Thread.sleep(350); // 等询问卡收起，避免点按落到卡片上
                if (stopped(gen)) return "已停止操控";
            }
            boolean done = executeHidingOverlay(activity, svc, act, screenW, screenH);
            if (stopped(gen)) return "已停止操控";
            history.add("第" + step + "步 " + describe(type, act) + (done ? " 成功" : " 失败"));
            if (!done) {
                setOverlayText("第 " + step + " 步执行失败，AI 将换个方式继续…");
                history.add("提示：上一步执行失败，请换坐标/换方式，不要重复同一动作");
            }
            Thread.sleep("open".equals(type) ? 1800 : 1000);
        }
        return "已达步数上限（" + MAX_STEPS + " 步），操控停止。任务可能未完全完成。";
    }

    private static void drainInterjections(List<String> supplements, List<String> history) {
        String s;
        while ((s = interjections.poll()) != null) {
            supplements.add(s);
            history.add("用户插话：" + s);
        }
    }

    private static String effectiveTask(String task, List<String> supplements) {
        if (supplements.isEmpty()) return task;
        StringBuilder sb = new StringBuilder(task);
        sb.append("\n【用户中途补充/纠正，优先于原任务中与之冲突的部分】");
        for (String s : supplements) sb.append("\n- ").append(s);
        return sb.toString();
    }

    private static String describe(String type, JSONObject act) {
        return switch (type) {
            case "tap" -> "点击 (" + act.optInt("x") + "," + act.optInt("y") + ")";
            case "long" -> "长按 (" + act.optInt("x") + "," + act.optInt("y") + ")";
            case "swipe" -> "滑动";
            case "input" -> "输入「" + act.optString("text") + "」";
            case "open" -> "打开「" + act.optString("app") + "」";
            case "back" -> "返回";
            case "home" -> "回到主页";
            case "wait" -> "等待";
            case "done" -> "完成";
            default -> type;
        };
    }

    private static boolean isSensitive(ControlService svc, JSONObject act, int w, int h) {
        if (act.optBoolean("sensitive", false)) return true;
        String type = act.optString("action");
        // 输入/打开类不扫内容文本：输入「要发送的话」不该在输入前就弹确认，真正的发送点按会再确认
        if ("input".equals(type) || "open".equals(type) || "wait".equals(type)) return false;
        String hay = act.optString("reason");
        if ("tap".equals(type) || "long".equals(type)) {
            hay += svc.textAt(act.optInt("x") * w / 1000, act.optInt("y") * h / 1000);
        }
        for (String k : SENSITIVE) if (hay.contains(k)) return true;
        return false;
    }

    /** 询问文案：是否发送？/是否支付？… */
    private static String confirmQuestion(JSONObject act, String type, String reason) {
        String hay = reason + act.optString("text");
        if (hay.contains("发送")) return "是否发送？";
        if (hay.contains("支付") || hay.contains("付款")) return "是否支付？";
        if (hay.contains("转账")) return "是否转账？";
        if (hay.contains("删除")) return "是否删除？";
        if (hay.contains("下单") || hay.contains("购买") || hay.contains("确认订单")) return "是否下单？";
        if (hay.contains("注销")) return "是否注销？";
        if (hay.contains("清空")) return "是否清空？";
        return "是否执行这个操作？";
    }

    private static boolean execute(Activity activity, ControlService svc, JSONObject act,
                                   int w, int h) {
        String type = act.optString("action");
        int x = act.optInt("x") * w / 1000, y = act.optInt("y") * h / 1000;
        int x2 = act.optInt("x2", act.optInt("x")) * w / 1000;
        int y2 = act.optInt("y2", act.optInt("y")) * h / 1000;
        return switch (type) {
            case "tap" -> svc.tap(x, y);
            case "long" -> svc.longPress(x, y);
            case "swipe" -> svc.swipe(x, y, x2, y2);
            case "input" -> svc.inputText(act.optString("text"));
            case "open" -> openApp(activity, act.optString("app"));
            case "back" -> svc.back();
            case "home" -> svc.home();
            case "wait" -> true;
            default -> false;
        };
    }

    /** 执行手势前让悬浮窗不可触摸，避免点按被进度条/询问卡/输入框截走。 */
    private static boolean executeHidingOverlay(Activity activity, ControlService svc,
                                                JSONObject act, int w, int h) {
        setOverlayTouchable(false);
        try {
            Thread.sleep(60);
            return execute(activity, svc, act, w, h);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            setOverlayTouchable(true);
        }
    }

    /** 截图前短暂隐藏悬浮窗，避免进度条/输入框进画面干扰决策。 */
    private static Bitmap screenshotHidingOverlay(ControlService svc) {
        setOverlayAlpha(0f);
        try { Thread.sleep(130); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            return svc.screenshot();
        } finally {
            setOverlayAlpha(1f);
        }
    }

    /** 按包名或应用名打开应用（桌面应用列表匹配）。 */
    private static boolean openApp(Activity activity, String name) {
        if (name == null || name.trim().isEmpty()) return false;
        PackageManager pm = activity.getPackageManager();
        Intent direct = pm.getLaunchIntentForPackage(name.trim());
        if (direct != null) {
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(direct);
            return true;
        }
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(query, 0);
        ResolveInfo fuzzy = null;
        for (ResolveInfo ri : apps) {
            String label = String.valueOf(ri.loadLabel(pm));
            if (label.equals(name.trim())) { fuzzy = ri; break; }
            if (fuzzy == null && (label.contains(name.trim()) || name.trim().contains(label))) {
                fuzzy = ri;
            }
        }
        if (fuzzy == null) return false;
        Intent launch = pm.getLaunchIntentForPackage(fuzzy.activityInfo.packageName);
        if (launch == null) return false;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        activity.startActivity(launch);
        return true;
    }

    private static String encodeShot(Bitmap shot) {
        try {
            int targetW = 720;
            Bitmap scaled = shot.getWidth() > targetW
                    ? Bitmap.createScaledBitmap(shot, targetW,
                            shot.getHeight() * targetW / shot.getWidth(), true)
                    : shot;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 60, bos);
            if (scaled != shot) scaled.recycle();
            return "data:image/jpeg;base64,"
                    + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) { return null; }
    }

    /** 服务器决策接口：登录鉴权 + 应用签名，返回动作 JSON。停止时断开连接立即返回。 */
    private static JSONObject decide(int gen, Store store, JSONObject body) {
        HttpURLConnection conn = null;
        try {
            String payload = body.toString();
            conn = (HttpURLConnection) new URL(store.serverBase() + "/api/control/decide")
                    .openConnection();
            currentConn = conn;
            if (stopped(gen)) return null;
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(45000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (!store.authToken().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + store.authToken());
            }
            String ts = String.valueOf(System.currentTimeMillis() / 1000L);
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    store.signingKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sig = mac.doFinal(("POST\n/api/control/decide\n" + ts + "\n" + payload).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : sig) hex.append(String.format("%02x", b));
            conn.setRequestProperty("X-App-Timestamp", ts);
            conn.setRequestProperty("X-App-Sign", hex.toString());
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (stopped(gen)) return null;
                bos.write(buf, 0, n);
            }
            return new JSONObject(bos.toString("UTF-8"));
        } catch (Exception e) {
            return null;
        } finally {
            if (currentConn == conn) currentConn = null;
            if (conn != null) conn.disconnect();
        }
    }

    // ------------------------------------------------------------ 悬浮窗
    private static int dp(Activity a, float v) {
        return Math.round(v * a.getResources().getDisplayMetrics().density);
    }

    private static GradientDrawable rounded(int color, float radiusPx) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(radiusPx);
        bg.setColor(color);
        return bg;
    }

    private static void showOverlay(Activity activity, String text) {
        ui.post(() -> {
            try {
                hideOverlayNow();
                overlayActivity = activity;
                wm = (WindowManager) activity.getSystemService(Activity.WINDOW_SERVICE);

                overlayView = new LinearLayout(activity);
                overlayView.setOrientation(LinearLayout.VERTICAL);

                // 进度条行：状态文字 + 停止
                LinearLayout bar = new LinearLayout(activity);
                bar.setOrientation(LinearLayout.HORIZONTAL);
                bar.setGravity(Gravity.CENTER_VERTICAL);
                bar.setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 8), dp(activity, 10));
                bar.setBackground(rounded(0xE61A1D21, dp(activity, 22)));
                overlayText = new TextView(activity);
                overlayText.setText(text);
                overlayText.setTextColor(Color.WHITE);
                overlayText.setTextSize(14.5f);
                overlayText.setMaxLines(3);
                bar.addView(overlayText,
                        new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                TextView stopBtn = new TextView(activity);
                stopBtn.setText("停止");
                stopBtn.setTextColor(Color.WHITE);
                stopBtn.setTextSize(14.5f);
                stopBtn.setGravity(Gravity.CENTER);
                stopBtn.setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 10));
                stopBtn.setBackground(rounded(0xFFE5483B, dp(activity, 18)));
                stopBtn.setClickable(true);
                stopBtn.setFocusable(false);
                stopBtn.setOnClickListener(v -> stop());
                bar.addView(stopBtn);
                overlayView.addView(bar, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

                // 敏感动作询问卡（进度条下方，默认隐藏）：是否发送？ 是 / 否
                confirmCard = new LinearLayout(activity);
                confirmCard.setOrientation(LinearLayout.VERTICAL);
                confirmCard.setPadding(dp(activity, 18), dp(activity, 14), dp(activity, 18), dp(activity, 14));
                confirmCard.setBackground(rounded(0xF7FFFFFF, dp(activity, 22)));
                confirmCard.setVisibility(View.GONE);
                confirmText = new TextView(activity);
                confirmText.setTextColor(0xFF1A1D21);
                confirmText.setTextSize(16f);
                confirmText.setLineSpacing(0, 1.4f);
                confirmCard.addView(confirmText);
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(0, dp(activity, 12), 0, 0);
                TextView noBtn = new TextView(activity);
                noBtn.setText("否");
                noBtn.setGravity(Gravity.CENTER);
                noBtn.setTextSize(16f);
                noBtn.setTextColor(0xFF1A1D21);
                noBtn.setPadding(0, dp(activity, 13), 0, dp(activity, 13));
                noBtn.setBackground(rounded(0xFFE8EAED, dp(activity, 16)));
                noBtn.setClickable(true);
                noBtn.setFocusable(false);
                noBtn.setOnClickListener(v -> answerConfirm(false));
                TextView yesBtn = new TextView(activity);
                yesBtn.setText("是");
                yesBtn.setGravity(Gravity.CENTER);
                yesBtn.setTextSize(16f);
                yesBtn.setTextColor(Color.WHITE);
                yesBtn.setPadding(0, dp(activity, 13), 0, dp(activity, 13));
                yesBtn.setBackground(rounded(0xFF0A6CFF, dp(activity, 16)));
                yesBtn.setClickable(true);
                yesBtn.setFocusable(false);
                yesBtn.setOnClickListener(v -> answerConfirm(true));
                LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                half.rightMargin = dp(activity, 6);
                row.addView(noBtn, half);
                LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                half2.leftMargin = dp(activity, 6);
                row.addView(yesBtn, half2);
                confirmCard.addView(row);
                LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                cardLp.topMargin = dp(activity, 8);
                overlayView.addView(confirmCard, cardLp);

                // 插话输入行：随时补充/纠正指令
                LinearLayout inputRow = new LinearLayout(activity);
                inputRow.setOrientation(LinearLayout.HORIZONTAL);
                inputRow.setGravity(Gravity.CENTER_VERTICAL);
                inputRow.setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6));
                inputRow.setBackground(rounded(0xE61A1D21, dp(activity, 22)));
                inputBox = new EditText(activity);
                inputBox.setHint("插话：补充或纠正指令…");
                inputBox.setHintTextColor(0xFF9AA0A6);
                inputBox.setTextColor(Color.WHITE);
                inputBox.setTextSize(14.5f);
                inputBox.setSingleLine(true);
                inputBox.setInputType(InputType.TYPE_CLASS_TEXT);
                inputBox.setImeOptions(EditorInfo.IME_ACTION_SEND);
                inputBox.setBackground(rounded(0xFF2A2E33, dp(activity, 16)));
                inputBox.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));
                inputBox.setOnClickListener(v -> focusInput());
                inputBox.setOnEditorActionListener((v, actionId, event) -> {
                    if (actionId == EditorInfo.IME_ACTION_SEND
                            || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                        sendInterjectionFromBox();
                        return true;
                    }
                    return false;
                });
                inputRow.addView(inputBox, new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                TextView sendBtn = new TextView(activity);
                sendBtn.setText("发给AI");
                sendBtn.setTextColor(Color.WHITE);
                sendBtn.setTextSize(14.5f);
                sendBtn.setGravity(Gravity.CENTER);
                sendBtn.setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 16), dp(activity, 10));
                sendBtn.setBackground(rounded(0xFF0A6CFF, dp(activity, 16)));
                sendBtn.setClickable(true);
                sendBtn.setFocusable(false);
                sendBtn.setOnClickListener(v -> sendInterjectionFromBox());
                LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                sendLp.leftMargin = dp(activity, 8);
                inputRow.addView(sendBtn, sendLp);
                LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                inputLp.topMargin = dp(activity, 8);
                overlayView.addView(inputRow, inputLp);

                int screenW = activity.getResources().getDisplayMetrics().widthPixels;
                overlayLp = new WindowManager.LayoutParams(
                        screenW - dp(activity, 24),
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                overlayLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                overlayLp.y = dp(activity, 36);
                // 顶部悬浮窗 + adjustResize：键盘从底部弹出，不遮挡输入框
                overlayLp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                        | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN;
                wm.addView(overlayView, overlayLp);
            } catch (Exception ignored) { }
        });
    }

    /** 点输入框：悬浮窗切可获焦并弹键盘。 */
    private static void focusInput() {
        ui.post(() -> {
            try {
                if (wm == null || overlayView == null || overlayLp == null || inputBox == null) return;
                overlayLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
                overlayLp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                        | WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE;
                wm.updateViewLayout(overlayView, overlayLp);
                inputBox.requestFocus();
                InputMethodManager imm = (InputMethodManager)
                        overlayActivity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(inputBox, InputMethodManager.SHOW_IMPLICIT);
            } catch (Exception ignored) { }
        });
    }

    /** 发送插话后收起键盘，悬浮窗恢复不可获焦，不挡目标应用。 */
    private static void sendInterjectionFromBox() {
        String text = inputBox != null ? String.valueOf(inputBox.getText()) : "";
        if (inputBox != null) inputBox.setText("");
        submitInterjection(text);
        ui.post(() -> {
            try {
                if (inputBox != null) {
                    InputMethodManager imm = (InputMethodManager)
                            overlayActivity.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.hideSoftInputFromWindow(inputBox.getWindowToken(), 0);
                    inputBox.clearFocus();
                }
                if (wm != null && overlayView != null && overlayLp != null) {
                    overlayLp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
                    overlayLp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                            | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN;
                    wm.updateViewLayout(overlayView, overlayLp);
                }
            } catch (Exception ignored) { }
        });
    }

    private static void answerConfirm(boolean yes) {
        confirmResult = yes;
        ui.post(() -> { if (confirmCard != null) confirmCard.setVisibility(View.GONE); });
        CountDownLatch latch = confirmLatch;
        if (latch != null) latch.countDown();
    }

    private static void setOverlayText(String text) {
        ui.post(() -> { if (overlayText != null) overlayText.setText(text); });
    }

    private static void setOverlayAlpha(float alpha) {
        CountDownLatch done = new CountDownLatch(1);
        ui.post(() -> {
            try { if (overlayView != null) overlayView.setAlpha(alpha); }
            catch (Exception ignored) { }
            done.countDown();
        });
        try { done.await(500, TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void setOverlayTouchable(boolean touchable) {
        CountDownLatch done = new CountDownLatch(1);
        ui.post(() -> {
            try {
                if (wm != null && overlayView != null && overlayLp != null) {
                    if (touchable) {
                        overlayLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                    } else {
                        overlayLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                    }
                    wm.updateViewLayout(overlayView, overlayLp);
                }
            } catch (Exception ignored) { }
            done.countDown();
        });
        try { done.await(500, TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void hideOverlay() {
        ui.post(Control::hideOverlayNow);
    }

    private static void hideOverlayNow() {
        try {
            if (wm != null && overlayView != null) wm.removeView(overlayView);
        } catch (Exception ignored) { }
        overlayView = null;
        overlayText = null;
        confirmCard = null;
        confirmText = null;
        inputBox = null;
        overlayLp = null;
    }

    /** 敏感动作询问：顶部进度条下方弹卡「是否发送？」是/否，60 秒不选视为否。 */
    private static boolean confirmOverlay(int gen, JSONObject act, String type, String reason) {
        CountDownLatch latch = new CountDownLatch(1);
        confirmLatch = latch;
        confirmResult = false;
        String question = confirmQuestion(act, type, reason);
        String detail = describe(type, act) + (reason.isEmpty() ? "" : "\n" + reason);
        ui.post(() -> {
            try {
                if (confirmCard != null && confirmText != null) {
                    confirmText.setText(question + "\n" + detail);
                    confirmCard.setVisibility(View.VISIBLE);
                    confirmCard.bringToFront();
                } else {
                    latch.countDown();
                }
            } catch (Exception e) { latch.countDown(); }
        });
        long deadline = System.currentTimeMillis() + 60000;
        try {
            while (!stopped(gen) && System.currentTimeMillis() < deadline) {
                if (latch.await(200, TimeUnit.MILLISECONDS)) break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (confirmLatch == latch) confirmLatch = null;
            ui.post(() -> { if (confirmCard != null) confirmCard.setVisibility(View.GONE); });
        }
        return confirmResult && !stopped(gen);
    }
}
