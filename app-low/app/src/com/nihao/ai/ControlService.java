package com.nihao.ai;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * AI 操控手机的无障碍服务：读节点树、手势点按/滑动/长按、输入文字、全局返回/主页、截图。
 * 架构借鉴开源 mobile-agent（Apache-2.0，https://github.com/KYRIE66nb/mobile-agent）
 * 的「无障碍语义节点 + 视觉坐标双路感知」思路，代码为本项目原创实现。
 */
public class ControlService extends AccessibilityService {
    public static volatile ControlService instance;

    @Override protected void onServiceConnected() { instance = this; }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { }
    @Override public boolean onUnbind(android.content.Intent intent) {
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    public String currentPackage() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "";
        CharSequence p = root.getPackageName();
        return p == null ? "" : p.toString();
    }

    /** 节点树摘要：文本/描述/中心坐标(0-1000)/可点/可输入，封顶 120 条。 */
    public JSONArray dumpNodes(int screenW, int screenH) {
        JSONArray arr = new JSONArray();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) collect(root, arr, screenW, screenH, 0);
        return arr;
    }

    private void collect(AccessibilityNodeInfo node, JSONArray arr, int w, int h, int depth) {
        if (node == null || arr.length() >= 120 || depth > 40) return;
        try {
            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();
            String label = text != null && text.length() > 0 ? text.toString()
                    : desc != null ? desc.toString() : "";
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (!label.trim().isEmpty() && r.width() > 0 && r.height() > 0
                    && r.centerX() >= 0 && r.centerY() >= 0) {
                JSONObject o = new JSONObject();
                o.put("t", label.trim().length() > 60 ? label.trim().substring(0, 60) : label.trim());
                o.put("x", w > 0 ? r.centerX() * 1000 / w : 0);
                o.put("y", h > 0 ? r.centerY() * 1000 / h : 0);
                if (node.isClickable()) o.put("c", 1);
                if (node.isEditable()) o.put("e", 1);
                if (node.isPassword()) o.put("p", 1);
                arr.put(o);
            }
        } catch (Exception ignored) { }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) { collect(child, arr, w, h, depth + 1); child.recycle(); }
        }
    }

    /** 坐标处节点文本（敏感动作判定用）：找包含该点的最小文本节点。 */
    public String textAt(int x, int y) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "";
        String[] best = {""};
        long[] bestArea = {Long.MAX_VALUE};
        findAt(root, x, y, best, bestArea, 0);
        return best[0];
    }

    private void findAt(AccessibilityNodeInfo node, int x, int y,
                        String[] best, long[] bestArea, int depth) {
        if (node == null || depth > 40) return;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.contains(x, y)) {
            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();
            String label = text != null && text.length() > 0 ? text.toString()
                    : desc != null ? desc.toString() : "";
            long area = (long) r.width() * r.height();
            if (!label.trim().isEmpty() && area < bestArea[0]) {
                bestArea[0] = area;
                best[0] = label.trim();
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) { findAt(child, x, y, best, bestArea, depth + 1); child.recycle(); }
        }
    }

    private boolean gesture(Path path, long durationMs) {
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] ok = {false};
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        boolean sent = dispatchGesture(g, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) { ok[0] = true; latch.countDown(); }
            @Override public void onCancelled(GestureDescription d) { latch.countDown(); }
        }, null);
        if (!sent) return false;
        try { latch.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        return ok[0];
    }

    public boolean tap(int x, int y) {
        Path p = new Path(); p.moveTo(x, y);
        return gesture(p, 60);
    }

    public boolean longPress(int x, int y) {
        Path p = new Path(); p.moveTo(x, y);
        return gesture(p, 650);
    }

    public boolean swipe(int x1, int y1, int x2, int y2) {
        Path p = new Path(); p.moveTo(x1, y1); p.lineTo(x2, y2);
        return gesture(p, 320);
    }

    public boolean back() { return performGlobalAction(GLOBAL_ACTION_BACK); }
    public boolean home() { return performGlobalAction(GLOBAL_ACTION_HOME); }

    /** 输入文字：优先对焦点/第一个可编辑节点 SET_TEXT，失败走剪贴板粘贴。 */
    public boolean inputText(String text) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo target = findEditable(root, 0);
        if (target == null) return false;
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (!ok) {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("nihao", text));
                ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
            }
        }
        return ok;
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 40) return null;
        if (node.isEditable() && node.isFocused()) return node;
        AccessibilityNodeInfo fallback = node.isEditable() ? node : null;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo found = findEditable(child, depth + 1);
            if (found != null && found.isFocused()) return found;
            if (found != null && fallback == null) fallback = found;
        }
        return fallback;
    }

    /** 截图（安卓11+ 无障碍截图 API）；低版本/失败返回 null，决策降级纯节点树。 */
    public Bitmap screenshot() {
        if (Build.VERSION.SDK_INT < 30) return null;
        CountDownLatch latch = new CountDownLatch(1);
        Bitmap[] out = {null};
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, Executors.newSingleThreadExecutor(),
                    new TakeScreenshotCallback() {
                        @Override public void onSuccess(ScreenshotResult result) {
                            try {
                                Bitmap hw = Bitmap.wrapHardwareBuffer(
                                        result.getHardwareBuffer(), result.getColorSpace());
                                if (hw != null) out[0] = hw.copy(Bitmap.Config.ARGB_8888, false);
                            } catch (Exception ignored) { }
                            latch.countDown();
                        }
                        @Override public void onFailure(int errorCode) { latch.countDown(); }
                    });
        } catch (Exception e) { return null; }
        try { latch.await(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        return out[0];
    }
}
