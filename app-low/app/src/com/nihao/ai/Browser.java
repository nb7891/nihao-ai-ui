package com.nihao.ai;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * AI 本地浏览器：应用内真实 WebView（Cookie 保留登录态），用户可手动浏览；
 * AI 操控循环：页面快照（URL/标题/可见文本/可点元素+截图）→ 服务器决策 JSON 动作
 * → JS 注入执行（打开/点击/输入/滚动/返回），25 步上限，敏感动作弹确认，停止立即中断。
 * 安全：只放行 http/https，禁 file/content，下载拦截，密码框拒绝自动填（暂停请用户手动输入）。
 */
public final class Browser {
    private Browser() {}

    public interface Listener { void onFinished(String summary); }

    private static final int MAX_STEPS = 25;
    private static final String[] SENSITIVE = {
            "支付", "付款", "转账", "删除", "发送", "下单", "购买", "确认订单",
            "注销", "清空", "登录", "注册", "提交"};
    private static final String HOME = "https://cn.bing.com/";

    private static Activity activity;
    private static Store store;
    private static FrameLayout layer;
    private static FrameLayout rootView;
    private static WebView web;
    private static EditText addrBox;
    private static EditText taskBox;
    private static TextView titleText;
    private static TextView statusText;
    private static TextView stopBtn;
    private static TextView startBtn;
    private static ProgressBar progress;
    private static LinearLayout confirmCard;
    private static TextView confirmText;
    private static TextView confirmYes;
    private static TextView confirmNo;

    private static volatile boolean running = false;
    private static volatile boolean stopFlag = false;
    private static volatile int genCounter = 0;
    private static volatile int activeGen = 0;
    private static volatile Thread worker;
    private static volatile HttpURLConnection currentConn;
    private static volatile CountDownLatch confirmLatch;
    private static volatile boolean confirmResult = false;
    private static volatile boolean pageLoading = false;
    private static volatile boolean interjectPending = false;
    private static final List<String> interjections =
            java.util.Collections.synchronizedList(new ArrayList<>());
    private static Listener pendingListener;
    private static final Handler ui = new Handler(Looper.getMainLooper());

    public static boolean isOpen() { return rootView != null; }
    public static boolean isRunning() { return running; }

    private static int dp(float v) { return Ui.dp(activity, v); }

    private static GradientDrawable rounded(int color, float radiusPx) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(radiusPx);
        bg.setColor(color);
        return bg;
    }

    private static TextView btn(String label, int bg, int color, float sp,
                                View.OnClickListener click) {
        TextView b = new TextView(activity);
        b.setText(label);
        b.setTextColor(color);
        b.setTextSize(sp);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), dp(9), dp(12), dp(9));
        b.setBackground(rounded(bg, dp(16)));
        b.setClickable(true);
        b.setFocusable(false);
        if (click != null) b.setOnClickListener(click);
        return b;
    }

    /** 打开浏览器（已开则提到最前）；task 非空则立即开始 AI 操控。 */
    public static void open(Activity a, Store s, FrameLayout overlayLayer,
                            int topInset, int bottomInset, String task, Listener listener) {
        activity = a;
        store = s;
        layer = overlayLayer;
        if (rootView != null) {
            rootView.bringToFront();
            if (task != null && !task.trim().isEmpty()) startTask(task.trim(), listener);
            return;
        }
        buildUi(topInset, bottomInset);
        layer.addView(rootView, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        rootView.setAlpha(0f);
        rootView.setTranslationY(dp(24));
        rootView.animate().alpha(1f).translationY(0f).setDuration(240).start();
        web.loadUrl(HOME);
        if (task != null && !task.trim().isEmpty()) startTask(task.trim(), listener);
    }

    /** 返回键：网页能退先退网页，否则关浏览器。未打开返回 false。 */
    public static boolean handleBack() {
        if (rootView == null) return false;
        if (web != null && web.canGoBack()) { web.goBack(); return true; }
        close();
        return true;
    }

    /** 关闭浏览器；任务在跑则先停止并回报。Cookie 保留，下次打开登录态还在。 */
    public static void close() {
        if (rootView == null) return;
        if (running) stopTask();
        final FrameLayout root = rootView;
        final WebView w = web;
        rootView = null;
        web = null;
        addrBox = null;
        taskBox = null;
        titleText = null;
        statusText = null;
        stopBtn = null;
        startBtn = null;
        progress = null;
        confirmCard = null;
        confirmText = null;
        try { CookieManager.getInstance().flush(); } catch (Exception ignored) { }
        if (w != null) {
            try { w.stopLoading(); w.loadUrl("about:blank"); w.destroy(); }
            catch (Throwable ignored) { }
        }
        if (layer != null) layer.removeView(root);
    }

    /** 主界面重建（登录/退出）时静默清理，避免旧浏览器视图残留。 */
    public static void reset() {
        if (running) stopTask();
        pendingListener = null;
        if (rootView != null) close();
    }

    private static void buildUi(int topInset, int bottomInset) {
        rootView = new FrameLayout(activity);
        rootView.setBackgroundColor(Ui.BG);
        LinearLayout col = Ui.column(activity);

        // ---- 玻璃顶栏：后退/前进/地址/刷新/关闭 + 标题
        Glass.GlassPanel topBar = new Glass.GlassPanel(activity);
        topBar.style(22, 0x8CFFFFFF, 44, 2.4f, 0.45f);
        topBar.shadowDp = 6;
        topBar.rim = 0.5f;
        LinearLayout topCol = Ui.column(activity);
        topCol.setPadding(dp(10), topInset + dp(8), dp(10), dp(8));
        LinearLayout row = Ui.row(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(btn("‹", 0x1A1A1D21, Ui.INK, 20, v -> { if (web.canGoBack()) web.goBack(); }));
        row.addView(Ui.spacer(activity, 6, 1));
        row.addView(btn("›", 0x1A1A1D21, Ui.INK, 20,
                v -> { if (web.canGoForward()) web.goForward(); }));
        row.addView(Ui.spacer(activity, 6, 1));
        addrBox = new EditText(activity);
        addrBox.setHint("输入网址或搜索内容");
        addrBox.setSingleLine(true);
        addrBox.setTextSize(14.5f);
        addrBox.setTextColor(Ui.INK);
        addrBox.setHintTextColor(Ui.INK3);
        addrBox.setImeOptions(EditorInfo.IME_ACTION_GO);
        addrBox.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        addrBox.setBackground(rounded(0x14000000, dp(16)));
        addrBox.setPadding(dp(14), dp(10), dp(14), dp(10));
        addrBox.setOnEditorActionListener((v, actionId, event) -> {
            String text = addrBox.getText().toString().trim();
            if (!text.isEmpty()) {
                web.loadUrl(normalizeUrl(text));
                hideKeyboard(addrBox);
                addrBox.clearFocus();
            }
            return true;
        });
        row.addView(addrBox, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        row.addView(Ui.spacer(activity, 6, 1));
        row.addView(btn("⟳", 0x1A1A1D21, Ui.INK, 17, v -> web.reload()));
        row.addView(Ui.spacer(activity, 6, 1));
        row.addView(btn("✕", 0x1A1A1D21, Ui.INK, 16, v -> close()));
        topCol.addView(row, Ui.lin(Ui.MATCH, Ui.WRAP));
        titleText = Ui.text(activity, "AI 浏览器", 12, Ui.INK2, false);
        titleText.setSingleLine(true);
        titleText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleText.setPadding(dp(4), dp(5), dp(4), 0);
        topCol.addView(titleText, Ui.lin(Ui.MATCH, Ui.WRAP));
        topBar.addView(topCol, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        LinearLayout.LayoutParams topLp = Ui.lin(Ui.MATCH, Ui.WRAP);
        topLp.leftMargin = dp(10); topLp.rightMargin = dp(10);
        col.addView(topBar, topLp);

        progress = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        col.addView(progress, Ui.lin(Ui.MATCH, dp(3)));

        // ---- AI 操控状态条：状态 + 停止
        LinearLayout statusBar = Ui.row(activity);
        statusBar.setGravity(Gravity.CENTER_VERTICAL);
        statusBar.setPadding(dp(14), dp(8), dp(8), dp(8));
        statusBar.setBackground(rounded(0xE61A1D21, dp(18)));
        statusText = new TextView(activity);
        statusText.setText("手动浏览，或在下方输入任务让 AI 操控");
        statusText.setTextColor(Color.WHITE);
        statusText.setTextSize(13.5f);
        statusText.setMaxLines(2);
        statusBar.addView(statusText,
                new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        stopBtn = btn("停止", 0xFFE5483B, Color.WHITE, 14.5f, v -> stopTask());
        stopBtn.setVisibility(View.GONE);
        statusBar.addView(stopBtn);
        LinearLayout.LayoutParams statusLp = Ui.lin(Ui.MATCH, Ui.WRAP);
        statusLp.leftMargin = dp(10);
        statusLp.rightMargin = dp(10);
        statusLp.topMargin = dp(8);
        col.addView(statusBar, statusLp);

        // ---- 敏感确认 / 手动暂停卡（状态条下方，默认隐藏）
        confirmCard = Ui.column(activity);
        confirmCard.setPadding(dp(18), dp(14), dp(18), dp(14));
        confirmCard.setBackground(rounded(0xF7FFFFFF, dp(22)));
        confirmCard.setVisibility(View.GONE);
        confirmText = Ui.text(activity, "", 15.5f, Ui.INK, false);
        confirmText.setLineSpacing(0, 1.4f);
        confirmCard.addView(confirmText, Ui.lin(Ui.MATCH, Ui.WRAP));
        LinearLayout confirmRow = Ui.row(activity);
        confirmRow.setPadding(0, dp(12), 0, 0);
        confirmNo = btn("否", 0xFFE8EAED, Ui.INK, 16, v -> answerConfirm(false));
        confirmYes = btn("是", 0xFF0A6CFF, Color.WHITE, 16, v -> answerConfirm(true));
        confirmNo.setPadding(0, dp(13), 0, dp(13));
        confirmYes.setPadding(0, dp(13), 0, dp(13));
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, Ui.WRAP, 1f);
        half.rightMargin = dp(6);
        confirmRow.addView(confirmNo, half);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, Ui.WRAP, 1f);
        half2.leftMargin = dp(6);
        confirmRow.addView(confirmYes, half2);
        confirmCard.addView(confirmRow, Ui.lin(Ui.MATCH, Ui.WRAP));
        LinearLayout.LayoutParams confirmLp = Ui.lin(Ui.MATCH, Ui.WRAP);
        confirmLp.leftMargin = dp(10);
        confirmLp.rightMargin = dp(10);
        confirmLp.topMargin = dp(8);
        col.addView(confirmCard, confirmLp);

        // ---- 网页
        web = buildWebView();
        LinearLayout.LayoutParams webLp = new LinearLayout.LayoutParams(Ui.MATCH, 0, 1f);
        webLp.topMargin = dp(8);
        col.addView(web, webLp);

        // ---- 底部任务栏：输入任务让 AI 操控
        Glass.GlassPanel bottomBar = new Glass.GlassPanel(activity);
        bottomBar.style(22, 0x8CFFFFFF, 44, 2.4f, 0.45f);
        bottomBar.shadowDp = 6;
        bottomBar.rim = 0.5f;
        LinearLayout bottomRow = Ui.row(activity);
        bottomRow.setGravity(Gravity.CENTER_VERTICAL);
        bottomRow.setPadding(dp(10), dp(8), dp(10), bottomInset + dp(8));
        taskBox = new EditText(activity);
        taskBox.setHint("让 AI 做什么？操控中也可插话补充");
        taskBox.setSingleLine(true);
        taskBox.setTextSize(14.5f);
        taskBox.setTextColor(Ui.INK);
        taskBox.setHintTextColor(Ui.INK3);
        taskBox.setImeOptions(EditorInfo.IME_ACTION_SEND);
        taskBox.setBackground(rounded(0x14000000, dp(16)));
        taskBox.setPadding(dp(14), dp(11), dp(14), dp(11));
        taskBox.setOnEditorActionListener((v, actionId, event) -> {
            submitTaskFromBox();
            return true;
        });
        bottomRow.addView(taskBox, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        bottomRow.addView(Ui.spacer(activity, 8, 1));
        startBtn = btn("让AI做", Ui.GLASS_TINT_BLUE, Color.WHITE, 14.5f,
                v -> submitTaskFromBox());
        startBtn.setPadding(dp(18), dp(11), dp(18), dp(11));
        bottomRow.addView(startBtn);
        bottomBar.addView(bottomRow, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        LinearLayout.LayoutParams bottomLp = Ui.lin(Ui.MATCH, Ui.WRAP);
        bottomLp.leftMargin = dp(10); bottomLp.rightMargin = dp(10); bottomLp.bottomMargin = dp(6);
        col.addView(bottomBar, bottomLp);

        rootView.addView(col, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
    }

    private static WebView buildWebView() {
        WebView w = new WebView(activity);
        WebSettings ws = w.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setAllowFileAccessFromFileURLs(false);
        ws.setAllowUniversalAccessFromFileURLs(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        ws.setSupportZoom(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setSupportMultipleWindows(true);
        ws.setJavaScriptCanOpenWindowsAutomatically(true);
        String ua = ws.getUserAgentString();
        if (ua != null) ws.setUserAgentString(ua.replace("; wv", ""));
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(w, true);
        w.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) ->
                toast("已拦截下载，浏览器里不下载文件"));
        w.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(
                    WebView view, WebResourceRequest request) {
                String url = request.getUrl() == null ? "" : request.getUrl().toString();
                if (isHttp(url)) return false;
                if (url.startsWith("about:") || url.startsWith("data:")) return false;
                toast("已拦截跳转到其他应用");
                return true;
            }

            @Override public void onPageStarted(WebView view, String url, Bitmap favicon) {
                pageLoading = true;
                syncAddr(url);
            }

            @Override public void onPageFinished(WebView view, String url) {
                pageLoading = false;
                syncAddr(url);
                if (view.getTitle() != null && titleText != null) {
                    titleText.setText(view.getTitle());
                }
                try { CookieManager.getInstance().flush(); } catch (Exception ignored) { }
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request,
                                                  WebResourceError error) {
                if (request.isForMainFrame()) {
                    pageLoading = false;
                    toast("页面加载失败，检查网络后刷新");
                }
            }

            @Override public void onReceivedSslError(WebView view,
                    android.webkit.SslErrorHandler handler, android.net.http.SslError error) {
                handler.cancel();
                pageLoading = false;
                toast("这个网站证书有问题，已停止打开");
            }
        });
        w.setWebChromeClient(new WebChromeClient() {
            @Override public void onReceivedTitle(WebView view, String title) {
                if (titleText != null && title != null) titleText.setText(title);
            }

            @Override public void onProgressChanged(WebView view, int newProgress) {
                if (progress == null) return;
                if (newProgress >= 100) {
                    progress.setVisibility(View.GONE);
                } else {
                    progress.setVisibility(View.VISIBLE);
                    progress.setProgress(newProgress);
                }
            }

            @Override public boolean onCreateWindow(WebView view, boolean isDialog,
                    boolean isUserGesture, android.os.Message resultMsg) {
                // 新窗口链接在当前页打开，不弹窗
                WebView.WebViewTransport transport =
                        (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(view);
                resultMsg.sendToTarget();
                return true;
            }
        });
        return w;
    }

    private static void syncAddr(String url) {
        if (addrBox != null && url != null && !addrBox.hasFocus()) {
            addrBox.setText(url);
            addrBox.setSelection(0);
        }
    }

    private static boolean isHttp(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }

    /** 地址栏输入归一：完整网址直接开，像域名补 https，其余当搜索词走必应。 */
    private static String normalizeUrl(String input) {
        String t = input.trim();
        if (isHttp(t)) return t;
        if (!t.contains(" ") && t.contains(".")
                && t.matches("^[A-Za-z0-9.-]+\\.[A-Za-z]{2,}([/?#].*)?$")) {
            return "https://" + t;
        }
        try {
            return "https://cn.bing.com/search?q=" + URLEncoder.encode(t, "UTF-8");
        } catch (Exception e) {
            return HOME;
        }
    }

    private static void hideKeyboard(View v) {
        try {
            InputMethodManager imm = (InputMethodManager)
                    activity.getSystemService(Activity.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        } catch (Exception ignored) { }
    }

    private static void toast(String msg) {
        ui.post(() -> {
            try { Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show(); }
            catch (Exception ignored) { }
        });
    }

    private static void setStatus(String text) {
        ui.post(() -> { if (statusText != null) statusText.setText(text); });
    }

    private static void submitTaskFromBox() {
        String task = taskBox == null ? "" : taskBox.getText().toString().trim();
        if (task.isEmpty()) { toast("先写让 AI 做什么"); return; }
        if (taskBox != null) { taskBox.setText(""); hideKeyboard(taskBox); taskBox.clearFocus(); }
        if (running) {
            // 插话：并入任务上下文，下一步生效；决策/确认期间插话作废本步重新决策
            interjections.add(task);
            interjectPending = true;
            HttpURLConnection c = currentConn;
            if (c != null) { try { c.disconnect(); } catch (Exception ignored) { } }
            CountDownLatch latch = confirmLatch;
            if (latch != null) latch.countDown();
            setStatus("已收到补充指令，下一步按新要求来");
            toast("已插话，AI 下一步调整");
            return;
        }
        startTask(task, null);
    }

    // ================================================================ AI 操控循环
    public static void startTask(String task, Listener listener) {
        if (rootView == null || web == null) return;
        if (running) { toast("AI 正在操控，在下方输入可插话补充"); return; }
        final int gen = ++genCounter;
        activeGen = gen;
        running = true;
        stopFlag = false;
        interjectPending = false;
        interjections.clear();
        pendingListener = listener;
        ui.post(() -> {
            if (stopBtn != null) stopBtn.setVisibility(View.VISIBLE);
            if (statusText != null) statusText.setText("AI 操控中：准备…");
        });
        Thread t = new Thread(() -> {
            String summary;
            try {
                summary = loop(gen, task);
            } catch (InterruptedException e) {
                summary = "已停止浏览器操控";
            } catch (Exception e) {
                summary = stopped(gen) ? "已停止浏览器操控"
                        : "浏览器操控中断：" + e.getMessage();
            }
            if (gen != activeGen) return;
            running = false;
            final String result = summary;
            final Listener cb = pendingListener;
            pendingListener = null;
            ui.post(() -> {
                if (stopBtn != null) stopBtn.setVisibility(View.GONE);
                if (confirmCard != null) confirmCard.setVisibility(View.GONE);
                if (statusText != null) statusText.setText(result);
                if (cb != null) cb.onFinished(result);
            });
        }, "nh-browser");
        worker = t;
        t.start();
    }

    /** 立即停止：断决策请求、唤醒确认等待、中断循环，不等当前步走完。 */
    public static void stopTask() {
        stopFlag = true;
        HttpURLConnection c = currentConn;
        if (c != null) { try { c.disconnect(); } catch (Exception ignored) { } }
        CountDownLatch latch = confirmLatch;
        if (latch != null) { confirmResult = false; latch.countDown(); }
        Thread t = worker;
        if (t != null) t.interrupt();
        ui.post(() -> {
            if (confirmCard != null) confirmCard.setVisibility(View.GONE);
            if (stopBtn != null) stopBtn.setVisibility(View.GONE);
            if (statusText != null && running) statusText.setText("正在停止…");
        });
    }

    private static boolean stopped(int gen) {
        return gen != activeGen || stopFlag;
    }

    private static String fingerprint(JSONObject page) {
        String raw = page.optString("url") + "|" + page.optString("title") + "|"
                + page.optString("text").hashCode() + "|"
                + (page.optJSONArray("els") == null ? 0 : page.optJSONArray("els").length())
                + "|" + page.optInt("sy");
        return String.valueOf(raw.hashCode());
    }

    /** 等页面稳定：readyState 完成且正文长度/高度连续两次不变，最多等 4 秒。 */
    private static void waitPageStable(int gen) throws InterruptedException {
        String last = "";
        int same = 0;
        long deadline = System.currentTimeMillis() + 4000;
        while (!stopped(gen) && System.currentTimeMillis() < deadline) {
            if (pageLoading) { same = 0; Thread.sleep(250); continue; }
            String sig = evalJs("(function(){return document.readyState+'|'"
                    + "+(document.body?document.body.innerText.length:0)+'|'"
                    + "+document.documentElement.scrollHeight;})()", 2000);
            if (sig != null && sig.startsWith("complete") && sig.equals(last)) {
                if (++same >= 2) return;
            } else { same = 0; last = sig == null ? "" : sig; }
            Thread.sleep(300);
        }
    }

    private static String loop(int gen, String task) throws Exception {
        List<String> history = new ArrayList<>();
        int snapshotFails = 0;
        String lastSig = "", lastPrint = "";
        int noChange = 0;
        boolean stuckWarned = false;
        for (int step = 1; step <= MAX_STEPS; step++) {
            if (stopped(gen)) return "已停止浏览器操控";
            setStatus("AI 操控中 · 第 " + step + "/" + MAX_STEPS + " 步：观察页面…");
            waitPageLoad(gen, 9000);
            if (stopped(gen)) return "已停止浏览器操控";
            waitPageStable(gen);
            JSONObject page = snapshot();
            if (page == null) {
                snapshotFails++;
                history.add("第" + step + "步 页面快照失败");
                if (snapshotFails >= 3) return "浏览器操控未完成：页面一直读不到内容";
                Thread.sleep(1200);
                continue;
            }
            snapshotFails = 0;
            String print = fingerprint(page);
            boolean stuck = noChange >= 2;
            if (stuck && !stuckWarned) {
                stuckWarned = true;
                history.add("注意：连续" + noChange + "步页面无变化，必须换策略（换元素/滚动/直接打开网址/关弹窗），不要重复同一动作");
            }
            if (noChange >= 3) {
                boolean cont = pauseForManual(gen,
                        "AI 连续几步没进展，页面没变化。\n你可以点「继续」让它换个方法再试，或在下方插话补充指令；点停止则结束。");
                if (stopped(gen)) return "已停止浏览器操控";
                if (!cont && !interjectPending) return "已取消，浏览器操控停止（连续无进展）。";
                noChange = 0; stuckWarned = false;
                history.add("用户已知晓无进展，要求换方法继续");
            }
            String image = screenshot();
            if (stopped(gen)) return "已停止浏览器操控";
            List<String> notes;
            synchronized (interjections) { notes = new ArrayList<>(interjections); }
            JSONObject body = new JSONObject();
            body.put("task", task);
            body.put("step", step);
            body.put("history", new JSONArray(history));
            body.put("page", page);
            body.put("stuck", stuck);
            if (!notes.isEmpty()) body.put("interjections", new JSONArray(notes));
            if (image != null) body.put("image", image);
            interjectPending = false;
            JSONObject resp = decide(gen, body);
            if (interjectPending && !stopped(gen)) {
                history.add("第" + step + "步 用户插话补充，本步作废按新指令重新决策");
                setStatus("收到补充指令，重新决策…");
                continue;
            }
            if (stopped(gen)) return "已停止浏览器操控";
            if (resp == null) return "服务器决策失败，浏览器操控停止。";
            if (!resp.optBoolean("ok", false)) {
                return resp.optString("message", "服务器决策失败，浏览器操控停止。");
            }
            JSONObject act = resp.optJSONObject("action");
            if (act == null) return "决策结果不合法，浏览器操控停止。";
            String type = act.optString("action", "fail");
            String reason = act.optString("reason", "");
            setStatus("第 " + step + "/" + MAX_STEPS + " 步：" + describe(type, act, page)
                    + (reason.isEmpty() ? "" : "（" + reason + "）"));
            if ("done".equals(type)) {
                String where = page.optString("title");
                return "浏览器任务完成：" + (reason.isEmpty() ? task : reason)
                        + (where.isEmpty() ? "" : "\n当前页：" + where + " " + page.optString("url"));
            }
            if ("fail".equals(type)) {
                return "浏览器任务未完成：" + (reason.isEmpty() ? "无法继续" : reason);
            }
            if (isSensitive(act, type, page)) {
                boolean ok = confirm(gen, act, type, reason, page);
                if (interjectPending && !stopped(gen)) {
                    history.add("第" + step + "步 确认期间用户插话，本步作废重新决策");
                    continue;
                }
                if (stopped(gen)) return "已停止浏览器操控";
                if (!ok) return "你选择了否，已取消该操作，浏览器操控停止。";
                Thread.sleep(250);
                if (stopped(gen)) return "已停止浏览器操控";
            }
            String sig = type + "|" + act.optInt("index", -1) + "|"
                    + act.optString("url") + "|" + act.optString("text") + "|"
                    + act.optString("dir");
            String result = execute(act, type);
            if (stopped(gen)) return "已停止浏览器操控";
            if ("password".equals(result)) {
                boolean cont = pauseForManual(gen,
                        "需要输入密码，AI 不会代填。\n请你在页面里手动输入密码（需要的话自己点登录），完成后点「继续」。");
                if (stopped(gen)) return "已停止浏览器操控";
                if (!cont && !interjectPending) return "已取消，浏览器操控停止。密码请手动输入。";
                history.add("第" + step + "步 遇到密码框，已请用户手动输入后继续");
                noChange = 0;
                continue;
            }
            history.add("第" + step + "步 " + describe(type, act, page)
                    + ("ok".equals(result) ? " 成功" : " 失败(" + result + ")"));
            // 等页面稳定后比对指纹，检测无效/重复动作防绕圈
            Thread.sleep("wait".equals(type) ? 1800 : 350);
            waitPageLoad(gen, 6000);
            waitPageStable(gen);
            JSONObject after = snapshot();
            String afterPrint = after == null ? print : fingerprint(after);
            if (afterPrint.equals(print) && !"wait".equals(type)) {
                noChange++;
                history.add("第" + step + "步后页面无变化（连续" + noChange + "次）");
            } else {
                noChange = 0; stuckWarned = false;
            }
            if (sig.equals(lastSig) && afterPrint.equals(lastPrint)) {
                noChange = Math.max(noChange, 2);
            }
            lastSig = sig; lastPrint = afterPrint;
        }
        return "已达步数上限（" + MAX_STEPS + " 步），浏览器操控停止。任务可能未完全完成。";
    }

    private static void waitPageLoad(int gen, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (pageLoading && !stopped(gen) && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
        }
    }

    private static String describe(String type, JSONObject act, JSONObject page) {
        return switch (type) {
            case "open" -> "打开 " + act.optString("url");
            case "click" -> "点击「" + elementText(act, page) + "」";
            case "input" -> "输入「" + act.optString("text") + "」"
                    + (act.optBoolean("submit") ? "并提交" : "");
            case "select" -> "选择「" + act.optString("text") + "」";
            case "close_popup" -> "关闭弹窗";
            case "scroll" -> "up".equals(act.optString("dir")) ? "向上滚动" : "向下滚动";
            case "back" -> "返回上一页";
            case "wait" -> "等待页面";
            case "done" -> "完成";
            default -> type;
        };
    }

    private static String elementText(JSONObject act, JSONObject page) {
        int idx = act.optInt("index", -1);
        JSONArray els = page.optJSONArray("els");
        if (els != null && idx >= 0 && idx < els.length()) {
            String t = els.optJSONObject(idx) == null ? ""
                    : els.optJSONObject(idx).optString("t");
            if (!t.isEmpty()) return t;
        }
        return "(" + act.optInt("x") + "," + act.optInt("y") + ")";
    }

    private static boolean isSensitive(JSONObject act, String type, JSONObject page) {
        if (act.optBoolean("sensitive", false)) return true;
        if (!"click".equals(type)) return false;
        String hay = act.optString("reason") + elementText(act, page);
        for (String k : SENSITIVE) if (hay.contains(k)) return true;
        return false;
    }

    private static String confirmQuestion(JSONObject act, String type, JSONObject page) {
        String hay = act.optString("reason") + elementText(act, page);
        if (hay.contains("支付") || hay.contains("付款")) return "是否支付？";
        if (hay.contains("转账")) return "是否转账？";
        if (hay.contains("删除")) return "是否删除？";
        if (hay.contains("发送")) return "是否发送？";
        if (hay.contains("下单") || hay.contains("购买") || hay.contains("确认订单")) return "是否下单？";
        if (hay.contains("登录")) return "是否登录？";
        if (hay.contains("注册")) return "是否提交注册？";
        if (hay.contains("提交")) return "是否提交？";
        return "是否执行这个操作？";
    }

    /** 敏感确认卡：是/否，60 秒不选视为否。 */
    private static boolean confirm(int gen, JSONObject act, String type,
                                   String reason, JSONObject page) {
        return askCard(gen, confirmQuestion(act, type, page) + "\n"
                + describe(type, act, page)
                + (reason.isEmpty() ? "" : "\n" + reason), "是", true, 60000);
    }

    /** 手动暂停卡：只有一个「继续」，等用户手动完成（密码/验证码），180 秒超时取消。 */
    private static boolean pauseForManual(int gen, String text) {
        setStatus("已暂停：等你手动操作");
        return askCard(gen, text, "继续", false, 180000);
    }

    private static boolean askCard(int gen, String text, String yesLabel,
                                   boolean showNo, long timeoutMs) {
        CountDownLatch latch = new CountDownLatch(1);
        confirmLatch = latch;
        confirmResult = false;
        ui.post(() -> {
            try {
                if (confirmCard != null && confirmText != null) {
                    confirmText.setText(text);
                    if (confirmYes != null) confirmYes.setText(yesLabel);
                    if (confirmNo != null) {
                        confirmNo.setVisibility(showNo ? View.VISIBLE : View.GONE);
                    }
                    confirmCard.setVisibility(View.VISIBLE);
                    confirmCard.bringToFront();
                } else {
                    latch.countDown();
                }
            } catch (Exception e) { latch.countDown(); }
        });
        long deadline = System.currentTimeMillis() + timeoutMs;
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

    private static void answerConfirm(boolean yes) {
        confirmResult = yes;
        ui.post(() -> { if (confirmCard != null) confirmCard.setVisibility(View.GONE); });
        CountDownLatch latch = confirmLatch;
        if (latch != null) latch.countDown();
    }

    // ------------------------------------------------------------ 页面快照与执行
    // 快照：元素去重/过滤不可见、按位置稳定编号、表单字段带标签/值/选项，
    // 页面结构化（标题层级/正文/弹窗/iframe数/滚动位置），体积瘦身。
    private static final String SNAPSHOT_JS =
            "(function(){try{var vw=innerWidth,vh=innerHeight;"
            + "function vis(e){var r=e.getBoundingClientRect();"
            + "if(r.width<4||r.height<4)return null;"
            + "if(r.bottom<-vh||r.top>vh*2.5||r.right<0||r.left>vw)return null;"
            + "var st=getComputedStyle(e);"
            + "if(st.display=='none'||st.visibility=='hidden'||st.opacity=='0'"
            + "||st.pointerEvents=='none')return null;"
            + "if(e.getAttribute('aria-hidden')=='true')return null;return r;}"
            + "function label(e){var t='';"
            + "if(e.id){var l=document.querySelector('label[for=\"'+e.id+'\"]');"
            + "if(l)t=l.innerText;}"
            + "if(!t&&e.closest){var p=e.closest('label');if(p)t=p.innerText;}"
            + "if(!t)t=e.getAttribute('aria-label')||e.placeholder||e.name||e.title||'';"
            + "return (t||'').trim().replace(/\s+/g,' ').slice(0,40);}"
            + "var nodes=document.querySelectorAll("
            + "'a,button,input,textarea,select,[role=button],[role=checkbox],"
            + "[role=radio],[role=tab],[onclick]');"
            + "var cand=[];var seen={};"
            + "for(var i=0;i<nodes.length;i++){var e=nodes[i];var r=vis(e);if(!r)continue;"
            + "var k=e.tagName.toLowerCase()+(e.type?':'+e.type:'');"
            + "var t='';"
            + "if(e.type=='password'){t='（密码框）';}"
            + "else{t=(e.innerText||'').trim().replace(/\s+/g,' ').slice(0,50);"
            + "if(!t&&(e.type=='submit'||e.type=='button'))t=(e.value||'').slice(0,50);"
            + "if(!t)t=(e.getAttribute('aria-label')||e.title||'').slice(0,50);}"
            + "var href=(e.href||'').slice(0,120);"
            + "var key=k+'|'+t+'|'+href+'|'+Math.round(r.top/24)+'|'+Math.round(r.left/24);"
            + "if(seen[key])continue;seen[key]=1;"
            + "var o={e:e,t:t,k:k,href:href,"
            + "x:Math.round((r.left+r.width/2)/vw*1000),"
            + "y:Math.round((r.top+r.height/2)/vh*1000),"
            + "top:r.top,left:r.left,inV:(r.top>=0&&r.top<vh)?1:0};"
            + "if(k.indexOf('input')==0||k.indexOf('textarea')==0||k.indexOf('select')==0){"
            + "o.f=label(e);"
            + "if(e.type=='checkbox'||e.type=='radio')o.c=e.checked?1:0;"
            + "else if(e.type!='password'&&e.value)o.v=String(e.value).slice(0,40);"
            + "if(e.tagName=='SELECT'){o.o=[];"
            + "for(var j=0;j<e.options.length&&o.o.length<12;j++)"
            + "o.o.push(e.options[j].text.slice(0,30));}}"
            + "if(e.disabled)o.d=1;"
            + "cand.push(o);}"
            + "cand.sort(function(a,b){return a.inV!=b.inV?b.inV-a.inV:"
            + "(a.top-b.top)||(a.left-b.left);});"
            + "cand=cand.slice(0,60);"
            + "var els=[];"
            + "for(var i=0;i<cand.length;i++){var c=cand[i];"
            + "c.e.setAttribute('data-nh-idx',i);"
            + "var o2={i:i,t:c.t,k:c.k,x:c.x,y:c.y,href:c.href,inV:c.inV};"
            + "if(c.f)o2.f=c.f;if(c.v)o2.v=c.v;"
            + "if(c.c!=null)o2.c=c.c;if(c.o)o2.o=c.o;if(c.d)o2.d=1;"
            + "els.push(o2);}"
            + "var heads=[];var hs=document.querySelectorAll('h1,h2,h3');"
            + "for(var i=0;i<hs.length&&heads.length<12;i++){"
            + "var ht=(hs[i].innerText||'').trim().replace(/\s+/g,' ').slice(0,60);"
            + "if(ht)heads.push(hs[i].tagName.toLowerCase()+':'+ht);}"
            + "var dialog='';"
            + "var dl=document.querySelectorAll('[role=dialog],[role=alertdialog],"
            + ".modal,[class*=popup],[class*=dialog]');"
            + "for(var i=0;i<dl.length;i++){if(vis(dl[i])){"
            + "dialog=(dl[i].innerText||'').trim().replace(/\s+/g,' ').slice(0,200);"
            + "if(dialog)break;}}"
            + "var main=document.querySelector('main,article')||document.body;"
            + "var text=(main?main.innerText:'')"
            + ".replace(/\n{3,}/g,'\n\n').slice(0,3500);"
            + "return JSON.stringify({url:location.href,title:document.title,"
            + "heads:heads,text:text,els:els,dialog:dialog,"
            + "frames:document.querySelectorAll('iframe').length,"
            + "sy:Math.round(scrollY),"
            + "atBottom:(scrollY+vh>=document.documentElement.scrollHeight-40)?1:0});"
            + "}catch(err){return '';}})()";

    /** 主线程跑 JS 拿结果（evaluateJavascript 回调是 JSON 编码字符串）。 */
    private static String evalJs(String js, long timeoutMs) {
        if (web == null) return null;
        final String[] holder = new String[1];
        CountDownLatch latch = new CountDownLatch(1);
        ui.post(() -> {
            try {
                if (web == null) { latch.countDown(); return; }
                web.evaluateJavascript(js, value -> {
                    holder[0] = value;
                    latch.countDown();
                });
            } catch (Exception e) { latch.countDown(); }
        });
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        String raw = holder[0];
        if (raw == null || "null".equals(raw)) return null;
        try {
            return new JSONObject("{\"v\":" + raw + "}").optString("v", null);
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONObject snapshot() {
        String json = evalJs(SNAPSHOT_JS, 6000);
        if (json == null || json.isEmpty()) return null;
        try {
            return new JSONObject(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static String screenshot() {
        if (web == null) return null;
        final String[] holder = new String[1];
        CountDownLatch latch = new CountDownLatch(1);
        ui.post(() -> {
            try {
                if (web != null && web.getWidth() > 0 && web.getHeight() > 0) {
                    int targetW = 480;
                    float scale = Math.min(1f, (float) targetW / web.getWidth());
                    Bitmap bmp = Bitmap.createBitmap(
                            Math.max(1, (int) (web.getWidth() * scale)),
                            Math.max(1, (int) (web.getHeight() * scale)),
                            Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(bmp);
                    canvas.scale(scale, scale);
                    web.draw(canvas);
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 42, bos);
                    bmp.recycle();
                    holder[0] = "data:image/jpeg;base64,"
                            + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                }
            } catch (Exception ignored) { }
            latch.countDown();
        });
        try { latch.await(3000, TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return holder[0];
    }

    private static String execute(JSONObject act, String type) {
        switch (type) {
            case "open": {
                String url = act.optString("url").trim();
                if (!isHttp(url)) url = normalizeUrl(url);
                if (!isHttp(url)) return "badurl";
                final String target = url;
                ui.post(() -> { if (web != null) web.loadUrl(target); });
                return "ok";
            }
            case "click": {
                int idx = act.optInt("index", -1);
                String js;
                if (idx >= 0) {
                    // 先滚动到元素可见，稍等滚动落稳再点（复选框/单选原生 click 切换）
                    js = "(function(){var e=document.querySelector('[data-nh-idx=\""
                            + idx + "\"]');if(!e)return 'no';"
                            + "e.scrollIntoView({block:'center'});"
                            + "setTimeout(function(){try{e.focus();}catch(_){}e.click();},320);"
                            + "return 'ok';})()";
                } else {
                    int x = act.optInt("x"), y = act.optInt("y");
                    js = "(function(){var e=document.elementFromPoint("
                            + "innerWidth*" + x + "/1000,innerHeight*" + y + "/1000);"
                            + "if(!e)return 'no';var t=e;"
                            + "while(t&&!(t.tagName=='A'||t.tagName=='BUTTON'||t.onclick"
                            + "||t.getAttribute('role')=='button'))t=t.parentElement;"
                            + "(t||e).click();return 'ok';})()";
                }
                String r = evalJs(js, 5000);
                return r == null ? "no" : r;
            }
            case "select": {
                int idx = act.optInt("index", -1);
                String want = act.optString("text");
                String js = "(function(){var e=document.querySelector('[data-nh-idx=\""
                        + idx + "\"]');"
                        + "if(!e||e.tagName!='SELECT')return 'no';"
                        + "e.scrollIntoView({block:'center'});"
                        + "var want=" + JSONObject.quote(want) + ";"
                        + "for(var i=0;i<e.options.length;i++){"
                        + "if(e.options[i].text.trim()==want||e.options[i].value==want"
                        + "||e.options[i].text.indexOf(want)>=0){e.selectedIndex=i;"
                        + "e.dispatchEvent(new Event('input',{bubbles:true}));"
                        + "e.dispatchEvent(new Event('change',{bubbles:true}));"
                        + "return 'ok';}}return 'nooption';})()";
                String r = evalJs(js, 5000);
                return r == null ? "no" : r;
            }
            case "close_popup": {
                String js = "(function(){"
                        + "document.dispatchEvent(new KeyboardEvent('keydown',"
                        + "{key:'Escape',bubbles:true}));"
                        + "var cands=document.querySelectorAll('button,a,[role=button],span,i');"
                        + "var words=['关闭','×','✕','知道了','我知道了','取消','以后再说',"
                        + "'close','Close'];"
                        + "for(var i=0;i<cands.length;i++){var e=cands[i];"
                        + "var r=e.getBoundingClientRect();"
                        + "if(r.width<4||r.height<4||r.top<0||r.top>innerHeight)continue;"
                        + "var t=(e.innerText||e.getAttribute('aria-label')||'').trim();"
                        + "for(var j=0;j<words.length;j++){"
                        + "if(t==words[j]){e.click();return 'ok';}}}"
                        + "return 'nopopup';})()";
                String r = evalJs(js, 5000);
                return r == null ? "no" : r;
            }
            case "input": {
                int idx = act.optInt("index", -1);
                String text = act.optString("text");
                boolean submit = act.optBoolean("submit", false);
                String js = "(function(){var e=null;"
                        + (idx >= 0
                            ? "e=document.querySelector('[data-nh-idx=\"" + idx + "\"]');"
                            : "")
                        + "if(!e)e=document.activeElement;"
                        + "if(!e||!(e.tagName=='INPUT'||e.tagName=='TEXTAREA')){"
                        + "var all=document.querySelectorAll('input,textarea');"
                        + "for(var i=0;i<all.length;i++){var r=all[i].getBoundingClientRect();"
                        + "if(r.width>4&&r.height>4&&r.top>=0&&r.top<innerHeight"
                        + "&&all[i].type!='hidden'){e=all[i];break;}}}"
                        + "if(!e)return 'no';"
                        + "if(e.type=='password')return 'password';"
                        + "e.scrollIntoView({block:'center'});e.focus();"
                        + "var proto=e.tagName=='TEXTAREA'"
                        + "?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;"
                        + "var setter=Object.getOwnPropertyDescriptor(proto,'value').set;"
                        + "setter.call(e," + JSONObject.quote(text) + ");"
                        + "e.dispatchEvent(new Event('input',{bubbles:true}));"
                        + "e.dispatchEvent(new Event('change',{bubbles:true}));"
                        + (submit
                            ? "setTimeout(function(){"
                              + "var form=e.form;"
                              + "var btn=null;"
                              + "var scope=form||document;"
                              + "var bs=scope.querySelectorAll('button,input[type=submit]');"
                              + "for(var i=0;i<bs.length;i++){"
                              + "var bt=(bs[i].innerText||bs[i].value||'').trim();"
                              + "if(bs[i].type=='submit'||/搜索|提交|确定|查找|search/i.test(bt))"
                              + "{btn=bs[i];break;}}"
                              + "if(btn){btn.click();return;}"
                              + "e.dispatchEvent(new KeyboardEvent('keydown',"
                              + "{key:'Enter',code:'Enter',keyCode:13,bubbles:true}));"
                              + "if(form&&form.requestSubmit)form.requestSubmit();"
                              + "},350);"
                            : "")
                        + "return 'ok';})()";
                String r = evalJs(js, 5000);
                return r == null ? "no" : r;
            }
            case "scroll": {
                boolean up = "up".equals(act.optString("dir"));
                String r = evalJs("window.scrollBy({top:innerHeight*"
                        + (up ? "-0.8" : "0.8") + ",behavior:'smooth'});'ok'", 4000);
                return r == null ? "no" : r;
            }
            case "back": {
                ui.post(() -> { if (web != null && web.canGoBack()) web.goBack(); });
                return "ok";
            }
            case "wait":
                return "ok";
            default:
                return "no";
        }
    }

    /** 服务器决策接口：登录鉴权 + 应用签名，返回动作 JSON。超时/失败重试一次；停止或插话立即断开。 */
    private static JSONObject decide(int gen, JSONObject body) {
        JSONObject r = decideOnce(gen, body);
        if (r != null || stopped(gen) || interjectPending) return r;
        try { Thread.sleep(800); } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); return null;
        }
        if (stopped(gen) || interjectPending) return null;
        setStatus("决策请求失败，自动重试一次…");
        return decideOnce(gen, body);
    }

    private static JSONObject decideOnce(int gen, JSONObject body) {
        HttpURLConnection conn = null;
        try {
            String payload = body.toString();
            conn = (HttpURLConnection) new URL(store.serverBase() + "/api/browser/decide")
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
            byte[] sig = mac.doFinal(("POST\n/api/browser/decide\n" + ts + "\n" + payload).getBytes(StandardCharsets.UTF_8));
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
}
