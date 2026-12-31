package com.nihao.ai;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceError;
import android.webkit.WebResourceResponse;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 妳好AI 主界面：液态玻璃顶栏/侧边栏/菜单/聊天框/调节面板/设置/更新/公告。
 * 入口先查持久化强制更新状态，命中则只进强制页，主界面完全不可用。
 */
public class A extends Activity {

    private Store store;
    private UpdateManager updates;
    private AiClient ai;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private Glass.GlassHostLayout root;
    private LinearLayout contentRoot;
    private FrameLayout overlayLayer;
    private ScrollView chatScroll;
    private LinearLayout chatList;
    private EditText input;
    private Glass.GlassPanel composer;
    private TextView thinkLabel, speedLabel, modelLabel;
    private Glass.GlassPanel thinkBtn, speedBtn, searchBtn, sendBtn;
    private View searchStatusBar;
    private Glass.GlassPanel musicCard;
    private android.widget.ImageView musicCover;
    private TextView musicTitle, musicArtist, musicTime, musicPlayBtn;
    private android.widget.SeekBar musicSeek;
    private boolean musicSeeking = false;
    private boolean musicSearching = false;
    private final Runnable musicTicker = new Runnable() {
        @Override public void run() {
            refreshMusicCard(false);
            if (musicCard != null && musicCard.getVisibility() == View.VISIBLE)
                ui.postDelayed(this, 500);
        }
    };
    private TextView searchStatusText;
    private Ui.IconView sendIcon, searchIcon;
    private TextView searchLabel;

    private List<Store.Conversation> conversations = new ArrayList<>();
    private Store.Conversation current;
    private boolean forceMode = false;
    private volatile boolean pendingRelogin = false;
    private boolean announcementShownThisRun = false;
    private int topInset = 0, bottomInset = 0;

    // 生成状态
    private boolean generating = false;
    private Store.Message streamingMsg;
    private TextView streamingReasoning, streamingReasonTitle;
    private LinearLayout streamingBody;
    private String streamingRenderSig = "";
    private View streamingReasonCard;
    private final StringBuilder pendingContent = new StringBuilder();
    private final StringBuilder pendingReasoning = new StringBuilder();
    private int shownContent = 0, shownReasoning = 0;
    private long genStartMs = 0;    // 本次生成开始（发送时刻）
    private long thinkEndMs = 0;    // 首个正文到达时刻（思考结束）
    private long streamEndMs = 0;   // 流结束/出错时刻（回复完成）
    private long lastTimerTenth = -1;
    private int lastScrollH = -1;
    private boolean streamDone = false;
    private Runnable typewriterStop;

    private static final class Overlay {
        View rootView;
        Runnable closer;
    }
    private final List<Overlay> overlays = new ArrayList<>();

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            init();
        } catch (Throwable e) {
            // 启动兜底：显示错误信息页而不是闪退，便于截图反馈
            showErrorPage(e);
        }
    }

    private void showErrorPage(Throwable e) {
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            e.printStackTrace(new java.io.PrintWriter(sw));
            TextView tv = new TextView(this);
            tv.setText("妳好AI 启动遇到问题，请截图发给开发者：\n\n" + sw);
            tv.setTextSize(13);
            tv.setTextColor(Ui.INK);
            tv.setTextIsSelectable(true);
            tv.setPadding(dp(24), dp(48), dp(24), dp(24));
            ScrollView scroll = new ScrollView(this);
            scroll.setBackgroundColor(Ui.BG);
            scroll.addView(tv);
            setContentView(scroll);
        } catch (Throwable ignored) {
        }
    }

    private void init() {
        if (!verifySignature()) {
            // 防二次打包：签名证书指纹与内置值不一致则拒绝运行
            TextView tv = new TextView(this);
            tv.setText("应用签名校验失败，请从官方渠道重新安装。");
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(32), dp(32), dp(32), dp(32));
            setContentView(tv);
            return;
        }
        store = new Store(this);
        // 成人版未确认年龄时绝不停留在成人版（异常持久化兜底）
        if ("adult".equals(store.modelChoice()) && !store.adultConfirmed()) {
            store.setModelChoice("deepseek");
        }
        updates = new UpdateManager(this, store);
        ai = new AiClient(store);
        Glass.intensity = store.glassIntensity();

        // 注意：setContentView 之前 DecorView 为 null，getInsetsController() 在
        // vivo/OriginOS 上必崩。系统栏设置统一挪到 setContentView 之后
        // applySystemBarsSafely() 里做，且失败静默跳过。
        registerBackCallback();

        UpdateManager.Manifest forced = updates.persistedForce();
        if (forced != null) {
            forceMode = true;
            buildForcePage(forced);
            // 后台复查：清单若已解除强制，自动进主界面
            updates.checkUpdate(new UpdateManager.ManifestCallback() {
                @Override public void onResult(UpdateManager.Manifest m) {
                    ui.post(() -> {
                        if (forceMode && !m.isForcedFor(updates.currentVersionCode())) {
                            forceMode = false;
                            enterApp();
                        }
                    });
                }
                @Override public void onError(String msg) { /* 断网保持强制页 */ }
            });
            return;
        }
        enterApp();
    }

    /** 已登录进主界面，未登录进登录页（登录/注册无需人机验证）。 */
    private void enterApp() {
        if (store.isLoggedIn()) {
            buildMain();
            afterEnterMain();
        } else {
            buildLoginPage();
            checkUpdateOnLogin();
        }
    }

    private void checkUpdateOnLogin() {
        try {
            updates.checkUpdate(new UpdateManager.ManifestCallback() {
                @Override public void onResult(UpdateManager.Manifest m) {
                    ui.post(() -> {
                        if (store.isLoggedIn()) return;
                        if (m.isForcedFor(updates.currentVersionCode())) {
                            forceMode = true;
                            buildForcePage(m);
                        } else {
                            maybeShowOptional(m);
                        }
                    });
                }
                @Override public void onError(String msg) { /* 静默 */ }
            });
        } catch (Throwable ignored) {}
    }


    private boolean verifySignature() {
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(
                    getPackageName(),
                    android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
            android.content.pm.Signature[] sigs =
                    info.signingInfo.getApkContentsSigners();
            if (sigs == null || sigs.length == 0) return false;
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(sigs[0].toByteArray());
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02X", b));
            String expected = Store.d(
                    "GW5sGWJraxxva29qaG9pYxwbHGhjahhiHmMcHhloa2JsbxxibBkZYmwbaW1vGRtibhwfHG4ea2xuHxweaxhsaA==");
            return expected.equals(sb.toString());
        } catch (Exception e) {
            return false;
        }
    }

    private void registerBackCallback() {
        OnBackInvokedCallback cb = () -> {
            if (forceMode) { finish(); return; }
            if (Browser.handleBack()) return;
            if (!overlays.isEmpty()) { closeTopOverlay(); return; }
            finish();
        };
        try {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        } catch (Throwable ignored) {
            // 预测性返回不可用时退回 onBackPressed
        }
    }

    /** 系统栏外观（浅色图标）+ edge-to-edge。必须在 setContentView 之后调用；
     *  任何失败都静默跳过，绝不影响进主界面。 */
    private void applySystemBarsSafely() {
        try {
            getWindow().setDecorFitsSystemWindows(false);
        } catch (Throwable ignored) {
        }
        try {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override public void onBackPressed() {
        if (forceMode) { finish(); return; }
        if (Browser.handleBack()) return;
        if (!overlays.isEmpty()) { closeTopOverlay(); return; }
        super.onBackPressed();
    }

    // ================================================================ 主界面
    private void buildMain() {
        Browser.reset();
        overlays.clear();
        root = new Glass.GlassHostLayout(this);
        root.setBackgroundColor(Ui.BG);
        root.addView(new Ui.BackgroundView(this), Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));

        contentRoot = Ui.column(this);
        root.addView(contentRoot, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));

        // 顶栏
        LinearLayout topBar = Ui.row(this);
        topBar.setPadding(dp(14), dp(10), dp(14), dp(6));
        Glass.GlassPanel menuBtn = glassCircle("menu2", 48);
        menuBtn.setOnClickListener(v -> openSidebar());
        topBar.addView(menuBtn, Ui.lin(dp(48), dp(48)));

        View sp1 = new View(this);
        topBar.addView(sp1, new LinearLayout.LayoutParams(0, 1, 1f));

        Glass.GlassPanel modelCapsule = new Glass.GlassPanel(this);
        modelCapsule.style(999, Ui.GLASS_TINT, 34, 2.2f, 0.35f);
        modelCapsule.shadowDp = 6;
        LinearLayout modelRow = Ui.row(this);
        modelRow.setPadding(dp(16), 0, dp(12), 0);
        modelRow.setGravity(Gravity.CENTER);
        modelLabel = Ui.text(this, store.currentModelLabel(), 15, Ui.INK, true);
        modelRow.addView(modelLabel);
        Ui.IconView chev = new Ui.IconView(this, "chevronDown");
        chev.color(Ui.INK2);
        modelRow.addView(chev, Ui.lin(dp(18), dp(18)));
        modelCapsule.addView(modelRow, Ui.frame(Ui.WRAP, Ui.MATCH, Gravity.CENTER));
        modelCapsule.enableJellyPress();
        modelCapsule.setOnClickListener(v -> openModelMenu(modelCapsule));
        topBar.addView(modelCapsule, Ui.lin(Ui.WRAP, dp(46)));

        View sp2 = new View(this);
        topBar.addView(sp2, new LinearLayout.LayoutParams(0, 1, 1f));

        Glass.GlassPanel dotsBtn = glassCircle("dots", 48);
        dotsBtn.setOnClickListener(v -> openTopMenu());
        topBar.addView(dotsBtn, Ui.lin(dp(48), dp(48)));
        contentRoot.addView(topBar, Ui.lin(Ui.MATCH, Ui.WRAP));
        topBar.setTag("topBar");

        // 聊天区
        chatScroll = new ScrollView(this);
        chatScroll.setFillViewport(true);
        chatScroll.setVerticalScrollBarEnabled(false);
        chatScroll.setVerticalFadingEdgeEnabled(false);
        chatScroll.setFadingEdgeLength(0);
        chatList = Ui.column(this);
        chatList.setPadding(dp(18), dp(10), dp(18), dp(16));
        chatScroll.addView(chatList, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        // 滚动中冻结玻璃背景，停稳 280ms 后才重捕获，避免每帧全屏捕获卡顿
        final Runnable[] scrollCapture = new Runnable[1];
        chatScroll.getViewTreeObserver().addOnScrollChangedListener(() -> {
            if (scrollCapture[0] != null) chatScroll.removeCallbacks(scrollCapture[0]);
            scrollCapture[0] = () -> Glass.requestCapture(chatScroll);
            chatScroll.postDelayed(scrollCapture[0], 280);
        });
        contentRoot.addView(chatScroll, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1f));
        contentRoot.addView(buildMusicCard(), Ui.lin(Ui.MATCH, Ui.WRAP));

        // 底部聊天框
        FrameLayout composerWrap = new FrameLayout(this);
        composerWrap.setPadding(dp(12), dp(4), dp(12), dp(10));
        composerWrap.setTag("composerWrap");
        composer = new Glass.GlassPanel(this);
        composer.style(32, 0x85FFFFFF, 52, 2.6f, 0.45f);
        composer.shadowDp = 10;
        composer.rim = 0.65f;
        LinearLayout composerCol = Ui.column(this);
        composerCol.setPadding(dp(14), dp(12), dp(12), dp(10));

        input = new EditText(this);
        input.setHint("问点什么…");
        input.setHintTextColor(Ui.INK3);
        input.setTextColor(Ui.INK);
        input.setTextSize(16.5f);
        input.setBackground(null);
        input.setMaxLines(5);
        input.setMinLines(1);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) { onSendClicked(); return true; }
            return false;
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { refreshSendButton(); }
        });
        composerCol.addView(input, Ui.lin(Ui.MATCH, Ui.WRAP));
        composerCol.addView(Ui.spacer(this, 1, 8));

        LinearLayout btnRow = Ui.row(this);
        thinkBtn = pillButton("brain", "深度·" + AiClient.THINK_NAMES[store.thinkLevel()]);
        thinkLabel = findLabel(thinkBtn);
        thinkBtn.setOnClickListener(v -> openThinkPanel());
        btnRow.addView(thinkBtn, new LinearLayout.LayoutParams(0, dp(40), 1f));
        btnRow.addView(Ui.spacer(this, 6, 1));

        speedBtn = pillButton("gauge", speedButtonText());
        speedLabel = findLabel(speedBtn);
        speedBtn.setOnClickListener(v -> openSpeedPanel());
        btnRow.addView(speedBtn, new LinearLayout.LayoutParams(0, dp(40), 1f));
        btnRow.addView(Ui.spacer(this, 6, 1));

        searchBtn = glassCircle("globe", 40);
        searchIcon = findIcon(searchBtn);
        searchLabel = null;
        refreshSearchButton();
        searchBtn.setOnClickListener(v -> {
            if ("adult".equals(store.modelChoice())) {
                store.setWebSearch(false);
                refreshSearchButton();
                toast("成人版不使用智能搜索");
                return;
            }
            store.setWebSearch(!store.webSearch());
            refreshSearchButton();
            pulse(searchBtn);
            toast(store.webSearch() ? "智能搜索已开启，模型会自己联网搜索" : "智能搜索已关闭");
        });
        btnRow.addView(searchBtn, Ui.lin(dp(40), dp(40)));
        btnRow.addView(Ui.spacer(this, 6, 1));

        sendBtn = new Glass.GlassPanel(this);
        sendBtn.style(999, Ui.GLASS_TINT_SOFT, 30, 1.8f, 0.3f);
        sendBtn.shadowDp = 5;
        sendIcon = new Ui.IconView(this, "arrowUp");
        sendIcon.color(Ui.INK3);
        sendIcon.strokeDp = 2.4f;
        sendBtn.addView(sendIcon, Ui.frame(dp(24), dp(24), Gravity.CENTER));
        sendBtn.enableJellyPress();
        sendBtn.setOnClickListener(v -> onSendClicked());
        btnRow.addView(sendBtn, Ui.lin(dp(44), dp(44)));
        composerCol.addView(btnRow, Ui.lin(Ui.MATCH, Ui.WRAP));

        composer.addView(composerCol, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        composerWrap.addView(composer, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM));
        contentRoot.addView(composerWrap, Ui.lin(Ui.MATCH, Ui.WRAP));

        // 左边缘滑动打开侧边栏
        View edge = new View(this);
        edge.setOnTouchListener(new EdgeOpenTouch());
        root.addView(edge, Ui.frame(dp(20), Ui.MATCH, Gravity.START | Gravity.CENTER_VERTICAL));

        overlayLayer = new FrameLayout(this);
        root.addView(overlayLayer, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));

        applyInsets(root, topBar, composerWrap);
        setContentView(root);
        applySystemBarsSafely();

        try {
            conversations = store.loadConversations();
        } catch (Throwable e) {
            conversations = new ArrayList<>();
        }
        if (conversations == null) conversations = new ArrayList<>();
        current = null;
        String lastId = store.lastConversationId();
        for (Store.Conversation c : conversations) {
            if (c.id.equals(lastId)) { current = c; break; }
        }
        if (current == null) {
            current = conversations.isEmpty() ? new Store.Conversation() : conversations.get(0);
            if (conversations.isEmpty()) conversations.add(current);
        }
        rebuildChat();
        refreshSendButton();
        root.requestCapture();
        startBackgroundCaptureTicker();
    }

    private void applyInsets(View rootView, View topBar, View composerWrap) {
        rootView.setOnApplyWindowInsetsListener((v, insets) -> {
            int status = insets.getInsets(WindowInsets.Type.statusBars()).top;
            int nav = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
            int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
            topInset = status;
            bottomInset = Math.max(nav, ime);
            topBar.setPadding(dp(14), status + dp(8), dp(14), dp(6));
            composerWrap.setPadding(dp(12), dp(4), dp(12), bottomInset + dp(10));
            Glass.requestCapture(rootView);
            return insets;
        });
    }

    private boolean captureTickerOn;
    private void startBackgroundCaptureTicker() {
        if (captureTickerOn) return;
        captureTickerOn = true;
        // 4 秒一次的延时任务即可，不要每帧空转 Choreographer
        Runnable[] tick = new Runnable[1];
        tick[0] = () -> {
            if (overlays.isEmpty() && !forceMode && root != null) root.requestCapture();
            if (root != null && !isDestroyed()) root.postDelayed(tick[0], 4000);
        };
        if (root != null) root.postDelayed(tick[0], 4000);
    }

    private int dp(float v) { return Ui.dp(this, v); }

    private Glass.GlassPanel glassCircle(String icon, int sizeDp) {
        Glass.GlassPanel p = new Glass.GlassPanel(this);
        p.style(999, Ui.GLASS_TINT, 36, 2f, 0.4f);
        p.shadowDp = 6;
        Ui.IconView iv = new Ui.IconView(this, icon);
        iv.color(Ui.INK);
        p.addView(iv, Ui.frame(dp(sizeDp * 0.52f), dp(sizeDp * 0.52f), Gravity.CENTER));
        p.enableJellyPress();
        return p;
    }

    /** 真玻璃胶囊按钮：背景捕获 + shader 折射，不是半透明色块。 */

    // 按类型递归找子控件，避免子 View 顺序变化导致强转崩溃
    private static TextView findLabel(View v) {
        if (v instanceof TextView) return (TextView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView r = findLabel(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }
    private static Ui.IconView findIcon(View v) {
        if (v instanceof Ui.IconView) return (Ui.IconView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                Ui.IconView r = findIcon(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }
    private Glass.GlassPanel pillButton(String icon, String label) {
        Glass.GlassPanel p = new Glass.GlassPanel(this);
        p.style(999, Ui.GLASS_TINT, 34, 2f, 0.45f);
        p.shadowDp = 4;
        p.rim = 0.6f;
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER);
        row.setPadding(dp(10), 0, dp(10), 0);
        Ui.IconView iv = new Ui.IconView(this, icon);
        iv.color(Ui.INK);
        row.addView(iv, Ui.lin(dp(17), dp(17)));
        row.addView(Ui.spacer(this, 5, 1));
        TextView tv = Ui.text(this, label, 13f, Ui.INK, true);
        tv.setMaxLines(1);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(tv);
        p.addView(row, Ui.frame(Ui.WRAP, Ui.MATCH, Gravity.CENTER));
        p.enableJellyPress();
        return p;
    }

    private String speedButtonText() {
        int cps = store.charsPerSec();
        for (int i = 0; i < AiClient.SPEED_CPS.length; i++) {
            if (AiClient.SPEED_CPS[i] == cps) return "速度·" + AiClient.SPEED_NAMES[i];
        }
        return cps + "字/秒";
    }

    private void refreshSearchButton() {
        boolean on = store.webSearch();
        searchBtn.tintColor = on ? Ui.GLASS_TINT_BLUE : Ui.GLASS_TINT;
        searchBtn.refractionDp = on ? 46 : 34;
        if (searchIcon != null) searchIcon.color(on ? Color.WHITE : Ui.INK);
        if (searchLabel != null) searchLabel.setTextColor(on ? Color.WHITE : Ui.INK);
        searchBtn.invalidate();
    }

    private void refreshSendButton() {
        if (sendBtn == null) return;
        if (generating) {
            sendBtn.tintColor = 0xB3FF3B30;
            sendIcon.name = "stop";
            sendIcon.color(Color.WHITE);
        } else {
            boolean has = input != null && input.getText().toString().trim().length() > 0;
            sendBtn.tintColor = has ? Ui.GLASS_TINT_BLUE : Ui.GLASS_TINT_SOFT;
            sendIcon.name = "arrowUp";
            sendIcon.color(has ? Color.WHITE : Ui.INK3);
        }
        sendIcon.invalidate();
        sendBtn.invalidate();
    }

    private void pulse(View v) {
        Glass.animate(1, 1.06, 500, 22, x -> {
            v.setScaleX((float) x); v.setScaleY((float) x);
        }, () -> Glass.animate(1.06, 1, 380, 16, x -> {
            v.setScaleX((float) x); v.setScaleY((float) x);
        }, null));
    }

    // ================================================================ 聊天渲染
    private void rebuildChat() {
        chatList.removeAllViews();
        if (current == null || current.messages.isEmpty()) {
            chatList.addView(buildEmptyState(), Ui.lin(Ui.MATCH, Ui.WRAP));
        } else {
            for (Store.Message m : current.messages) {
                chatList.addView(buildMessageView(m), Ui.lin(Ui.MATCH, Ui.WRAP));
            }
        }
        scrollToBottom(false);
        Glass.requestCapture(chatList);
    }

    private View buildEmptyState() {
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(6), dp(56), dp(6), dp(20));
        TextView hello = Ui.text(this, "妳好，今天想聊点什么？", 30, Ui.INK, true);
        hello.setLineSpacing(0, 1.25f);
        col.addView(hello);
        col.addView(Ui.spacer(this, 1, 10));
        TextView sub = Ui.text(this, "深度思考五档可调，智能搜索能联网查资料，\n所有玻璃都是真折射，摸一摸试试。", 15, Ui.INK2, false);
        sub.setLineSpacing(0, 1.45f);
        col.addView(sub);
        col.addView(Ui.spacer(this, 1, 26));
        String[] suggestions = {
                "用一句话讲清量子纠缠", "帮我写一首关于秋天的短诗",
                "液态玻璃的折射是怎么实现的？", "给我一个今天的健身计划"};
        for (int i = 0; i < suggestions.length; i += 2) {
            LinearLayout row = Ui.row(this);
            for (int j = i; j < Math.min(i + 2, suggestions.length); j++) {
                String s = suggestions[j];
                Glass.GlassPanel chip = new Glass.GlassPanel(this);
                chip.style(24, Ui.GLASS_TINT, 38, 2.2f, 0.45f);
                chip.shadowDp = 4;
                TextView tv = Ui.text(this, s, 14, Ui.INK, false);
                tv.setPadding(dp(14), dp(12), dp(14), dp(12));
                tv.setLineSpacing(0, 1.3f);
                chip.addView(tv, Ui.frame(Ui.WRAP, Ui.WRAP, Gravity.CENTER));
                chip.enableJellyPress();
                chip.setOnClickListener(v -> {
                    input.setText(s);
                    onSendClicked();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Ui.WRAP, 1f);
                if (j > i) lp.leftMargin = dp(10);
                row.addView(chip, lp);
            }
            col.addView(row, Ui.lin(Ui.MATCH, Ui.WRAP));
            col.addView(Ui.spacer(this, 1, 10));
        }
        return col;
    }

    private View buildMessageView(Store.Message m) {
        if ("user".equals(m.role)) {
            LinearLayout row = Ui.row(this);
            row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            row.setPadding(dp(48), dp(6), 0, dp(6));
            Glass.GlassPanel bubble = new Glass.GlassPanel(this);
            bubble.style(24, 0xE60A84FF, 44, 2.2f, 0.4f); // 气泡高不透明，防穿模透字
            bubble.shadowDp = 5;
            TextView tv = Ui.text(this, m.content, 16, Color.WHITE, false);
            tv.setPadding(dp(16), dp(11), dp(16), dp(11));
            tv.setLineSpacing(0, 1.4f);
            tv.setTextIsSelectable(true);
            bubble.addView(tv, Ui.frame(Ui.WRAP, Ui.WRAP, Gravity.CENTER));
            row.addView(bubble, Ui.lin(Ui.WRAP, Ui.WRAP));
            return row;
        }
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(2), dp(8), dp(24), dp(8));
        if (m.reasoning != null && !m.reasoning.trim().isEmpty()) {
            col.addView(buildReasoningCard(m, false), Ui.lin(Ui.MATCH, Ui.WRAP));
            col.addView(Ui.spacer(this, 1, 8));
        }
        LinearLayout body = Ui.column(this);
        renderAssistantContent(body, m.content, false);
        col.addView(body, Ui.lin(Ui.MATCH, Ui.WRAP));
        View sources = buildSourcesView(m.sources);
        if (sources != null) {
            col.addView(Ui.spacer(this, 1, 10));
            col.addView(sources, Ui.lin(Ui.MATCH, Ui.WRAP));
        }
        if (m.totalMs > 0) {
            col.addView(Ui.spacer(this, 1, 8));
            String foot = (m.thinkMs > 0 && m.totalMs > m.thinkMs)
                    ? "思考 " + fmtDur(m.thinkMs) + " · 回复 " + fmtDur(m.totalMs - m.thinkMs)
                            + " · 共 " + fmtDur(m.totalMs)
                    : "用时 " + fmtDur(m.totalMs);
            col.addView(Ui.text(this, foot, 11.5f, Ui.INK3, false), Ui.lin(Ui.WRAP, Ui.WRAP));
        }
        if (m.errorCode != null && !m.errorCode.isEmpty()) {
            col.addView(Ui.spacer(this, 1, 10));
            Glass.GlassPanel copyBtn = pillButton("copy", "复制失败原因");
            final String code = m.errorCode;
            copyBtn.setOnClickListener(v -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("妳好AI失败原因",
                                code + "\n" + Diag.quickSummary(this, store)));
                    toast("已复制失败原因，发给开发者即可");
                }
            });
            LinearLayout row = Ui.row(this);
            row.addView(copyBtn, Ui.lin(Ui.WRAP, dp(36)));
            col.addView(row, Ui.lin(Ui.WRAP, Ui.WRAP));
        }
        return col;
    }

    /** 时长格式：5.6s / 1分05秒。 */
    private static String fmtDur(long ms) {
        if (ms < 60000) return String.format(Locale.US, "%.1fs", ms / 1000.0);
        long s = ms / 1000;
        return (s / 60) + "分" + String.format(Locale.US, "%02d", s % 60) + "秒";
    }

    private View buildReasoningCard(Store.Message m, boolean streaming) {
        Glass.GlassPanel card = new Glass.GlassPanel(this);
        card.style(24, 0xCCFFFFFF, 36, 2.4f, 0.6f); // 思考卡不透底下内容
        card.shadowDp = 3;
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout head = Ui.row(this);
        Ui.IconView iv = new Ui.IconView(this, "brain");
        iv.color(Ui.ACCENT_DARK);
        head.addView(iv, Ui.lin(dp(18), dp(18)));
        head.addView(Ui.spacer(this, 6, 1));
        TextView title = Ui.text(this, streaming ? "思考中 · 0.0s"
                : (m.thinkMs > 0 ? "已深度思考 · 用时 " + fmtDur(m.thinkMs) : "已深度思考"),
                13.5f, Ui.INK2, true);
        head.addView(title);
        View sp = new View(this);
        head.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
        Ui.IconView chev = new Ui.IconView(this, "chevronDown");
        chev.color(Ui.INK3);
        head.addView(chev, Ui.lin(dp(16), dp(16)));
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        TextView body = Ui.text(this, m.reasoning, 13.5f, Ui.INK2, false);
        body.setLineSpacing(0, 1.45f);
        body.setPadding(0, dp(6), 0, 0);
        body.setVisibility(streaming ? View.VISIBLE : View.GONE);
        col.addView(body, Ui.lin(Ui.MATCH, Ui.WRAP));
        card.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        card.setOnClickListener(v -> {
            boolean show = body.getVisibility() != View.VISIBLE;
            body.setVisibility(show ? View.VISIBLE : View.GONE);
            chev.setRotation(show ? 180 : 0);
            Glass.requestCapture(card);
        });
        if (streaming) {
            streamingReasonCard = card;
            streamingReasoning = body;
            streamingReasonTitle = title;
        }
        return card;
    }

    private View buildSourcesView(String sourcesJson) {
        if (sourcesJson == null || sourcesJson.trim().isEmpty()) return null;
        try {
            JSONArray arr = new JSONArray(sourcesJson);
            if (arr.length() == 0) return null;
            LinearLayout col = Ui.column(this);
            TextView head = Ui.text(this, "参考来源", 12.5f, Ui.INK3, true);
            col.addView(head);
            col.addView(Ui.spacer(this, 1, 6));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String title = o.optString("title", o.optString("url", ""));
                String url = o.optString("url", "");
                Glass.GlassPanel chip = new Glass.GlassPanel(this);
                chip.style(18, Ui.GLASS_TINT_SOFT, 30, 1.8f, 0.5f);
                TextView tv = Ui.text(this, "[" + (i + 1) + "]  " + title, 13, Ui.ACCENT_DARK, false);
                tv.setPadding(dp(12), dp(8), dp(12), dp(8));
                tv.setMaxLines(1);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                chip.addView(tv, Ui.frame(Ui.WRAP, Ui.WRAP, Gravity.CENTER));
                chip.enableJellyPress();
                chip.setOnClickListener(v -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignored) { toast("打不开这个链接"); }
                });
                col.addView(chip, Ui.lin(Ui.WRAP, Ui.WRAP));
                col.addView(Ui.spacer(this, 1, 6));
            }
            return col;
        } catch (Exception e) {
            return null;
        }
    }

    // ================================================================ HTML 文件卡片
    /** 回复分段：普通文字 / HTML 代码块。 */
    private static final class Seg {
        boolean html;
        boolean closed;
        String text;
        Seg(boolean html, boolean closed, String text) {
            this.html = html; this.closed = closed; this.text = text;
        }
    }

    private static boolean isHtmlFence(String trimmed) {
        String t = trimmed.replace(" ", "").toLowerCase(Locale.US);
        return t.equals("```html") || t.equals("```htm");
    }

    /** 解析 ```html 代码块（以及裸 <!DOCTYPE html>…</html>）为文件段，其余为文字段。 */
    private static List<Seg> parseHtmlSegments(String content) {
        List<Seg> segs = new ArrayList<>();
        if (content == null) content = "";
        String[] lines = content.split("\n", -1);
        StringBuilder text = new StringBuilder();
        StringBuilder html = null;
        boolean rawHtml = false;
        for (String line : lines) {
            String trimmed = line.trim();
            String lower = (trimmed.startsWith("<") || html != null)
                    ? trimmed.toLowerCase(Locale.US) : trimmed;
            if (html == null && isHtmlFence(trimmed)) {
                if (text.toString().trim().length() > 0)
                    segs.add(new Seg(false, true, text.toString()));
                text.setLength(0);
                html = new StringBuilder();
                rawHtml = false;
                continue;
            }
            if (html == null && lower.startsWith("<!doctype html")) {
                if (text.toString().trim().length() > 0)
                    segs.add(new Seg(false, true, text.toString()));
                text.setLength(0);
                html = new StringBuilder();
                rawHtml = true;
                html.append(line).append("\n");
                continue;
            }
            if (html != null) {
                if (!rawHtml && trimmed.startsWith("```")) {
                    segs.add(new Seg(true, true, html.toString()));
                    html = null;
                    continue;
                }
                html.append(line).append("\n");
                if (rawHtml && lower.contains("</html>")) {
                    segs.add(new Seg(true, true, html.toString()));
                    html = null;
                    rawHtml = false;
                }
                continue;
            }
            text.append(line).append("\n");
        }
        if (html != null) segs.add(new Seg(true, false, html.toString()));
        else if (text.toString().trim().length() > 0)
            segs.add(new Seg(false, true, text.toString()));
        return segs;
    }

    private void renderAssistantContent(LinearLayout container, String content,
                                        boolean streaming) {
        renderSegments(container,
                parseHtmlSegments(stripActionMarkers(content, false)), streaming);
    }

    private void renderSegments(LinearLayout container, List<Seg> segs, boolean streaming) {
        container.removeAllViews();
        int htmlIdx = 0;
        for (int i = 0; i < segs.size(); i++) {
            Seg s = segs.get(i);
            View v;
            if (s.html) {
                htmlIdx++;
                String name = htmlIdx == 1 ? "index.html" : "index-" + htmlIdx + ".html";
                v = buildHtmlCard(s.text, name, s.closed, streaming);
            } else {
                TextView tv = Ui.text(this, "", 16.5f, Ui.INK, false);
                tv.setText(Markdown.render(s.text.trim()));
                tv.setLineSpacing(0, 1.5f);
                tv.setTextIsSelectable(true);
                v = tv;
            }
            LinearLayout.LayoutParams lp = Ui.lin(Ui.MATCH, Ui.WRAP);
            if (i > 0) lp.topMargin = dp(10);
            container.addView(v, lp);
        }
    }

    /** 流式上屏：结构不变时只更新文字/生成中大小，HTML 闭合瞬间才重建成卡片。 */
    private void updateStreamingContent(String content) {
        content = stripActionMarkers(content, true);
        List<Seg> segs = parseHtmlSegments(content);
        StringBuilder sig = new StringBuilder();
        for (Seg s : segs) {
            sig.append(s.html ? 'H' : 'T').append(s.closed ? '1' : '0');
            if (s.html && s.closed) sig.append(s.text.hashCode());
            sig.append(';');
        }
        if (!sig.toString().equals(streamingRenderSig)
                || streamingBody.getChildCount() != segs.size()) {
            streamingRenderSig = sig.toString();
            renderSegments(streamingBody, segs, true);
            return;
        }
        for (int i = 0; i < segs.size(); i++) {
            Seg s = segs.get(i);
            View child = streamingBody.getChildAt(i);
            if (!s.html && child instanceof TextView) {
                ((TextView) child).setText(Markdown.render(s.text.trim()));
            } else if (s.html && !s.closed && child.getTag() instanceof TextView) {
                ((TextView) child.getTag()).setText(
                        "正在生成网页… · " + formatSize(s.text));
            }
        }
    }

    private static String formatSize(String s) {
        int bytes = s.getBytes(StandardCharsets.UTF_8).length;
        if (bytes < 1024) return bytes + " B";
        return String.format(Locale.US, "%.1f KB", bytes / 1024f);
    }

    private View buildHtmlCard(String html, String fileName, boolean closed,
                               boolean streaming) {
        Glass.GlassPanel card = new Glass.GlassPanel(this);
        card.style(24, 0xCCFFFFFF, 40, 2.4f, 0.55f);
        card.shadowDp = 5;
        card.rim = 0.65f;
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout head = Ui.row(this);
        Ui.IconView iv = new Ui.IconView(this, "file");
        iv.color(Ui.ACCENT_DARK);
        head.addView(iv, Ui.lin(dp(30), dp(30)));
        head.addView(Ui.spacer(this, 12, 1));
        LinearLayout titles = Ui.column(this);
        titles.addView(Ui.text(this, fileName, 16, Ui.INK, true));
        String subText;
        if (!closed && streaming) subText = "正在生成网页… · " + formatSize(html);
        else if (!closed) subText = formatSize(html) + " · HTML 网页（未生成完整）";
        else subText = formatSize(html) + " · HTML 网页";
        TextView sub = Ui.text(this, subText, 13, Ui.INK2, false);
        titles.addView(sub);
        head.addView(titles, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        if (closed || !streaming) {
            TextView preview = Ui.text(this, "点击预览", 14, Ui.ACCENT_DARK, true);
            head.addView(preview);
            Ui.IconView chev = new Ui.IconView(this, "chevronRight");
            chev.color(Ui.ACCENT_DARK);
            head.addView(chev, Ui.lin(dp(18), dp(18)));
        }
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        card.setTag(sub);

        if (closed || !streaming) {
            col.addView(Ui.spacer(this, 1, 12));
            LinearLayout actions = Ui.row(this);
            Glass.GlassPanel sourceBtn = pillButton("file", "查看源码");
            Glass.GlassPanel copyBtn = pillButton("copy", "复制源码");
            actions.addView(sourceBtn, Ui.lin(Ui.WRAP, dp(36)));
            actions.addView(Ui.spacer(this, 10, 1));
            actions.addView(copyBtn, Ui.lin(Ui.WRAP, dp(36)));
            col.addView(actions, Ui.lin(Ui.WRAP, Ui.WRAP));
            TextView source = Ui.text(this, "", 12, Ui.INK2, false);
            source.setTypeface(android.graphics.Typeface.MONOSPACE);
            source.setLineSpacing(0, 1.35f);
            source.setPadding(0, dp(12), 0, 0);
            source.setTextIsSelectable(true);
            source.setVisibility(View.GONE);
            col.addView(source, Ui.lin(Ui.MATCH, Ui.WRAP));
            sourceBtn.setOnClickListener(v -> {
                boolean show = source.getVisibility() != View.VISIBLE;
                if (show && source.getText().length() == 0) source.setText(html);
                source.setVisibility(show ? View.VISIBLE : View.GONE);
                TextView label = findLabel(sourceBtn);
                if (label != null) label.setText(show ? "收起源码" : "查看源码");
                Glass.requestCapture(card);
            });
            copyBtn.setOnClickListener(v -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText(fileName, html));
                    toast("源码已复制");
                }
            });
            card.enableJellyPress();
            card.setOnClickListener(v -> openHtmlPreview(html, fileName));
        }
        card.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        return card;
    }

    private TextView previewBarButton(String label) {
        TextView tv = Ui.text(this, label, 13.5f, Ui.INK, true);
        tv.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), 0x1A1A1D21);
        tv.setBackground(bg);
        return tv;
    }

    /** 全屏预览：WebView 仅用于预览，与应用数据隔离，禁文件/内容访问。 */
    private void openHtmlPreview(String html, String fileName) {
        if (overlayLayer == null) return;
        FrameLayout overlayRoot = new FrameLayout(this);
        overlayRoot.setBackgroundColor(Color.WHITE);
        LinearLayout col = Ui.column(this);

        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(0xFFF7F3EC);
        bar.setPadding(dp(10), topInset + dp(8), dp(10), dp(8));
        TextView closeBtn = previewBarButton("关闭");
        bar.addView(closeBtn);
        bar.addView(Ui.spacer(this, 8, 1));
        TextView title = Ui.text(this, fileName, 15, Ui.INK, true);
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(title, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        TextView refreshBtn = previewBarButton("刷新");
        TextView saveBtn = previewBarButton("保存");
        TextView shareBtn = previewBarButton("分享");
        TextView browserBtn = previewBarButton("浏览器");
        bar.addView(refreshBtn);
        bar.addView(Ui.spacer(this, 6, 1));
        bar.addView(saveBtn);
        bar.addView(Ui.spacer(this, 6, 1));
        bar.addView(shareBtn);
        bar.addView(Ui.spacer(this, 6, 1));
        bar.addView(browserBtn);
        col.addView(bar, Ui.lin(Ui.MATCH, Ui.WRAP));

        WebView web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setAllowFileAccessFromFileURLs(false);
        ws.setAllowUniversalAccessFromFileURLs(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        ws.setSupportZoom(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(
                    WebView view, WebResourceRequest request) {
                String url = request.getUrl() == null ? "" : request.getUrl().toString();
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    // 外部链接交给系统浏览器，预览页本身不跳走
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignored) { toast("打不开这个链接"); }
                    return true;
                }
                return !url.startsWith("about:") && !url.startsWith("data:");
            }
        });
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
        col.addView(web, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1f));
        overlayRoot.addView(col, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        overlayLayer.addView(overlayRoot, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));

        Overlay overlay = new Overlay();
        overlay.rootView = overlayRoot;
        final boolean[] closing = {false};
        overlay.closer = () -> {
            if (closing[0]) return;
            closing[0] = true;
            overlays.remove(overlay);
            try {
                web.stopLoading();
                web.loadUrl("about:blank");
                web.destroy();
            } catch (Throwable ignored) {}
            overlayLayer.removeView(overlayRoot);
        };
        overlays.add(overlay);
        closeBtn.setOnClickListener(v -> overlay.closer.run());
        refreshBtn.setOnClickListener(v ->
                web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null));
        saveBtn.setOnClickListener(v -> saveHtmlToDownloads(html, fileName));
        shareBtn.setOnClickListener(v -> shareHtmlFile(html, fileName, false));
        browserBtn.setOnClickListener(v -> shareHtmlFile(html, fileName, true));
        overlayRoot.setAlpha(0f);
        overlayRoot.setTranslationY(dp(24));
        overlayRoot.animate().alpha(1f).translationY(0f).setDuration(240).start();
    }

    private void saveHtmlToDownloads(String html, String fileName) {
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "text/html");
            values.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/妳好AI");
            Uri uri = getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) { toast("保存失败"); return; }
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) { toast("保存失败"); return; }
                out.write(html.getBytes(StandardCharsets.UTF_8));
            }
            toast("已保存到 下载/妳好AI/" + fileName);
        } catch (Exception e) {
            toast("保存失败");
        }
    }

    /** 写到 cache/html/ 后经自写 Provider 分享或用浏览器打开。 */
    private void shareHtmlFile(String html, String fileName, boolean openInBrowser) {
        try {
            File dir = new File(getCacheDir(), "html");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, fileName);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(html.getBytes(StandardCharsets.UTF_8));
            }
            Uri uri = Uri.parse(
                    "content://com.nihao.ai.updateprovider/html/" + fileName);
            Intent intent;
            if (openInBrowser) {
                intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(uri, "text/html");
            } else {
                intent = new Intent(Intent.ACTION_SEND);
                intent.setType("text/html");
                intent.putExtra(Intent.EXTRA_STREAM, uri);
                intent.putExtra(Intent.EXTRA_SUBJECT, fileName);
            }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(openInBrowser ? intent
                    : Intent.createChooser(intent, "分享 " + fileName));
        } catch (Exception e) {
            toast(openInBrowser ? "没有能打开的浏览器" : "分享失败");
        }
    }

    private void scrollToBottom(boolean animate) {
        chatScroll.post(() -> {
            if (animate) chatScroll.smoothScrollTo(0, chatList.getHeight());
            else chatScroll.scrollTo(0, chatList.getHeight());
        });
    }

    private boolean nearBottom() {
        int diff = chatList.getHeight() - (chatScroll.getScrollY() + chatScroll.getHeight());
        return diff < dp(160);
    }

    // ================================================================ 发送
    private void onSendClicked() {
        if (!store.isLoggedIn()) { buildLoginPage(); checkUpdateOnLogin(); return; }
        if (generating) {
            ai.cancel();
            finishGeneration(true);
            return;
        }
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        input.setText("");
        hideKeyboard();
        if (isBrowserTask(text)) { startBrowserFromChat(text, true); return; }
        if (isControlTask(text)) { startControlFromChat(text, true); return; }
        sendMessage(text);
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
    }

    private void sendMessage(String text) {
        if (current.messages.isEmpty()) {
            chatList.removeAllViews();
            current.title = text.length() > 22 ? text.substring(0, 22) + "…" : text;
        }
        Store.Message userMsg = new Store.Message("user");
        userMsg.content = text;
        current.messages.add(userMsg);
        current.ts = System.currentTimeMillis();
        chatList.addView(buildMessageView(userMsg), Ui.lin(Ui.MATCH, Ui.WRAP));
        scrollToBottom(true);
        persistConversations();

        Store.Message aiMsg = new Store.Message("assistant");
        current.messages.add(aiMsg);
        streamingMsg = aiMsg;

        LinearLayout col = Ui.column(this);
        col.setPadding(dp(2), dp(8), dp(24), dp(8));
        if (store.thinkLevel() > 0) {
            col.addView(buildReasoningCard(aiMsg, true), Ui.lin(Ui.MATCH, Ui.WRAP));
            col.addView(Ui.spacer(this, 1, 8));
        } else {
            streamingReasonCard = null;
            streamingReasoning = null;
            streamingReasonTitle = null;
        }
        streamingBody = Ui.column(this);
        streamingRenderSig = "";
        renderAssistantContent(streamingBody, "", true);
        col.addView(streamingBody, Ui.lin(Ui.MATCH, Ui.WRAP));
        chatList.addView(col, Ui.lin(Ui.MATCH, Ui.WRAP));
        scrollToBottom(true);
        Glass.requestCapture(chatList);

        generating = true;
        streamDone = false;
        genStartMs = System.currentTimeMillis();
        thinkEndMs = 0;
        streamEndMs = 0;
        lastTimerTenth = -1;
        pendingContent.setLength(0);
        pendingReasoning.setLength(0);
        shownContent = 0;
        shownReasoning = 0;
        refreshSendButton();
        startTypewriter();

        ai.extraSystem = "";
        ai.webSearch = !"adult".equals(store.modelChoice()) && store.webSearch();
        if (ai.webSearch) {
            searchStatusBar = buildSearchStatusBar();
            chatList.addView(searchStatusBar, chatList.getChildCount() - 1, Ui.lin(Ui.WRAP, Ui.WRAP));
            scrollToBottom(true);
            Glass.requestCapture(chatList);
        }
        ai.send(new ArrayList<>(current.messages.subList(0, current.messages.size() - 1)),
                streamCallback(aiMsg));
    }

    private View buildSearchStatusBar() {
        Glass.GlassPanel bar = new Glass.GlassPanel(this);
        bar.style(999, Ui.GLASS_TINT, 36, 2f, 0.5f);
        bar.shadowDp = 4;
        LinearLayout row = Ui.row(this);
        row.setPadding(dp(14), dp(8), dp(16), dp(8));
        Ui.IconView iv = new Ui.IconView(this, "globe");
        iv.color(Ui.ACCENT_DARK);
        row.addView(iv, Ui.lin(dp(18), dp(18)));
        row.addView(Ui.spacer(this, 7, 1));
        searchStatusText = Ui.text(this, "正在联网搜索…", 13.5f, Ui.INK2, true);
        TextView tv = searchStatusText;
        row.addView(tv);
        bar.addView(row, Ui.frame(Ui.WRAP, Ui.WRAP, Gravity.CENTER));
        // 流光呼吸
        Glass.animate(0.55, 1, 160, 14, x -> bar.setMaterialize((float) x), null);
        return bar;
    }

    private AiClient.Callback streamCallback(Store.Message aiMsg) {
        return new AiClient.Callback() {
            @Override public void onReasoning(String delta) {
                synchronized (pendingReasoning) { pendingReasoning.append(delta); }
            }
            @Override public void onContent(String delta) {
                if (thinkEndMs == 0) {
                    thinkEndMs = System.currentTimeMillis();
                    final long thinkMs = thinkEndMs - genStartMs;
                    ui.post(() -> {
                        if (streamingReasonTitle != null) {
                            boolean hasReason;
                            synchronized (pendingReasoning) {
                                hasReason = pendingReasoning.length() > 0;
                            }
                            streamingReasonTitle.setText(hasReason
                                    ? "已深度思考 · 用时 " + fmtDur(thinkMs) : "已深度思考");
                        }
                    });
                }
                synchronized (pendingContent) { pendingContent.append(delta); }
            }
            @Override public void onSearching(String query) {
                ui.post(() -> {
                    if (searchStatusText != null) searchStatusText.setText("正在百度搜索：" + query);
                });
            }
            @Override public void onFetching(String url) {
                ui.post(() -> {
                    if (searchStatusText != null) searchStatusText.setText("正在打开网页…");
                });
            }
            @Override public void onSources(String sourcesJson) {
                ui.post(() -> {
                    try {
                        JSONArray add = new JSONArray(sourcesJson);
                        JSONArray cur = aiMsg.sources == null || aiMsg.sources.isEmpty()
                                ? new JSONArray() : new JSONArray(aiMsg.sources);
                        for (int i = 0; i < add.length(); i++) cur.put(add.getJSONObject(i));
                        aiMsg.sources = cur.toString();
                    } catch (Exception ignored) {}
                });
            }
            @Override public void onDone() {
                if (streamEndMs == 0) streamEndMs = System.currentTimeMillis();
                ui.post(() -> {
                    streamDone = true;
                    if (searchStatusBar != null) { chatList.removeView(searchStatusBar); searchStatusBar = null; }
                });
            }
            @Override public boolean onNeedVerify() {
                // 后台线程等待用户在弹窗里完成人机验证，过了自动重试发送
                java.util.concurrent.CountDownLatch latch =
                        new java.util.concurrent.CountDownLatch(1);
                boolean[] result = {false};
                ui.post(() -> showVerifyDialog(latch, result));
                try {
                    latch.await(300, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    return false;
                }
                if (result[0]) {
                    genStartMs = System.currentTimeMillis();
                    thinkEndMs = 0;
                    streamEndMs = 0;
                    lastTimerTenth = -1;
                }
                return result[0];
            }
            @Override public void onUnauthorized() {
                pendingRelogin = true;
            }
            @Override public void onError(String humanMessage, String code) {
                if (streamEndMs == 0) streamEndMs = System.currentTimeMillis();
                aiMsg.errorCode = code == null ? "" : code;
                ui.post(() -> {
                    synchronized (pendingContent) {
                        pendingContent.append("\n\n⚠️ ").append(humanMessage);
                    }
                    streamDone = true;
                    if (searchStatusBar != null) { chatList.removeView(searchStatusBar); searchStatusBar = null; }
                });
            }
        };
    }

    /** 打字机上屏：速度滑杆真实控制 charsPerSec。 */
    private void startTypewriter() {
        stopTypewriter();
        final long[] last = {System.currentTimeMillis()};
        final long[] lastUi = {0};
        typewriterStop = Glass.everyFrame(dt -> {
            long now = System.currentTimeMillis();
            // UI 合并节流到约 30fps：帧间只攒字，不重排 Markdown/不滚动
            boolean streamEnded;
            synchronized (pendingContent) { streamEnded = streamDone; }
            if (now - lastUi[0] < 33 && !streamEnded) return;
            lastUi[0] = now;
            double elapsed = (now - last[0]) / 1000.0;
            last[0] = now;
            if (streamingReasonTitle != null && thinkEndMs == 0 && genStartMs > 0) {
                long tenth = (now - genStartMs) / 100;
                if (tenth != lastTimerTenth) {
                    lastTimerTenth = tenth;
                    streamingReasonTitle.setText("思考中 · " + fmtDur(now - genStartMs));
                }
            }
            boolean changed = false;
            synchronized (pendingReasoning) {
                int target = pendingReasoning.length();
                if (shownReasoning < target) {
                    int step = Math.max(1, (int) (Math.max(store.charsPerSec() * 2, 90) * elapsed));
                    shownReasoning = Math.min(target, shownReasoning + step);
                    if (streamingReasoning != null) {
                        streamingReasoning.setText(stripActionMarkers(
                                pendingReasoning.substring(0, shownReasoning), true));
                    }
                    changed = true;
                }
            }
            synchronized (pendingContent) {
                int target = pendingContent.length();
                if (shownContent < target) {
                    int step = Math.max(1, (int) (store.charsPerSec() * elapsed));
                    // 积压太多时加速追赶，避免流结束了还在慢慢打
                    if (target - shownContent > store.charsPerSec() * 2) step *= 4;
                    shownContent = Math.min(target, shownContent + step);
                    if (streamingBody != null) {
                        updateStreamingContent(
                                pendingContent.substring(0, shownContent));
                    }
                    changed = true;
                }
            }
            if (changed && nearBottom()) {
                int h = chatList.getHeight();
                if (h != lastScrollH) { lastScrollH = h; scrollToBottom(false); }
            }
            boolean drained;
            synchronized (pendingContent) {
                drained = shownContent >= pendingContent.length();
            }
            synchronized (pendingReasoning) {
                drained = drained && shownReasoning >= pendingReasoning.length();
            }
            if (streamDone && drained) finishGeneration(false);
        });
    }

    private void stopTypewriter() {
        if (typewriterStop != null) { typewriterStop.run(); typewriterStop = null; }
    }

    // ================================================================ AI 操作应用
    // 动作标记协议：服务器提示词约定模型在回复末尾输出 [[NH:动作=值]]，
    // 应用解析后隐藏标记并真执行；同类型只执行一次（后值覆盖），历史记录不重执行。
    private static final java.util.regex.Pattern ACTION_RE =
            java.util.regex.Pattern.compile("\\[\\[NH:([a-z]+)(?:=([^\\]]*))?\\]\\]");

    private static String stripActionMarkers(String text, boolean partialTail) {
        if (text == null) return "";
        if (!text.contains("[[")) {
            // 无标记快路径：流式每帧调用，避免正则全扫
            if (partialTail && text.endsWith("[")) return text.substring(0, text.length() - 1);
            return text;
        }
        String out = ACTION_RE.matcher(text).replaceAll("");
        if (partialTail) {
            out = out.replaceAll("\\[\\[NH:[^\\]]*$", "")
                    .replaceAll("\\[\\[N?H?:?$", "")
                    .replaceAll("\\[$", "");
        }
        return out;
    }

    private void executeActions(java.util.LinkedHashMap<String, String> actions) {
        for (java.util.Map.Entry<String, String> e : actions.entrySet()) {
            String value = e.getValue() == null ? "" : e.getValue().trim();
            try {
                switch (e.getKey()) {
                    case "think" -> {
                        int idx = Math.max(0, Math.min(4, Integer.parseInt(value)));
                        store.setThinkLevel(idx);
                        if (thinkLabel != null)
                            thinkLabel.setText("深度·" + AiClient.THINK_NAMES[idx]);
                        if (thinkBtn != null) pulse(thinkBtn);
                    }
                    case "speed" -> {
                        int idx = Math.max(0, Math.min(2, Integer.parseInt(value)));
                        store.setSpeedLevel(idx);
                        store.setCharsPerSec(AiClient.SPEED_CPS[idx]);
                        if (speedLabel != null) speedLabel.setText(speedButtonText());
                        if (speedBtn != null) pulse(speedBtn);
                    }
                    case "cps" -> {
                        int cps = Math.max(10, Math.min(120, Integer.parseInt(value)));
                        store.setCharsPerSec(cps);
                        if (speedLabel != null) speedLabel.setText(speedButtonText());
                        if (speedBtn != null) pulse(speedBtn);
                    }
                    case "search" -> {
                        boolean on = "on".equals(value) || "1".equals(value)
                                || "true".equals(value);
                        store.setWebSearch(on && !"adult".equals(store.modelChoice()));
                        refreshSearchButton();
                        if (searchBtn != null) pulse(searchBtn);
                    }
                    case "model" -> {
                        if ("adult".equals(value)) {
                            requestAdultModel(null);
                        } else {
                            String key = "deep".equals(value) ? "glm"
                                    : "fast".equals(value) ? "fast" : "deepseek";
                            applyModelChoice(key);
                        }
                    }
                    case "new" -> newConversation();
                    case "api" -> openApiPage();
                    case "checkin" -> new Thread(() -> {
                        ApiClient.Result r = ApiClient.checkin(store);
                        ui.post(() -> toast(r.ok
                                ? (r.data.optBoolean("alreadyChecked", false)
                                        ? "今天已经签到过了" : "签到成功，+120 次")
                                : (r.message.isEmpty() ? "签到失败，请重试" : r.message)));
                    }, "ai-checkin").start();
                    case "createkey" -> showCreateKeyDialog(value);
                    case "music" -> startMusic(value);
                    case "musicctl" -> musicControl(value);
                    case "control" -> startControlFromAction(value);
                    case "browser" -> {
                        if (value.isEmpty() || "1".equals(value)) openBrowserManual();
                        else startBrowserFromChat(value, false);
                    }
                    default -> { /* 未知动作忽略 */ }
                }
            } catch (Exception ignored) { /* 单个动作失败不影响其他 */ }
        }
    }

    /** AI 帮生成 Key：先弹人机验证，通过才调建 Key 接口；取消则不生成。 */
    private void showCreateKeyDialog(String nameRaw) {
        if (overlayLayer == null) return;
        String name = (nameRaw == null || nameRaw.trim().isEmpty()
                || "1".equals(nameRaw.trim())) ? "AI生成" : nameRaw.trim();
        if (name.length() > 40) name = name.substring(0, 40);
        final String keyName = name;
        Glass.GlassPanel panel = popupPanel(30);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(22), dp(20), dp(22), dp(18));
        col.addView(Ui.text(this, "生成 API Key", 18, Ui.INK, true));
        col.addView(Ui.spacer(this, 1, 8));
        TextView body = Ui.text(this,
                "请完成人机验证，通过后自动生成名为「" + keyName + "」的 API Key。"
                        + "取消则不会生成。", 14.5f, Ui.INK2, false);
        body.setLineSpacing(0, 1.5f);
        col.addView(body, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 14));
        TextView errorText = Ui.text(this, "", 13.5f, Ui.DANGER, true);
        errorText.setVisibility(View.GONE);
        final Overlay[] holder = new Overlay[1];
        final boolean[] finished = {false};
        final boolean[] creating = {false};
        final VerifyBox[] webHolder = new VerifyBox[1];
        VerifyBox web = createVerifyBox(token -> {
            if (finished[0] || creating[0]) return;
            creating[0] = true;
            errorText.setVisibility(View.GONE);
            new Thread(() -> {
                ApiClient.Result r = ApiClient.createKey(store, keyName, token);
                ui.post(() -> {
                    creating[0] = false;
                    if (finished[0]) return;
                    if (r.ok) {
                        finished[0] = true;
                        closeOverlay(holder[0]);
                        if (webHolder[0] != null) webHolder[0].destroy();
                        // 建好后 AI 直接在聊天里发密钥+调用地址+模型名
                        Store.Message km = new Store.Message("assistant");
                        km.content = "API Key 已生成（" + keyName + "），请复制保存，只显示这一次：\n\n"
                                + "密钥：" + r.data.optString("key", "") + "\n"
                                + "调用地址：https://your-server.example.com/v1\n"
                                + "模型名：nihao-standard（标准版）/ nihao-deep（深度版限免）/ nihao-fast（极速版）\n\n"
                                + "先在 API 调用页签到领额度，再把地址、密钥、模型名填进你的程序即可调用。";
                        current.messages.add(km);
                        current.ts = System.currentTimeMillis();
                        rebuildChat();
                        persistConversations();
                        scrollToBottom(true);
                    } else {
                        errorText.setText(r.message.isEmpty()
                                ? "生成失败，请重试" : r.message);
                        errorText.setVisibility(View.VISIBLE);
                        if (webHolder[0] != null) webHolder[0].reload();
                    }
                });
            }, "ai-createkey").start();
        }, () -> { /* 过期/加载失败：等刷新或取消 */ });
        webHolder[0] = web;
        Glass.GlassPanel verifyCard = new Glass.GlassPanel(this);
        verifyCard.style(22, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        verifyCard.addView(web.root, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        col.addView(verifyCard, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 10));
        col.addView(errorText, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 8));
        col.addView(glassActionButton("取消生成", Ui.GLASS_TINT, Ui.INK, () -> {
            if (finished[0]) return;
            finished[0] = true;
            closeOverlay(holder[0]);
            web.destroy();
            toast("已取消生成 API Key");
        }), Ui.lin(Ui.MATCH, Ui.WRAP));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER);
        lp.leftMargin = dp(26);
        lp.rightMargin = dp(26);
        holder[0] = showPopup(panel, lp, 0.5f, 0.5f, true);
    }

    /** 新 Key 展示卡：只显示这一次，可复制，不写入聊天记录。 */
    private void showKeyCardDialog(String plainKey, String name) {
        Glass.GlassPanel panel = popupPanel(30);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(22), dp(20), dp(22), dp(18));
        col.addView(Ui.text(this, "API Key 已生成", 18, Ui.INK, true));
        col.addView(Ui.spacer(this, 1, 8));
        TextView warn = Ui.text(this,
                "只显示这一次，马上复制保存；丢了只能删掉重建。", 13.5f, Ui.DANGER, true);
        col.addView(warn, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 12));
        col.addView(apiCodeCard("API Key · " + name, plainKey), Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 14));
        final Overlay[] holder = new Overlay[1];
        col.addView(glassActionButton("完成", Ui.GLASS_TINT_BLUE, Color.WHITE,
                () -> closeOverlay(holder[0])), Ui.lin(Ui.MATCH, Ui.WRAP));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER);
        lp.leftMargin = dp(26);
        lp.rightMargin = dp(26);
        holder[0] = showPopup(panel, lp, 0.5f, 0.5f, true);
    }



    // ================================================================ AI 播放音乐
    private View buildMusicCard() {
        musicCard = new Glass.GlassPanel(this);
        musicCard.style(26, 0x85FFFFFF, 44, 2.4f, 0.45f);
        musicCard.shadowDp = 8;
        musicCard.rim = 0.6f;
        musicCard.setVisibility(View.GONE);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(14), dp(10), dp(14), dp(8));
        LinearLayout row = Ui.row(this);
        musicCover = new android.widget.ImageView(this);
        musicCover.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        GradientDrawable coverBg = new GradientDrawable();
        coverBg.setColor(0xFFE8E2D6);
        coverBg.setCornerRadius(dp(12));
        musicCover.setBackground(coverBg);
        musicCover.setClipToOutline(true);
        row.addView(musicCover, Ui.lin(dp(48), dp(48)));
        row.addView(Ui.spacer(this, 10, 1));
        LinearLayout texts = Ui.column(this);
        musicTitle = Ui.text(this, "", 15, Ui.INK, true);
        musicTitle.setSingleLine(true);
        musicTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        musicArtist = Ui.text(this, "", 12.5f, Ui.INK2, false);
        musicArtist.setSingleLine(true);
        musicArtist.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(musicTitle, Ui.lin(Ui.MATCH, Ui.WRAP));
        texts.addView(Ui.spacer(this, 1, 3));
        texts.addView(musicArtist, Ui.lin(Ui.MATCH, Ui.WRAP));
        row.addView(texts, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        musicPlayBtn = musicBtn("▶", v -> MusicService.toggle(this));
        row.addView(musicPlayBtn, Ui.lin(dp(44), dp(44)));
        row.addView(musicBtn("⏭", v -> MusicService.next(this)), Ui.lin(dp(44), dp(44)));
        row.addView(musicBtn("✕", v -> MusicService.stopAll(this)), Ui.lin(dp(40), dp(44)));
        col.addView(row, Ui.lin(Ui.MATCH, Ui.WRAP));
        LinearLayout seekRow = Ui.row(this);
        musicSeek = new android.widget.SeekBar(this);
        musicSeek.setMax(1000);
        musicSeek.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar bar, int prog, boolean fromUser) {
                if (fromUser) {
                    int dur = MusicService.durationMs();
                    musicTime.setText(fmtClock(dur * prog / 1000) + " / " + fmtClock(dur));
                }
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar bar) { musicSeeking = true; }
            @Override public void onStopTrackingTouch(android.widget.SeekBar bar) {
                musicSeeking = false;
                int dur = MusicService.durationMs();
                if (dur > 0) MusicService.seekTo(dur * bar.getProgress() / 1000);
            }
        });
        seekRow.addView(musicSeek, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        musicTime = Ui.text(this, "0:00 / 0:00", 11.5f, Ui.INK3, false);
        seekRow.addView(musicTime);
        col.addView(seekRow, Ui.lin(Ui.MATCH, Ui.WRAP));
        musicCard.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(dp(12), dp(2), dp(12), dp(2));
        wrap.addView(musicCard, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM));
        MusicService.setListener(() -> refreshMusicCard(true));
        return wrap;
    }

    private TextView musicBtn(String label, View.OnClickListener click) {
        TextView b = Ui.text(this, label, 17, Ui.INK, true);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setFocusable(true);
        b.setElevation(dp(4));
        b.setOnClickListener(click);
        return b;
    }

    private static String fmtClock(int ms) {
        int sec = Math.max(0, ms / 1000);
        return (sec / 60) + ":" + String.format(Locale.US, "%02d", sec % 60);
    }

    private void refreshMusicCard(boolean fromListener) {
        if (musicCard == null) return;
        JSONObject song = MusicService.current();
        if (musicSearching && (song == null || !MusicService.hasQueue())) return;
        if (song == null || !MusicService.hasQueue()) {
            if (musicCard.getVisibility() != View.GONE) {
                musicCard.setVisibility(View.GONE);
                ui.removeCallbacks(musicTicker);
                Glass.requestCapture(chatList);
            }
            return;
        }
        boolean wasGone = musicCard.getVisibility() != View.VISIBLE;
        musicCard.setVisibility(View.VISIBLE);
        musicTitle.setText(song.optString("title", "未知歌曲"));
        String artist = song.optString("artist", "");
        String src = song.optString("source", "");
        musicArtist.setText(MusicService.isLoading() ? "正在加载…"
                : artist + (src.isEmpty() ? "" : " · " + src));
        musicPlayBtn.setText(MusicService.isLoading() ? "…" : MusicService.isPlaying() ? "❚❚" : "▶");
        android.graphics.Bitmap cover = MusicService.cover();
        if (cover != null) musicCover.setImageBitmap(cover);
        else musicCover.setImageDrawable(null);
        int dur = MusicService.durationMs();
        int pos = MusicService.positionMs();
        if (!musicSeeking) {
            musicSeek.setProgress(dur > 0 ? (int) (pos * 1000L / dur) : 0);
            musicTime.setText(fmtClock(pos) + " / " + fmtClock(dur));
        }
        if (wasGone) {
            ui.removeCallbacks(musicTicker);
            ui.postDelayed(musicTicker, 500);
            Glass.requestCapture(chatList);
            scrollToBottom(true);
        }
        if (fromListener && !MusicService.lastError().isEmpty()
                && MusicService.isPlaying()) {
            // 切歌提示只在真正开始播下一首时弱提示，避免刷屏
        }
    }

    private void startMusic(String queryRaw) {
        String query = (queryRaw == null || queryRaw.trim().isEmpty()
                || "1".equals(queryRaw.trim())) ? "热门歌曲" : queryRaw.trim();
        // 安卓13+ 通知权限（通知栏控制需要）
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 77); }
            catch (Exception ignored) {}
        }
        toast("正在为你找歌：" + query);
        // 立即弹出卡片显示加载状态，不让用户干等
        musicSearching = true;
        if (musicCard != null) {
            musicCard.setVisibility(View.VISIBLE);
            musicCard.bringToFront();
            musicTitle.setText(query);
            musicArtist.setText("正在找歌…");
            musicPlayBtn.setText("…");
            musicSeek.setProgress(0);
            musicTime.setText("0:00 / 0:00");
        }
        new Thread(() -> {
            ApiClient.Result r = ApiClient.musicSearch(store, query);
            ui.post(() -> {
                musicSearching = false;
                JSONArray songs = r.ok ? r.data.optJSONArray("songs") : null;
                if (songs != null && songs.length() > 0) {
                    MusicService.playList(this, songs);
                    JSONObject first = songs.optJSONObject(0);
                    toast("正在播放：" + (first == null ? query
                            : first.optString("title", query)));
                } else {
                    if (musicCard != null && !MusicService.hasQueue())
                        musicCard.setVisibility(View.GONE);
                    String msg = r.ok ? r.data.optString("message", "")
                            : r.message;
                    toast(msg.isEmpty() ? "没找到能播放的版本，换个歌名试试" : msg);
                }
            });
        }, "ai-music-search").start();
    }

    private void musicControl(String value) {
        switch (value) {
            case "pause" -> { if (MusicService.isPlaying()) MusicService.toggle(this); }
            case "resume" -> { if (!MusicService.isPlaying()) MusicService.toggle(this); }
            case "next" -> MusicService.next(this);
            case "stop" -> MusicService.stopAll(this);
            default -> { }
        }
    }


    // ================================================================ AI 本地浏览器
    private boolean isBrowserTask(String text) {
        if (text.contains("?") || text.contains("？")) return false;
        if (text.contains("是什么") || text.contains("怎么用")) return false;
        if (text.contains("浏览器")) return true;
        if (text.contains("http://") || text.contains("https://")) return true;
        boolean site = text.contains("网站") || text.contains("网页") || text.contains("网址");
        boolean verb = text.startsWith("打开") || text.startsWith("帮我打开")
                || text.startsWith("帮我查") || text.startsWith("访问")
                || text.startsWith("去") || text.contains("帮我去");
        return site && verb;
    }

    private void openBrowserManual() {
        Browser.open(this, store, overlayLayer, topInset, bottomInset, null, null);
    }

    private void startBrowserFromChat(String task, boolean addUserMsg) {
        if (addUserMsg) {
            if (current.messages.isEmpty()) {
                chatList.removeAllViews();
                current.title = task.length() > 22 ? task.substring(0, 22) + "…" : task;
            }
            Store.Message userMsg = new Store.Message("user");
            userMsg.content = task;
            current.messages.add(userMsg);
            current.ts = System.currentTimeMillis();
            chatList.addView(buildMessageView(userMsg), Ui.lin(Ui.MATCH, Ui.WRAP));
        }
        Store.Message aiMsg = new Store.Message("assistant");
        aiMsg.content = "好的，我在浏览器里帮你：" + task
                + "\n顶部状态条看进度，可随时点「停止」；登录、支付、删除、发送等敏感操作会先让你确认，密码需要你手动输入。";
        current.messages.add(aiMsg);
        rebuildChat();
        persistConversations();
        Browser.open(this, store, overlayLayer, topInset, bottomInset, task, summary -> {
            Store.Message done = new Store.Message("assistant");
            done.content = summary;
            current.messages.add(done);
            current.ts = System.currentTimeMillis();
            rebuildChat();
            persistConversations();
            scrollToBottom(true);
        });
    }

    // ================================================================ AI 操控手机
    private boolean isControlTask(String text) {
        if (text.contains("?") || text.contains("？")) return false;
        return text.contains("操控手机") || text.contains("操作我的手机")
                || text.contains("帮我操作") || text.startsWith("帮我打开")
                || text.startsWith("帮我点") || text.contains("帮我在手机上")
                || (text.startsWith("打开") && (text.contains("发消息")
                        || text.contains("搜索") || text.contains("播放")
                        || text.contains("发给")));
    }

    /** AI 动作标记触发操控（用户消息已在聊天里，不重复添加）。 */
    private void startControlFromAction(String task) {
        startControlFromChat(task == null || task.trim().isEmpty() ? "操控手机" : task.trim(), false);
    }

    private void startControlFromChat(String task, boolean addUserMsg) {
        if (addUserMsg && current.messages.isEmpty()) {
            chatList.removeAllViews();
            current.title = task.length() > 22 ? task.substring(0, 22) + "…" : task;
        }
        if (addUserMsg) {
            Store.Message userMsg = new Store.Message("user");
            userMsg.content = task;
            current.messages.add(userMsg);
            current.ts = System.currentTimeMillis();
            chatList.addView(buildMessageView(userMsg), Ui.lin(Ui.MATCH, Ui.WRAP));
        }
        if (!Control.accessibilityOn() || !Control.overlayOn(this)) {
            Store.Message aiMsg = new Store.Message("assistant");
            aiMsg.content = "要操控手机，先开两个权限：无障碍服务（读屏、点按、输入）和悬浮窗（显示进度、随时停止）。点下面按钮去开，开完再发一次指令。";
            current.messages.add(aiMsg);
            rebuildChat();
            persistConversations();
            openControlDialog(task);
            return;
        }
        Store.Message aiMsg = new Store.Message("assistant");
        aiMsg.content = "好的，我来操控手机：" + task + "\n执行过程看顶部悬浮窗，可随时点「停止」；支付、删除、发送等敏感操作会先让你确认。";
        current.messages.add(aiMsg);
        rebuildChat();
        persistConversations();
        Control.start(this, store, task, summary -> {
            Store.Message done = new Store.Message("assistant");
            done.content = summary;
            current.messages.add(done);
            current.ts = System.currentTimeMillis();
            rebuildChat();
            persistConversations();
            scrollToBottom(true);
        });
    }

    private void openControlDialog(String presetTask) {
        Glass.GlassPanel panel = popupPanel(30);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(22), dp(20), dp(22), dp(18));
        col.addView(Ui.text(this, "操控手机", 18, Ui.INK, true));
        col.addView(Ui.spacer(this, 1, 8));
        TextView desc = Ui.text(this,
                "AI 按你的指令打开应用、点按、滑动、输入文字。需要两个权限：\n"
                        + "· 无障碍服务：" + (Control.accessibilityOn() ? "已开启 ✓" : "未开启")
                        + "\n· 悬浮窗：" + (Control.overlayOn(this) ? "已开启 ✓" : "未开启")
                        + "\n执行时顶部悬浮窗显示进度，可随时停止；支付、删除、发送等敏感操作会先让你确认。",
                14.5f, Ui.INK2, false);
        desc.setLineSpacing(0, 1.5f);
        col.addView(desc, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 14));
        final Overlay[] holder = new Overlay[1];
        if (!Control.accessibilityOn()) {
            col.addView(glassActionButton("去开无障碍服务（找「妳好AI 操控」）",
                    Ui.GLASS_TINT_BLUE, Color.WHITE,
                    () -> Control.openAccessibilitySettings(this)), Ui.lin(Ui.MATCH, Ui.WRAP));
            col.addView(Ui.spacer(this, 1, 10));
        }
        if (!Control.overlayOn(this)) {
            col.addView(glassActionButton("去开悬浮窗权限", Ui.GLASS_TINT, Ui.INK,
                    () -> Control.openOverlaySettings(this)), Ui.lin(Ui.MATCH, Ui.WRAP));
            col.addView(Ui.spacer(this, 1, 10));
        }
        EditText taskInput = new EditText(this);
        taskInput.setHint("想让 AI 做什么？如：打开微信给张三发消息说你好");
        if (presetTask != null) taskInput.setText(presetTask);
        taskInput.setTextSize(15f);
        taskInput.setTextColor(Ui.INK);
        taskInput.setHintTextColor(Ui.INK2);
        taskInput.setBackground(null);
        taskInput.setPadding(dp(16), dp(14), dp(16), dp(14));
        Glass.GlassPanel taskCard = new Glass.GlassPanel(this);
        taskCard.style(22, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        taskCard.addView(taskInput, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        col.addView(taskCard, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 12));
        col.addView(glassActionButton("开始操控", Ui.GLASS_TINT_BLUE, Color.WHITE, () -> {
            String task = taskInput.getText().toString().trim();
            if (task.isEmpty()) { toast("先写要做什么"); return; }
            if (!Control.accessibilityOn() || !Control.overlayOn(this)) {
                toast("先开无障碍和悬浮窗两个权限");
                return;
            }
            closeOverlay(holder[0]);
            startControlFromChat(task, true);
        }), Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 8));
        col.addView(glassActionButton("取消", Ui.GLASS_TINT, Ui.INK,
                () -> closeOverlay(holder[0])), Ui.lin(Ui.MATCH, Ui.WRAP));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER);
        lp.leftMargin = dp(26);
        lp.rightMargin = dp(26);
        holder[0] = showPopup(panel, lp, 0.5f, 0.5f, true);
    }

    private void finishGeneration(boolean stoppedByUser) {
        if (!generating) return;
        generating = false;
        stopTypewriter();
        synchronized (pendingContent) {
            streamingMsg.content = pendingContent.toString();
            if (stoppedByUser && streamingMsg.content.isEmpty()) {
                streamingMsg.content = "（已停止生成）";
            } else if (stoppedByUser) {
                streamingMsg.content += "\n\n（已停止生成）";
            }
        }
        synchronized (pendingReasoning) {
            streamingMsg.reasoning = stripActionMarkers(pendingReasoning.toString(), false);
        }
        java.util.LinkedHashMap<String, String> actions = new java.util.LinkedHashMap<>();
        if (!stoppedByUser) {
            java.util.regex.Matcher am = ACTION_RE.matcher(streamingMsg.content);
            while (am.find()) actions.put(am.group(1),
                    am.group(2) == null ? "" : am.group(2).trim());
        }
        streamingMsg.content = stripActionMarkers(streamingMsg.content, false).trim();
        if (streamingMsg.content.isEmpty() && !actions.isEmpty())
            streamingMsg.content = "好的，已按你说的调整。";
        long endMs = streamEndMs > 0 ? streamEndMs : System.currentTimeMillis();
        streamingMsg.totalMs = Math.max(0, endMs - genStartMs);
        boolean hasReason = streamingMsg.reasoning != null
                && !streamingMsg.reasoning.trim().isEmpty();
        long thinkEnd = thinkEndMs > 0 ? Math.min(thinkEndMs, endMs) : endMs;
        streamingMsg.thinkMs = hasReason ? Math.max(0, thinkEnd - genStartMs) : 0;
        if (streamingReasonTitle != null && streamingMsg.thinkMs > 0) {
            streamingReasonTitle.setText("已深度思考 · 用时 " + fmtDur(streamingMsg.thinkMs));
        }
        if (streamingReasoning != null) streamingReasoning.setVisibility(View.GONE);
        // 重建这一条以带上来源列表与最终排版
        rebuildChat();
        persistConversations();
        refreshSendButton();
        if (!pendingRelogin && !actions.isEmpty())
            ui.postDelayed(() -> executeActions(actions), 350);
        if (pendingRelogin) {
            pendingRelogin = false;
            store.clearAccount();
            conversations = new ArrayList<>();
            current = null;
            buildLoginPage();
            checkUpdateOnLogin();
            toast("登录已过期，请重新登录");
        }
    }

    private void persistConversations() {
        if (!conversations.contains(current)) conversations.add(0, current);
        conversations.sort((a, b) -> Long.compare(b.ts, a.ts));
        store.setLastConversationId(current.id);
        // JSON 序列化+落盘挪后台线程，主线程不卡；深拷贝快照防并发改
        final List<Store.Conversation> snapshot = new ArrayList<>();
        for (Store.Conversation c : conversations) {
            Store.Conversation cp = new Store.Conversation();
            cp.id = c.id; cp.title = c.title; cp.ts = c.ts;
            for (Store.Message m : c.messages) {
                Store.Message mm = new Store.Message(m.role);
                mm.content = m.content; mm.reasoning = m.reasoning; mm.sources = m.sources;
                mm.errorCode = m.errorCode; mm.thinkMs = m.thinkMs; mm.totalMs = m.totalMs; mm.ts = m.ts;
                cp.messages.add(mm);
            }
            snapshot.add(cp);
        }
        new Thread(() -> store.saveConversations(snapshot), "persist").start();
    }

    private void newConversation() {
        if (generating) { ai.cancel(); finishGeneration(true); }
        current = new Store.Conversation();
        conversations.add(0, current);
        rebuildChat();
        input.requestFocus();
    }

    // ================================================================ 弹出层
    /**
     * 通用液态玻璃弹出：遮罩变暗 + 面板从锚点物化展开
     * （materialize 缩放折射/模糊/染色 + 弹簧过冲 + 轻微拉伸），关闭反向收回。
     */
    private Overlay showPopup(Glass.GlassPanel panel, FrameLayout.LayoutParams lp,
                              float pivotXRatio, float pivotYRatio, boolean dim) {
        FrameLayout overlayRoot = new FrameLayout(this);
        View scrim = new View(this);
        scrim.setBackgroundColor(0x2E14181E);
        scrim.setAlpha(0f);
        overlayRoot.addView(scrim, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        overlayRoot.addView(panel, lp);
        overlayLayer.addView(overlayRoot, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));

        Overlay overlay = new Overlay();
        overlay.rootView = overlayRoot;
        final boolean[] closing = {false};
        final float targetRadius = panel.radiusDp;
        overlay.closer = () -> {
            if (closing[0]) return;
            closing[0] = true;
            overlays.remove(overlay);
            Glass.animate(1, 0, 340, 30, x -> {
                float t = (float) Math.max(0, Math.min(1, x));
                panel.setMaterialize(t);
                float sc = 0.68f + 0.32f * t;
                panel.setScaleX(sc);
                panel.setScaleY(0.60f + 0.40f * t);
                panel.radiusDp = targetRadius + (1 - t) * 26f;
                panel.invalidate();
                setContentBlur(panel, (1 - t) * 14f, 0.25f + 0.75f * t);
                scrim.setAlpha(t);
            }, () -> { setContentBlur(panel, 0, 1f); overlayLayer.removeView(overlayRoot); });
            Glass.requestCapture(root);
        };
        overlays.add(overlay);
        scrim.setOnClickListener(v -> overlay.closer.run());

        panel.setMaterialize(0f);
        panel.post(() -> {
            panel.setPivotX(panel.getWidth() * pivotXRatio);
            panel.setPivotY(panel.getHeight() * pivotYRatio);
        });
        Glass.requestCapture(root);
        setContentBlur(panel, 14f, 0.25f);
        staggerIn(panel);
        Glass.animate(0, 1, 280, 17, x -> {
            float t = (float) Math.max(0, Math.min(1.15, x));
            float tc = Math.min(1f, t);
            panel.setMaterialize(tc);
            panel.setScaleX(0.68f + 0.32f * t);
            panel.setScaleY(0.60f + 0.40f * t + (t > 1 ? (t - 1) * 0.30f : 0));
            panel.radiusDp = targetRadius + (1 - tc) * 26f;
            panel.invalidate();
            setContentBlur(panel, (1 - tc) * 14f, 0.25f + 0.75f * tc);
            if (dim) scrim.setAlpha(tc);
        }, () -> {
            panel.setScaleX(1f);
            panel.setScaleY(1f);
            panel.radiusDp = targetRadius;
            panel.setMaterialize(1f);
            setContentBlur(panel, 0, 1f);
        });
        return overlay;
    }

    /** 内容模糊+透明度（物化感）：RenderEffect 模糊子内容，失败静默。 */
    private void setContentBlur(Glass.GlassPanel panel, float blurDp, float alpha) {
        try {
            for (int i = 0; i < panel.getChildCount(); i++) {
                View child = panel.getChildAt(i);
                child.setAlpha(alpha);
                if (blurDp > 0.6f) {
                    float r = dp(blurDp);
                    child.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(
                            r, r, android.graphics.Shader.TileMode.CLAMP));
                } else {
                    child.setRenderEffect(null);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 菜单项逐个淡入上移。 */
    private void staggerIn(Glass.GlassPanel panel) {
        try {
            if (panel.getChildCount() == 0) return;
            View first = panel.getChildAt(0);
            if (!(first instanceof ViewGroup)) return;
            ViewGroup col = (ViewGroup) first;
            for (int i = 0; i < col.getChildCount(); i++) {
                View item = col.getChildAt(i);
                item.setTranslationY(dp(12));
                final int delay = 45 * i;
                item.postDelayed(() -> item.animate().translationY(0f).setDuration(260).start(), delay);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * goo 液态融合弹出（参照 FlClash）：面板视图顶部留融合区，
     * shader 里菜单圆角矩形与锚点按钮圆 smooth-min 融合；
     * 动画驱动面板 rect 从按钮尺寸展开到目标，关闭反向融回按钮。
     * gooCxDp/gooCyDp：按钮中心在面板内的坐标；rectTopDp：菜单本体起始 y。
     */
    private Overlay showGooPopup(Glass.GlassPanel panel, FrameLayout.LayoutParams lp,
                                 float gooCxDp, float gooCyDp, float gooRDp, float rectTopDp) {
        FrameLayout overlayRoot = new FrameLayout(this);
        View scrim = new View(this);
        scrim.setBackgroundColor(0x1E14181E);
        scrim.setAlpha(0f);
        overlayRoot.addView(scrim, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        overlayRoot.addView(panel, lp);
        overlayLayer.addView(overlayRoot, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));

        Overlay overlay = new Overlay();
        overlay.rootView = overlayRoot;
        final boolean[] closing = {false};
        final float targetRadius = panel.radiusDp;
        final float[] progress = {0f};

        java.util.function.DoubleConsumer apply = x -> {
            float t = (float) Math.max(0, Math.min(1.12, x));
            float tc = Math.min(1f, t);
            progress[0] = tc;
            int w = panel.getWidth(), h = panel.getHeight();
            if (w > 0 && h > 0) {
                float cx = dp(gooCxDp), cy = dp(gooCyDp), r = dp(gooRDp);
                float tx = 0, ty = dp(rectTopDp), tw = w, th = h - ty;
                float e = tc * tc * (3 - 2 * tc); // smoothstep 展开
                float rw = (r * 2) + (tw - r * 2) * e;
                float rh = (r * 2) + (th - r * 2) * e;
                float rcx = cx + (tx + tw / 2 - cx) * e;
                float rcy = cy + (ty + th / 2 - cy) * e;
                panel.rectX = rcx - rw / 2;
                panel.rectY = rcy - rh / 2;
                panel.rectW = rw;
                panel.rectH = rh;
                panel.gooCx = cx;
                panel.gooCy = cy;
                panel.gooR = r;
                // 融合颈部半径：中段最强，两端收小
                panel.gooK = dp(34) * (float) Math.sin(Math.PI * Math.min(1, Math.max(0.06, tc))) + dp(4);
                panel.radiusDp = r / getResources().getDisplayMetrics().density
                        + (targetRadius - r / getResources().getDisplayMetrics().density) * e;
            }
            panel.setMaterialize(0.25f + 0.75f * tc);
            float contentT = Math.max(0, Math.min(1, (tc - 0.35f) / 0.65f));
            setContentBlur(panel, (1 - contentT) * 16f, contentT);
            scrim.setAlpha(tc);
            panel.invalidate();
        };

        overlay.closer = () -> {
            if (closing[0]) return;
            closing[0] = true;
            overlays.remove(overlay);
            Glass.animate(progress[0], 0, 300, 26, apply, () -> {
                setContentBlur(panel, 0, 1f);
                overlayLayer.removeView(overlayRoot);
            });
            Glass.requestCapture(root);
        };
        overlays.add(overlay);
        scrim.setOnClickListener(v -> overlay.closer.run());
        panel.setMaterialize(0.25f);
        setContentBlur(panel, 16f, 0f);
        Glass.requestCapture(root);
        panel.post(() -> {
            apply.accept(0.0);
            staggerIn(panel);
            Glass.animate(0, 1, 260, 17, apply, () -> {
                apply.accept(1.0);
                panel.gooK = 0; // 成形后与按钮分离
                panel.setMaterialize(1f);
                setContentBlur(panel, 0, 1f);
                panel.invalidate();
            });
        });
        return overlay;
    }

    private void closeTopOverlay() {
        if (!overlays.isEmpty()) overlays.get(overlays.size() - 1).closer.run();
    }

    private void closeOverlay(Overlay o) {
        if (o != null) o.closer.run();
    }

    /** 全屏页面（非弹窗）：不透明底 + 右滑入，系统返回/页面返回按钮关闭。 */
    private Overlay showFullPage(View page) {
        FrameLayout pageRoot = new FrameLayout(this);
        pageRoot.setBackgroundColor(Ui.BG);
        pageRoot.addView(new Ui.BackgroundView(this), Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        pageRoot.addView(page, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        overlayLayer.addView(pageRoot, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        Overlay overlay = new Overlay();
        overlay.rootView = pageRoot;
        final boolean[] closing = {false};
        overlay.closer = () -> {
            if (closing[0]) return;
            closing[0] = true;
            overlays.remove(overlay);
            pageRoot.animate().translationX(pageRoot.getWidth()).setDuration(260)
                    .withEndAction(() -> overlayLayer.removeView(pageRoot)).start();
            Glass.requestCapture(root);
        };
        overlays.add(overlay);
        pageRoot.post(() -> {
            pageRoot.setTranslationX(pageRoot.getWidth());
            pageRoot.animate().translationX(0).setDuration(300).start();
        });
        return overlay;
    }

    private Glass.GlassPanel popupPanel(float radiusDp) {
        Glass.GlassPanel p = new Glass.GlassPanel(this);
        p.style(radiusDp, 0x8CFFFFFF, 54, 3f, 0.6f);
        p.shadowDp = 14;
        p.rim = 0.7f;
        return p;
    }

    private View menuRow(String icon, String label, int color) {
        LinearLayout row = Ui.row(this);
        row.setPadding(dp(16), dp(13), dp(18), dp(13));
        Ui.IconView iv = new Ui.IconView(this, icon);
        iv.color(color);
        row.addView(iv, Ui.lin(dp(21), dp(21)));
        row.addView(Ui.spacer(this, 12, 1));
        row.addView(Ui.text(this, label, 15.5f, color, false));
        row.setBackground(pressableBg());
        return row;
    }

    private GradientDrawable pressableBg() {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(20));
        d.setColor(0x00000000);
        return d;
    }

    // ------------------------------------------------------------ ⋯ 菜单
    private void openTopMenu() {
        Glass.GlassPanel panel = popupPanel(28);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(6), dp(62), dp(6), dp(6));
        String[][] items = {
                {"chatPlus", "开启新对话"},
                {"megaphone", "公告"},
                {"bug", "Bug 反馈"},
                {"gauge", "诊断"},
                {"gear", "设置"},
                {"globe", "API 调用"},
                {"logout", "退出登录"}};
        final Overlay[] holder = new Overlay[1];
        for (String[] item : items) {
            View row = menuRow(item[0], item[1], Ui.INK);
            row.setOnClickListener(v -> {
                closeOverlay(holder[0]);
                switch (item[1]) {
                    case "开启新对话" -> newConversation();
                    case "公告" -> showAnnouncementManual();
                    case "Bug 反馈" -> openBugFeedback();
                    case "诊断" -> openDiagnostics();
                    case "设置" -> openSettings();
                    case "API 调用" -> openApiPage();
                    case "退出登录" -> confirmDialog("退出登录？",
                            "当前账号：" + store.username() + "\n退出后需要重新登录才能继续使用。",
                            "退出", () -> doLogout());
                }
            });
            col.addView(row, Ui.lin(dp(208), Ui.WRAP));
        }
        panel.addView(col, Ui.frame(Ui.WRAP, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.WRAP, Ui.WRAP, Gravity.TOP | Gravity.END);
        lp.topMargin = topInset + dp(8);
        lp.rightMargin = dp(14);
        // 面板宽 220dp，⋯ 按钮中心距面板右缘 37dp、距顶 25dp
        holder[0] = showGooPopup(panel, lp, 220 - 37, 25, 23, 56);
    }

    // ------------------------------------------------------------ 模型切换（goo 弹出）
    private void openModelMenu(View anchor) {
        Glass.GlassPanel panel = popupPanel(28);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(8), dp(62), dp(8), dp(8));
        String[] names = {"妳好AI 标准版", "妳好AI 深度版（限免）", "妳好AI 极速版", "妳好AI 成人版 18+"};
        String[] descs = {"均衡准确，日常聊天", "思考更深，复杂问题", "直给答案，最快响应", "仅限成年人，首次需确认年龄"};
        String[] keys = {"deepseek", "glm", "fast", "adult"};
        int initial = "glm".equals(store.modelChoice()) ? 1
                : "fast".equals(store.modelChoice()) ? 2
                : "adult".equals(store.modelChoice()) ? 3 : 0;
        final Overlay[] holder = new Overlay[1];
        final boolean[] agePromptShown = {false};
        LensSelector sel = buildLensSelector(4, 56, initial, index -> {
            if (index == 3 && !store.adultConfirmed()) {
                // 未确认不进成人版；确认后才真正切换，取消则关菜单回到原模型
                if (!agePromptShown[0]) {
                    agePromptShown[0] = true;
                    requestAdultModel(() -> closeOverlay(holder[0]),
                            () -> closeOverlay(holder[0]));
                }
                return;
            }
            applyModelChoice(keys[index]);
        }, (i, selector) -> {
            LinearLayout row = Ui.row(this);
            row.setPadding(dp(16), 0, dp(14), 0);
            LinearLayout texts = Ui.column(this);
            texts.addView(Ui.text(this, names[i], 15.5f, Ui.INK, true));
            texts.addView(Ui.text(this, descs[i], 12.5f, Ui.INK2, false));
            row.addView(texts, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
            TextView check = Ui.text(this, "✓", 16, Ui.ACCENT_DARK, true);
            check.setVisibility(i == initial ? View.VISIBLE : View.INVISIBLE);
            selector.checks.add(check);
            row.addView(check, Ui.lin(dp(20), Ui.WRAP));
            return row;
        });
        col.addView(sel.container, Ui.lin(dp(224), Ui.WRAP));
        panel.addView(col, Ui.frame(Ui.WRAP, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.WRAP, Ui.WRAP, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = topInset + dp(8);
        holder[0] = showGooPopup(panel, lp, 120, 24, 22, 56);
        // 点选后稍等透镜滑到位再收回
        sel.container.setOnTouchListener(null);
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            View row = ((ViewGroup) sel.container.getChildAt(1)).getChildAt(i);
            row.setOnClickListener(v -> {
                @SuppressWarnings("unchecked")
                java.util.function.IntConsumer select =
                        (java.util.function.IntConsumer) sel.container.getTag();
                if (select != null) select.accept(idx);
                // 成人版未确认时等年龄确认结果，不提前收菜单
                if (!(idx == 3 && !store.adultConfirmed())) {
                    panel.postDelayed(() -> closeOverlay(holder[0]), 240);
                }
            });
        }
    }

    // ------------------------------------------------------------ 侧边栏
    private class EdgeOpenTouch implements View.OnTouchListener {
        private float downX;
        private boolean dragging;
        @Override public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> { downX = e.getRawX(); dragging = false; return true; }
                case MotionEvent.ACTION_MOVE -> {
                    if (e.getRawX() - downX > dp(24) && !dragging) {
                        dragging = true;
                        openSidebar();
                    }
                    return true;
                }
                default -> { return true; }
            }
        }
    }

    private void openSidebar() {
        FrameLayout overlayRoot = new FrameLayout(this);
        View scrim = new View(this);
        scrim.setBackgroundColor(0x2E14181E);
        scrim.setAlpha(0f);
        overlayRoot.addView(scrim, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));

        int panelWidth = Math.min(dp(320), (int) (getResources().getDisplayMetrics().widthPixels * 0.78f));
        Glass.GlassPanel panel = popupPanel(36);
        panel.refractionDp = 60;
        panel.frostDp = 11f;
        panel.haze = 0.85f;
        panel.addView(buildSidebarContent(() -> closeSidebar(overlayRoot, panel, scrim)),
                Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(panelWidth, Ui.MATCH, Gravity.START | Gravity.TOP);
        lp.leftMargin = dp(10);
        lp.topMargin = topInset + dp(10);
        lp.bottomMargin = bottomInset + dp(10);
        overlayRoot.addView(panel, lp);
        overlayLayer.addView(overlayRoot, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));

        Overlay overlay = new Overlay();
        overlay.rootView = overlayRoot;
        final boolean[] closing = {false};
        overlay.closer = () -> {
            if (closing[0]) return;
            closing[0] = true;
            overlays.remove(overlay);
            animateSidebar(panel, scrim, false, () -> overlayLayer.removeView(overlayRoot));
        };
        overlays.add(overlay);
        panel.setTag(overlay);

        // 背后内容轻微缩放，玻璃面板弹簧滑入带过冲，边缘折射随速度拉伸
        contentRoot.animate().scaleX(0.965f).scaleY(0.965f).setDuration(320).start();
        panel.setTranslationX(-panelWidth - dp(30));
        panel.setMaterialize(0.35f);
        Glass.requestCapture(root);
        final double[] lastX = {-panelWidth};
        Glass.animate(-panelWidth - dp(30), 0, 300, 21, x -> {
            panel.setTranslationX((float) x);
            double vel = x - lastX[0];
            lastX[0] = x;
            float stretch = (float) Math.min(0.045, Math.abs(vel) / dp(900));
            panel.setScaleX(1f + stretch);
            panel.setMaterialize(Math.min(1f, 0.35f + 0.65f * (1f - Math.abs((float) x) / panelWidth)));
            scrim.setAlpha(Math.min(1f, 1f - Math.abs((float) x) / panelWidth));
        }, () -> {
            panel.setScaleX(1f);
            panel.setMaterialize(1f);
            scrim.setAlpha(1f);
        });

        // 拖动跟手关闭：遮罩横拖 + 面板右边缘把手
        View.OnTouchListener dragClose = new View.OnTouchListener() {
            private float downX, startTx;
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        downX = e.getRawX();
                        startTx = panel.getTranslationX();
                        return true;
                    }
                    case MotionEvent.ACTION_MOVE -> {
                        float dx = e.getRawX() - downX;
                        float tx = Math.min(0, startTx + Math.min(0, dx));
                        panel.setTranslationX(tx);
                        scrim.setAlpha(Math.max(0f, 1f + tx / panelWidth));
                        return true;
                    }
                    case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (panel.getTranslationX() < -panelWidth * 0.32f) {
                            overlay.closer.run();
                        } else {
                            Glass.animate(panel.getTranslationX(), 0, 320, 22, x -> {
                                panel.setTranslationX((float) x);
                                scrim.setAlpha(Math.max(0f, 1f + (float) x / panelWidth));
                            }, null);
                        }
                        return true;
                    }
                }
                return false;
            }
        };
        scrim.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_UP
                    && Math.abs(panel.getTranslationX()) < dp(4)) {
                overlay.closer.run();
                return true;
            }
            return dragClose.onTouch(v, e);
        });
        View handle = new View(this);
        handle.setOnTouchListener(dragClose);
        FrameLayout.LayoutParams hlp = Ui.frame(dp(30), Ui.MATCH, Gravity.END);
        panel.addView(handle, hlp);
    }

    private void animateSidebar(Glass.GlassPanel panel, View scrim, boolean open, Runnable done) {
        contentRoot.animate().scaleX(1f).scaleY(1f).setDuration(300).start();
        float width = panel.getWidth() + dp(40);
        Glass.animate(panel.getTranslationX(), -width, 330, 30, x -> {
            panel.setTranslationX((float) x);
            panel.setMaterialize(Math.max(0.2f, 1f - Math.abs((float) x) / width * 0.8f));
            scrim.setAlpha(Math.max(0f, 1f - Math.abs((float) x) / width));
        }, () -> {
            if (done != null) done.run();
            Glass.requestCapture(root);
        });
    }

    private void closeSidebar(View overlayRoot, Glass.GlassPanel panel, View scrim) {
        Object tag = panel.getTag();
        if (tag instanceof Overlay) ((Overlay) tag).closer.run();
    }

    private View buildSidebarContent(Runnable close) {
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(16), dp(18), dp(16), dp(14));

        TextView title = Ui.text(this, "妳好AI", 22, Ui.INK, true);
        col.addView(title);
        col.addView(Ui.spacer(this, 1, 14));

        // 搜索框（玻璃）
        Glass.GlassPanel searchBox = new Glass.GlassPanel(this);
        searchBox.style(999, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        LinearLayout searchRow = Ui.row(this);
        searchRow.setPadding(dp(12), 0, dp(12), 0);
        Ui.IconView sIcon = new Ui.IconView(this, "search");
        sIcon.color(Ui.INK3);
        searchRow.addView(sIcon, Ui.lin(dp(18), dp(18)));
        searchRow.addView(Ui.spacer(this, 8, 1));
        EditText searchInput = new EditText(this);
        searchInput.setHint("搜索对话");
        searchInput.setHintTextColor(Ui.INK3);
        searchInput.setTextColor(Ui.INK);
        searchInput.setTextSize(14.5f);
        searchInput.setBackground(null);
        searchInput.setSingleLine(true);
        searchRow.addView(searchInput, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        searchBox.addView(searchRow, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.CENTER));
        col.addView(searchBox, Ui.lin(Ui.MATCH, dp(44)));
        col.addView(Ui.spacer(this, 1, 12));

        // 新对话玻璃按钮
        Glass.GlassPanel newBtn = new Glass.GlassPanel(this);
        newBtn.style(999, Ui.GLASS_TINT_BLUE, 42, 2.2f, 0.4f);
        newBtn.shadowDp = 5;
        LinearLayout newRow = Ui.row(this);
        newRow.setGravity(Gravity.CENTER);
        Ui.IconView nIcon = new Ui.IconView(this, "chatPlus");
        nIcon.color(Color.WHITE);
        newRow.addView(nIcon, Ui.lin(dp(20), dp(20)));
        newRow.addView(Ui.spacer(this, 8, 1));
        newRow.addView(Ui.text(this, "新对话", 15.5f, Color.WHITE, true));
        newBtn.addView(newRow, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.CENTER));
        newBtn.enableJellyPress();
        newBtn.setOnClickListener(v -> {
            close.run();
            newConversation();
        });
        col.addView(newBtn, Ui.lin(Ui.MATCH, dp(50)));
        col.addView(Ui.spacer(this, 1, 16));

        // 历史列表
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = Ui.column(this);
        scroll.addView(list, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        col.addView(scroll, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1f));
        fillHistoryList(list, "", close);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                fillHistoryList(list, s.toString().trim(), close);
            }
        });

        col.addView(Ui.spacer(this, 1, 12));
        // 底部用户卡
        Glass.GlassPanel userCard = new Glass.GlassPanel(this);
        userCard.style(24, Ui.GLASS_TINT_SOFT, 32, 2f, 0.5f);
        LinearLayout userRow = Ui.row(this);
        userRow.setPadding(dp(12), dp(10), dp(12), dp(10));
        Glass.GlassPanel avatar = new Glass.GlassPanel(this);
        avatar.style(999, 0xB38FE3C8, 26, 1.6f, 0.3f);
        Ui.IconView drop = new Ui.IconView(this, "drop");
        drop.color(Color.WHITE);
        avatar.addView(drop, Ui.frame(dp(22), dp(22), Gravity.CENTER));
        userRow.addView(avatar, Ui.lin(dp(42), dp(42)));
        userRow.addView(Ui.spacer(this, 11, 1));
        LinearLayout nameCol = Ui.column(this);
        nameCol.addView(Ui.text(this, "妳好", 15.5f, Ui.INK, true));
        nameCol.addView(Ui.text(this, "妳好AI " + updates.currentVersionName(), 12, Ui.INK3, false));
        userRow.addView(nameCol, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        Ui.IconView gear = new Ui.IconView(this, "gear");
        gear.color(Ui.INK2);
        userRow.addView(gear, Ui.lin(dp(22), dp(22)));
        userCard.addView(userRow, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        userCard.enableJellyPress();
        userCard.setOnClickListener(v -> {
            close.run();
            ui.postDelayed(this::openSettings, 180);
        });
        col.addView(userCard, Ui.lin(Ui.MATCH, Ui.WRAP));
        return col;
    }

    private void fillHistoryList(LinearLayout list, String query, Runnable close) {
        list.removeAllViews();
        long todayStart = startOfToday();
        boolean shownToday = false, shownEarlier = false;
        boolean any = false;
        for (Store.Conversation conv : conversations) {
            if (conv.messages.isEmpty()) continue;
            if (!query.isEmpty() && !conv.title.contains(query)) continue;
            any = true;
            boolean isToday = conv.ts >= todayStart;
            if (isToday && !shownToday) {
                shownToday = true;
                list.addView(groupLabel("今天"));
            }
            if (!isToday && !shownEarlier) {
                shownEarlier = true;
                list.addView(groupLabel("更早"));
            }
            boolean active = conv == current;
            Glass.GlassPanel item = new Glass.GlassPanel(this);
            item.style(18, active ? 0x59FFFFFF : 0x26FFFFFF, 28, 1.8f, 0.5f);
            LinearLayout itemCol = Ui.column(this);
            itemCol.setPadding(dp(14), dp(10), dp(14), dp(10));
            TextView t = Ui.text(this, conv.title, 14.5f, Ui.INK, active);
            t.setMaxLines(1);
            t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            itemCol.addView(t);
            String preview = "";
            for (int i = conv.messages.size() - 1; i >= 0; i--) {
                if (!conv.messages.get(i).content.trim().isEmpty()) {
                    preview = conv.messages.get(i).content.replace("\n", " ");
                    break;
                }
            }
            TextView p = Ui.text(this, preview, 12.5f, Ui.INK3, false);
            p.setMaxLines(1);
            p.setEllipsize(android.text.TextUtils.TruncateAt.END);
            itemCol.addView(p);
            item.addView(itemCol, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
            item.setOnClickListener(v -> {
                if (generating) { ai.cancel(); finishGeneration(true); }
                current = conv;
                store.setLastConversationId(conv.id);
                rebuildChat();
                close.run();
            });
            item.setOnLongClickListener(v -> {
                confirmDialog("删除这条对话？", "「" + conv.title + "」删除后无法恢复。", "删除", () -> {
                    conversations.remove(conv);
                    if (current == conv) {
                        current = conversations.isEmpty()
                                ? new Store.Conversation() : conversations.get(0);
                        if (conversations.isEmpty()) conversations.add(current);
                        rebuildChat();
                    }
                    persistConversations();
                    fillHistoryList(list, query, close);
                    toast("已删除");
                });
                return true;
            });
            list.addView(item, Ui.lin(Ui.MATCH, Ui.WRAP));
            list.addView(Ui.spacer(this, 1, 8));
        }
        if (!any) {
            TextView empty = Ui.text(this, query.isEmpty() ? "还没有历史对话" : "没找到相关对话",
                    13.5f, Ui.INK3, false);
            empty.setPadding(dp(4), dp(10), 0, 0);
            list.addView(empty);
        }
    }

    private View groupLabel(String s) {
        TextView t = Ui.text(this, s, 12, Ui.INK3, true);
        t.setPadding(dp(4), dp(8), 0, dp(8));
        return t;
    }

    private long startOfToday() {
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    // ------------------------------------------------------------ 透镜选档
    /**
     * 玻璃透镜滑动选档：选中项是一块共享玻璃透镜，弹簧滑动（移动拉长、到位过冲），
     * 也可拖动透镜选档。rows 内容由调用方填充，高度 rowHeightDp。
     */
    private static final class LensSelector {
        FrameLayout container;
        Glass.GlassPanel lens;
        int selected;
        final List<TextView> checks = new ArrayList<>();
    }

    private LensSelector buildLensSelector(int count, int rowHeightDp, int initial,
                                           java.util.function.IntConsumer onSelect,
                                           java.util.function.BiFunction<Integer, LensSelector, View> rowFactory) {
        LensSelector sel = new LensSelector();
        sel.selected = initial;
        sel.container = new FrameLayout(this);
        sel.lens = new Glass.GlassPanel(this);
        sel.lens.style(20, 0x470A84FF, -7, 1.2f, 0.15f); // 负折射隆起透镜
        sel.lens.dispersionDp = 5f;
        sel.lens.bevelDp = 6f;
        sel.lens.rim = 0.85f;
        sel.lens.shadowDp = 4;
        FrameLayout.LayoutParams lensLp = Ui.frame(Ui.MATCH, dp(rowHeightDp - 4), Gravity.TOP);
        lensLp.topMargin = dp(2);
        sel.container.addView(sel.lens, lensLp);

        LinearLayout rows = Ui.column(this);
        for (int i = 0; i < count; i++) {
            View row = rowFactory.apply(i, sel);
            rows.addView(row, Ui.lin(Ui.MATCH, dp(rowHeightDp)));
        }
        sel.container.addView(rows, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        sel.lens.setTranslationY(dp(initial * rowHeightDp));

        final Glass.Spring[] springHolder = new Glass.Spring[1];
        java.util.function.IntConsumer moveLens = index -> {
            float targetY = dp(index * rowHeightDp);
            final double[] last = {sel.lens.getTranslationY()};
            springHolder[0] = Glass.animate(sel.lens.getTranslationY(), targetY, 340, 20, x -> {
                sel.lens.setTranslationY((float) x);
                double vel = x - last[0];
                last[0] = x;
                float stretch = (float) Math.min(0.16, Math.abs(vel) / dp(160));
                sel.lens.setScaleY(1f + stretch);
                sel.lens.setScaleX(1f - stretch * 0.35f);
            }, () -> {
                sel.lens.setScaleY(1f);
                sel.lens.setScaleX(1f);
            });
        };
        java.util.function.IntConsumer select = index -> {
            sel.selected = index;
            for (int i = 0; i < sel.checks.size(); i++) {
                sel.checks.get(i).setVisibility(i == index ? View.VISIBLE : View.INVISIBLE);
            }
            moveLens.accept(index);
            onSelect.accept(index);
        };
        sel.container.setTag(select);

        // 点击行 + 拖动透镜
        sel.container.setOnTouchListener(new View.OnTouchListener() {
            private float downY;
            private boolean dragging;
            @Override public boolean onTouch(View v, MotionEvent e) {
                float rowH = dp(rowHeightDp);
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        downY = e.getY();
                        dragging = false;
                        return true;
                    }
                    case MotionEvent.ACTION_MOVE -> {
                        if (Math.abs(e.getY() - downY) > dp(6)) dragging = true;
                        if (dragging) {
                            float y = Math.max(0, Math.min((count - 1) * rowH, e.getY() - rowH / 2));
                            sel.lens.setTranslationY(y);
                            sel.lens.setScaleY(1.12f);
                            sel.lens.setScaleX(0.97f);
                            int idx = Math.round(y / rowH);
                            if (idx != sel.selected) {
                                sel.selected = idx;
                                for (int i = 0; i < sel.checks.size(); i++) {
                                    sel.checks.get(i).setVisibility(
                                            i == idx ? View.VISIBLE : View.INVISIBLE);
                                }
                                onSelect.accept(idx);
                                v.performHapticFeedback(
                                        android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                            }
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        int idx = Math.max(0, Math.min(count - 1,
                                (int) (e.getY() / rowH)));
                        select.accept(dragging ? sel.selected : idx);
                        return true;
                    }
                }
                return false;
            }
        });
        return sel;
    }

    private View strengthBar(int level, int max) {
        LinearLayout row = Ui.row(this);
        for (int i = 0; i < max; i++) {
            View bar = new View(this);
            GradientDrawable d = new GradientDrawable();
            d.setCornerRadius(dp(3));
            d.setColor(i < level ? Ui.ACCENT : 0x2E1A1D21);
            bar.setBackground(d);
            LinearLayout.LayoutParams lp = Ui.lin(dp(14), dp(5));
            if (i > 0) lp.leftMargin = dp(3);
            row.addView(bar, lp);
        }
        return row;
    }

    // ------------------------------------------------------------ 深度思考面板
    private void openThinkPanel() {
        Glass.GlassPanel panel = popupPanel(30);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(18), dp(16), dp(18), dp(14));

        LinearLayout head = Ui.row(this);
        Ui.IconView iv = new Ui.IconView(this, "brain");
        iv.color(Ui.ACCENT_DARK);
        head.addView(iv, Ui.lin(dp(22), dp(22)));
        head.addView(Ui.spacer(this, 8, 1));
        head.addView(Ui.text(this, "深度思考", 17, Ui.INK, true));
        View sp = new View(this);
        head.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
        TextView budget = Ui.text(this, budgetText(store.thinkLevel()), 12.5f, Ui.INK3, false);
        head.addView(budget);
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 6));
        TextView hint = Ui.text(this, "拖动滑块选档，松手自动吸附。档位越高想得越深、回答越慢。",
                13, Ui.INK2, false);
        col.addView(hint);
        col.addView(Ui.spacer(this, 1, 12));

        TextView levelName = Ui.text(this, AiClient.THINK_NAMES[store.thinkLevel()], 22, Ui.INK, true);
        col.addView(levelName);
        col.addView(Ui.spacer(this, 1, 2));
        TextView levelDesc = Ui.text(this, AiClient.THINK_DESCS[store.thinkLevel()], 13.5f, Ui.INK2, false);
        col.addView(levelDesc);
        col.addView(Ui.spacer(this, 1, 14));

        SliderView slider = new SliderView(0, 4, store.thinkLevel(), v -> {
            int idx = Math.max(0, Math.min(4, Math.round((float) v)));
            if (idx != store.thinkLevel()) {
                store.setThinkLevel(idx);
                thinkLabel.setText("深度·" + AiClient.THINK_NAMES[idx]);
                budget.setText(budgetText(idx));
                levelName.setText(AiClient.THINK_NAMES[idx]);
                levelDesc.setText(AiClient.THINK_DESCS[idx]);
            }
        });
        slider.enableSnap(4);
        col.addView(slider, Ui.lin(Ui.MATCH, dp(52)));

        LinearLayout tickRow = Ui.row(this);
        for (int i = 0; i < 5; i++) {
            TextView t = Ui.text(this, AiClient.THINK_NAMES[i], 12.5f,
                    i == store.thinkLevel() ? Ui.ACCENT_DARK : Ui.INK3, i == store.thinkLevel());
            t.setGravity(Gravity.CENTER);
            tickRow.addView(t, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        }
        col.addView(tickRow, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 6));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));

        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM);
        lp.leftMargin = dp(12);
        lp.rightMargin = dp(12);
        lp.bottomMargin = composerBottomMargin();
        showPopup(panel, lp, 0.18f, 1f, true);
    }

    private String budgetText(int level) {
        return level == 0 ? "不思考" : "思考预算 " + AiClient.THINK_BUDGET[level] + " tokens";
    }

    private int composerBottomMargin() {
        int[] loc = new int[2];
        composer.getLocationInWindow(loc);
        int rootH = root.getHeight();
        int composerTopInRoot = loc[1] - topInset;
        return Math.max(dp(120), rootH - composerTopInRoot + dp(8));
    }

    // ------------------------------------------------------------ 速度面板
    private void openSpeedPanel() {
        Glass.GlassPanel panel = popupPanel(30);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(18), dp(16), dp(18), dp(16));

        LinearLayout head = Ui.row(this);
        Ui.IconView iv = new Ui.IconView(this, "gauge");
        iv.color(Ui.ACCENT_DARK);
        head.addView(iv, Ui.lin(dp(22), dp(22)));
        head.addView(Ui.spacer(this, 8, 1));
        head.addView(Ui.text(this, "速度调节", 17, Ui.INK, true));
        View sp = new View(this);
        head.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
        TextView valueLabel = Ui.text(this, store.charsPerSec() + " 字/秒", 13, Ui.ACCENT_DARK, true);
        head.addView(valueLabel);
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 12));

        final SliderView[] sliderHolder = new SliderView[1];
        LensSelector sel = buildLensSelector(3, 52, store.speedLevel(), index -> {
            store.setSpeedLevel(index);
            store.setCharsPerSec(AiClient.SPEED_CPS[index]);
            speedLabel.setText(speedButtonText());
            valueLabel.setText(store.charsPerSec() + " 字/秒");
            if (sliderHolder[0] != null) sliderHolder[0].setValue(store.charsPerSec(), true);
        }, (i, selector) -> {
            LinearLayout row = Ui.row(this);
            row.setPadding(dp(16), 0, dp(14), 0);
            LinearLayout texts = Ui.column(this);
            texts.addView(Ui.text(this, AiClient.SPEED_NAMES[i] + "  ·  " + AiClient.SPEED_CPS[i] + " 字/秒",
                    15.5f, Ui.INK, true));
            texts.addView(Ui.text(this, AiClient.SPEED_DESCS[i], 12.5f, Ui.INK2, false));
            row.addView(texts, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
            TextView check = Ui.text(this, "✓", 16, Ui.ACCENT_DARK, true);
            check.setVisibility(i == store.speedLevel() ? View.VISIBLE : View.INVISIBLE);
            selector.checks.add(check);
            row.addView(check, Ui.lin(dp(20), Ui.WRAP));
            return row;
        });
        col.addView(sel.container, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 14));
        col.addView(Ui.text(this, "输出速度（拖动玻璃滑杆精细调节）", 13, Ui.INK2, true));
        col.addView(Ui.spacer(this, 1, 4));

        SliderView slider = new SliderView(10, 120, store.charsPerSec(), v -> {
            store.setCharsPerSec((int) Math.round(v));
            speedLabel.setText(speedButtonText());
            valueLabel.setText(store.charsPerSec() + " 字/秒");
        });
        sliderHolder[0] = slider;
        col.addView(slider, Ui.lin(Ui.MATCH, dp(48)));
        LinearLayout scaleRow = Ui.row(this);
        scaleRow.addView(Ui.text(this, "10", 11.5f, Ui.INK3, false));
        View ssp = new View(this);
        scaleRow.addView(ssp, new LinearLayout.LayoutParams(0, 1, 1f));
        scaleRow.addView(Ui.text(this, "120 字/秒", 11.5f, Ui.INK3, false));
        col.addView(scaleRow, Ui.lin(Ui.MATCH, Ui.WRAP));

        panel.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM);
        lp.leftMargin = dp(12);
        lp.rightMargin = dp(12);
        lp.bottomMargin = composerBottomMargin();
        showPopup(panel, lp, 0.42f, 1f, true);
    }

    /** 液态玻璃滑杆：拇指是玻璃透镜，拖动放大 + 色散。 */
    private class SliderView extends FrameLayout {
        private final float min, max;
        private float value;
        private final java.util.function.DoubleConsumer onChange;
        private final Glass.GlassPanel thumb;
        private final View trackFill;
        private boolean dragging;
        int snapSteps = 0; // >0 时松手吸附到最近档位并画刻度点
        private final List<View> tickViews = new ArrayList<>();

        SliderView(float min, float max, float initial, java.util.function.DoubleConsumer onChange) {
            super(A.this);
            this.min = min; this.max = max; this.value = initial;
            this.onChange = onChange;
            View track = new View(getContext());
            GradientDrawable td = new GradientDrawable();
            td.setCornerRadius(dp(4));
            td.setColor(0x241A1D21);
            track.setBackground(td);
            addView(track, Ui.frame(Ui.MATCH, dp(7), Gravity.CENTER_VERTICAL));
            trackFill = new View(getContext());
            GradientDrawable fd = new GradientDrawable();
            fd.setCornerRadius(dp(4));
            fd.setColor(Ui.ACCENT);
            trackFill.setBackground(fd);
            addView(trackFill, Ui.frame(0, dp(7), Gravity.CENTER_VERTICAL | Gravity.START));
            thumb = new Glass.GlassPanel(getContext());
            thumb.style(999, 0x59FFFFFF, -8, 1f, 0.1f);
            thumb.dispersionDp = 6f;
            thumb.bevelDp = 6f;
            thumb.rim = 0.9f;
            thumb.shadowDp = 5;
            addView(thumb, Ui.frame(dp(36), dp(36), Gravity.CENTER_VERTICAL | Gravity.START));
            setOnTouchListener((v, e) -> {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        if (!dragging) {
                            dragging = true;
                            Glass.animate(1, 1.30, 480, 18, x -> {
                                thumb.setScaleX((float) x);
                                thumb.setScaleY(1f + ((float) x - 1f) * 0.62f); // 果冻横胀
                            }, null);
                            thumb.dispersionDp = 11f;
                        }
                        float ratio = Math.max(0, Math.min(1,
                                (e.getX() - dp(18)) / Math.max(1, getWidth() - dp(36))));
                        setValue(min + ratio * (max - min), false);
                        onChange.accept(value);
                        return true;
                    }
                    case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        dragging = false;
                        if (snapSteps > 0) {
                            float snapped = Math.round(value);
                            setValue(snapped, true);
                            onChange.accept(snapped);
                            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                        }
                        Glass.animate(thumb.getScaleX(), 1, 380, 16, x -> {
                            thumb.setScaleX((float) x);
                            thumb.setScaleY((float) x);
                        }, null);
                        thumb.dispersionDp = 6f;
                        thumb.invalidate();
                        return true;
                    }
                }
                return false;
            });
            post(this::layoutThumb);
        }

        void setValue(float v, boolean animate) {
            value = Math.max(min, Math.min(max, v));
            if (animate) {
                float from = thumb.getTranslationX();
                layoutThumb();
                float to = thumb.getTranslationX();
                thumb.setTranslationX(from);
                Glass.animate(from, to, 340, 20,
                        x -> thumb.setTranslationX((float) x), null);
            } else {
                layoutThumb();
            }
        }

        void enableSnap(int steps) {
            snapSteps = steps;
            for (View t : tickViews) removeView(t);
            tickViews.clear();
            for (int i = 0; i <= steps; i++) {
                View dot = new View(getContext());
                GradientDrawable d = new GradientDrawable();
                d.setShape(GradientDrawable.OVAL);
                d.setColor(0x591A1D21);
                dot.setBackground(d);
                addView(dot, Ui.frame(dp(6), dp(6), Gravity.CENTER_VERTICAL | Gravity.START));
                tickViews.add(dot);
            }
            bringChildToFront(thumb);
            layoutThumb();
        }

        private void layoutThumb() {
            int w = getWidth();
            if (w <= 0) return;
            if (snapSteps > 0) {
                for (int i = 0; i < tickViews.size(); i++) {
                    float tx = (i / (float) snapSteps) * (w - dp(36)) + dp(15);
                    tickViews.get(i).setTranslationX(tx);
                }
            }
            float ratio = (value - min) / (max - min);
            float x = ratio * (w - dp(36));
            thumb.setTranslationX(x);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) trackFill.getLayoutParams();
            lp.width = (int) (x + dp(18));
            trackFill.setLayoutParams(lp);
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            layoutThumb();
        }
    }

    // ------------------------------------------------------------ 设置
    private EditText settingsField(String value, boolean password) {
        EditText et = new EditText(this);
        et.setText(value);
        et.setTextColor(Ui.INK);
        et.setTextSize(14.5f);
        et.setSingleLine(true);
        et.setBackground(null);
        et.setPadding(dp(14), dp(11), dp(14), dp(11));
        if (password) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        return et;
    }

    private View fieldCard(String label, EditText field) {
        LinearLayout col = Ui.column(this);
        col.addView(Ui.text(this, label, 13, Ui.INK2, true));
        col.addView(Ui.spacer(this, 1, 6));
        Glass.GlassPanel card = new Glass.GlassPanel(this);
        card.style(22, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        card.addView(field, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        col.addView(card, Ui.lin(Ui.MATCH, Ui.WRAP));
        return col;
    }

    private View glassActionButton(String label, int tint, int textColor, Runnable onClick) {
        Glass.GlassPanel btn = new Glass.GlassPanel(this);
        btn.style(22, tint, 40, 2.2f, 0.45f);
        btn.shadowDp = 4;
        TextView tv = Ui.text(this, label, 15, textColor, true);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(16), dp(13), dp(16), dp(13));
        btn.addView(tv, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        btn.enableJellyPress();
        btn.setOnClickListener(v -> onClick.run());
        return btn;
    }


    /** 高级诊断页：一键检测，完整报告可复制发给开发者。 */
    private void openDiagnostics() {
        Glass.GlassPanel panel = popupPanel(34);
        panel.style(34, 0xE6FFFFFF, 70, 3.2f, 0.4f);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(20), dp(18), dp(20), dp(16));
        LinearLayout head = Ui.row(this);
        head.addView(Ui.text(this, "高级诊断", 21, Ui.INK, true));
        View sp = new View(this);
        head.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
        Glass.GlassPanel closeBtn = glassCircle("close", 38);
        head.addView(closeBtn, Ui.lin(dp(38), dp(38)));
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 8));
        col.addView(Ui.text(this, "检测网络、登录、签名、WebView 和最近错误。复制整段发给开发者，就能定位为什么用不了。",
                13, Ui.INK2, false));
        col.addView(Ui.spacer(this, 1, 12));
        ScrollView scroll = new ScrollView(this);
        TextView report = Ui.text(this, "正在检测…", 12.5f, Ui.INK, false);
        report.setTypeface(android.graphics.Typeface.MONOSPACE);
        report.setTextIsSelectable(true);
        report.setLineSpacing(0, 1.35f);
        scroll.addView(report, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        col.addView(scroll, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1f));
        col.addView(Ui.spacer(this, 1, 12));
        final String[] lastReport = {""};
        Runnable run = () -> {
            report.setText("正在检测…");
            Diag.buildReport(this, store, text -> ui.post(() -> {
                lastReport[0] = text;
                report.setText(text);
            }));
        };
        LinearLayout btnRow = Ui.row(this);
        View copyBtn = glassActionButton("复制完整报告", Ui.GLASS_TINT_BLUE, Color.WHITE, () -> {
            if (lastReport[0].isEmpty()) { toast("还在检测，稍等一下"); return; }
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("妳好AI诊断报告", lastReport[0]));
                toast("已复制，整段发给开发者即可");
            }
        });
        btnRow.addView(copyBtn, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        btnRow.addView(Ui.spacer(this, 10, 1));
        View againBtn = glassActionButton("重新检测", Ui.GLASS_TINT, Ui.INK, run);
        btnRow.addView(againBtn, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        col.addView(btnRow, Ui.lin(Ui.MATCH, Ui.WRAP));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.BOTTOM);
        lp.leftMargin = dp(10); lp.rightMargin = dp(10);
        lp.topMargin = topInset + dp(26); lp.bottomMargin = dp(10);
        final Overlay[] holder = {showPopup(panel, lp, 0.5f, 1f, true)};
        closeBtn.setOnClickListener(v -> closeOverlay(holder[0]));
        run.run();
    }

    private void openSettings() {
        // 全屏设置页（带返回），不再是弹窗
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(20), topInset + dp(14), dp(20), bottomInset + dp(16));

        LinearLayout head = Ui.row(this);
        Glass.GlassPanel closeBtn = glassCircle("chevronLeft", 42);
        head.addView(closeBtn, Ui.lin(dp(42), dp(42)));
        head.addView(Ui.spacer(this, 12, 1));
        TextView title = Ui.text(this, "设置", 22, Ui.INK, true);
        head.addView(title, new LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP));
        title.setGravity(Gravity.CENTER_VERTICAL);
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 14));

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout form = Ui.column(this);

        form.addView(Ui.text(this, "当前账号", 13, Ui.INK2, true));
        form.addView(Ui.spacer(this, 1, 6));
        Glass.GlassPanel accountCard = new Glass.GlassPanel(this);
        accountCard.style(22, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        TextView accountText = Ui.text(this, store.username(), 15.5f, Ui.INK, true);
        accountText.setPadding(dp(16), dp(13), dp(16), dp(13));
        accountCard.addView(accountText, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        form.addView(accountCard, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 14));

        form.addView(Ui.text(this, "模型", 13, Ui.INK2, true));
        form.addView(Ui.spacer(this, 1, 6));
        LinearLayout modelRow = Ui.column(this);
        final Glass.GlassPanel[] modelBtns = new Glass.GlassPanel[4];
        String[] modelNames = {"妳好AI 标准版", "妳好AI 深度版（限免）", "妳好AI 极速版", "妳好AI 成人版 18+"};
        String[] modelKeys = {"deepseek", "glm", "fast", "adult"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            Glass.GlassPanel b = new Glass.GlassPanel(this);
            b.style(20, Ui.GLASS_TINT_SOFT, 34, 2f, 0.45f);
            TextView tv = Ui.text(this, modelNames[i], 14.5f, Ui.INK, true);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(0, dp(11), 0, dp(11));
            b.addView(tv, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
            b.enableJellyPress();
            b.setOnClickListener(v -> {
                if ("adult".equals(modelKeys[idx]) && !store.adultConfirmed()) {
                    requestAdultModel(() -> refreshModelBtns(modelBtns, modelKeys),
                            () -> refreshModelBtns(modelBtns, modelKeys));
                } else {
                    applyModelChoice(modelKeys[idx]);
                    refreshModelBtns(modelBtns, modelKeys);
                }
            });
            modelBtns[i] = b;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP);
            if (i > 0) lp.topMargin = dp(8);
            modelRow.addView(b, lp);
        }
        refreshModelBtns(modelBtns, modelKeys);
        form.addView(modelRow, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 14));


        TextView tempLabel = Ui.text(this,
                "温度 " + String.format(Locale.US, "%.2f", store.temperature()), 13, Ui.INK2, true);
        form.addView(tempLabel);
        SliderView tempSlider = new SliderView(0f, 1.5f, store.temperature(), v -> {
            store.setTemperature((float) v);
            tempLabel.setText("温度 " + String.format(Locale.US, "%.2f", v));
        });
        form.addView(tempSlider, Ui.lin(Ui.MATCH, dp(46)));
        form.addView(Ui.spacer(this, 1, 8));

        TextView glassLabel = Ui.text(this,
                "液态玻璃强度 " + Math.round(store.glassIntensity() * 100) + "%", 13, Ui.INK2, true);
        form.addView(glassLabel);
        SliderView glassSlider = new SliderView(0.3f, 1.8f, store.glassIntensity(), v -> {
            store.setGlassIntensity((float) v);
            Glass.intensity = (float) v;
            glassLabel.setText("液态玻璃强度 " + Math.round(v * 100) + "%");
            root.invalidate();
        });
        form.addView(glassSlider, Ui.lin(Ui.MATCH, dp(46)));
        form.addView(Ui.spacer(this, 1, 14));

        form.addView(glassActionButton("API 调用（Key / 签到额度 / 文档）",
                Ui.GLASS_TINT, Ui.INK, () -> openApiPage()),
                Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 10));
        form.addView(glassActionButton("检查更新", Ui.GLASS_TINT, Ui.INK,
                () -> checkUpdateManual()), Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 10));
        form.addView(glassActionButton("高级诊断（用不了点这里）", Ui.GLASS_TINT, Ui.INK,
                () -> openDiagnostics()), Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 10));
        form.addView(glassActionButton("清除历史对话", 0x40FF3B30, Ui.DANGER, () ->
                confirmDialog("清除全部历史对话？", "所有对话记录都会被删除，无法恢复。", "清除", () -> {
                    conversations.clear();
                    current = new Store.Conversation();
                    conversations.add(current);
                    store.clearConversations();
                    rebuildChat();
                    toast("历史对话已清除");
                })), Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 18));

        TextView about = Ui.text(this,
                "关于\n妳好AI · " + updates.currentVersionName() + "\n由妳好团队打造\n液态玻璃 UI · 深度思考 · 智能搜索",
                13, Ui.INK3, false);
        about.setLineSpacing(0, 1.5f);
        form.addView(about);

        scroll.addView(form, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        col.addView(scroll, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1f));
        col.addView(Ui.spacer(this, 1, 12));

        final Overlay[] holder = new Overlay[1];
        View saveBtn = glassActionButton("保存", Ui.GLASS_TINT_BLUE, Color.WHITE, () -> {
            toast("设置已保存");
            closeOverlay(holder[0]);
            Glass.requestCapture(root);
        });
        col.addView(saveBtn, Ui.lin(Ui.MATCH, Ui.WRAP));
        closeBtn.setOnClickListener(v -> closeOverlay(holder[0]));
        holder[0] = showFullPage(col);
    }

    private void refreshModelBtns(Glass.GlassPanel[] btns, String[] keys) {
        for (int i = 0; i < btns.length; i++) {
            boolean active = keys[i].equals(store.modelChoice());
            btns[i].tintColor = active ? Ui.GLASS_TINT_BLUE : Ui.GLASS_TINT_SOFT;
            TextView tv = findLabel(btns[i]); if (tv == null) continue;
            tv.setTextColor(active ? Color.WHITE : Ui.INK);
            btns[i].invalidate();
        }
    }

    // ------------------------------------------------------------ API 调用
    private String apiTurnstileToken = null;
    private VerifyBox apiTurnstileView;

    private void copyText(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            toast(label + "已复制");
        }
    }

    private View apiCodeCard(String title, String code) {
        LinearLayout col = Ui.column(this);
        LinearLayout head = Ui.row(this);
        head.addView(Ui.text(this, title, 13, Ui.INK2, true));
        View sp = new View(this);
        head.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
        TextView copy = Ui.text(this, "复制", 13, Ui.ACCENT_DARK, true);
        copy.setPadding(dp(10), dp(4), dp(2), dp(4));
        copy.setOnClickListener(v -> copyText(title, code));
        head.addView(copy);
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 6));
        Glass.GlassPanel card = new Glass.GlassPanel(this);
        card.style(20, 0xE61A1D21, 30, 2f, 0.5f);
        TextView tv = Ui.text(this, code, 12.5f, 0xFFF4F1EA, false);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setLineSpacing(0, 1.45f);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        tv.setTextIsSelectable(true);
        card.addView(tv, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        col.addView(card, Ui.lin(Ui.MATCH, Ui.WRAP));
        return col;
    }

    private void openApiPage() {
        apiTurnstileToken = null;
        Glass.GlassPanel panel = popupPanel(34);
        panel.style(34, 0xB8FFFFFF, 70, 3.2f, 0.4f);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(20), dp(18), dp(20), dp(16));

        LinearLayout head = Ui.row(this);
        head.addView(Ui.text(this, "API 调用", 21, Ui.INK, true));
        View sp = new View(this);
        head.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
        Glass.GlassPanel closeBtn = glassCircle("close", 38);
        head.addView(closeBtn, Ui.lin(dp(38), dp(38)));
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 6));
        TextView intro = Ui.text(this,
                "OpenAI 通用接口，在自己的程序里调用妳好AI 三个模型，提示词会自动注入。",
                13.5f, Ui.INK2, false);
        intro.setLineSpacing(0, 1.5f);
        col.addView(intro, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 14));

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout form = Ui.column(this);

        // 额度 + 签到
        form.addView(Ui.text(this, "API 额度（按账号计，所有 Key 共用）", 13, Ui.INK2, true));
        form.addView(Ui.spacer(this, 1, 6));
        Glass.GlassPanel quotaCard = new Glass.GlassPanel(this);
        quotaCard.style(22, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        LinearLayout quotaCol = Ui.column(this);
        quotaCol.setPadding(dp(16), dp(13), dp(16), dp(13));
        TextView quotaText = Ui.text(this, "今日剩余额度：加载中…", 16, Ui.INK, true);
        quotaCol.addView(quotaText, Ui.lin(Ui.MATCH, Ui.WRAP));
        quotaCol.addView(Ui.spacer(this, 1, 4));
        TextView quotaHint = Ui.text(this,
                "每日签到领 120 次调用，每次对话扣 1 次，用完明天签到再来。",
                12.5f, Ui.INK2, false);
        quotaCol.addView(quotaHint, Ui.lin(Ui.MATCH, Ui.WRAP));
        quotaCol.addView(Ui.spacer(this, 1, 10));
        final View[] checkinHolder = new View[1];
        View checkinBtn = glassActionButton("签到领 120 次", Ui.GLASS_TINT_BLUE,
                Color.WHITE, () -> {
                    View btn = checkinHolder[0];
                    btn.setEnabled(false);
                    btn.setAlpha(0.55f);
                    new Thread(() -> {
                        ApiClient.Result r = ApiClient.checkin(store);
                        ui.post(() -> {
                            btn.setEnabled(true);
                            btn.setAlpha(1f);
                            if (r.ok) {
                                JSONObject q = r.data.optJSONObject("quota");
                                if (q != null) {
                                    quotaText.setText("今日剩余额度："
                                            + q.optInt("balance", 0) + " 次");
                                }
                                TextView label = findLabel(btn);
                                if (label != null) label.setText("今日已签到");
                                toast(r.data.optBoolean("alreadyChecked", false)
                                        ? "今天已经签到过了" : "签到成功，+120 次");
                            } else {
                                toast(r.message.isEmpty() ? "签到失败，请重试" : r.message);
                            }
                        });
                    }, "api-checkin").start();
                });
        checkinHolder[0] = checkinBtn;
        quotaCol.addView(checkinBtn, Ui.lin(Ui.MATCH, Ui.WRAP));
        quotaCard.addView(quotaCol, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        form.addView(quotaCard, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 16));

        // Base URL + 模型
        form.addView(apiCodeCard("Base URL", "https://your-server.example.com/v1"),
                Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 14));
        form.addView(Ui.text(this, "模型", 13, Ui.INK2, true));
        form.addView(Ui.spacer(this, 1, 6));
        Glass.GlassPanel modelCard = new Glass.GlassPanel(this);
        modelCard.style(22, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        TextView modelText = Ui.text(this,
                "nihao-standard　妳好AI 标准版\n"
                        + "nihao-deep　妳好AI 深度版（限免）\n"
                        + "nihao-fast　妳好AI 极速版",
                14, Ui.INK, false);
        modelText.setLineSpacing(0, 1.6f);
        modelText.setPadding(dp(16), dp(12), dp(16), dp(12));
        modelText.setTextIsSelectable(true);
        modelCard.addView(modelText, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        form.addView(modelCard, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 16));

        // 创建 Key（过人机验证）
        form.addView(Ui.text(this, "创建 API Key", 15, Ui.INK, true));
        form.addView(Ui.spacer(this, 1, 10));
        EditText nameField = settingsField("", false);
        nameField.setHint("给 Key 起个名字，如：我的程序");
        nameField.setHintTextColor(Ui.INK3);
        form.addView(fieldCard("名称（可选）", nameField), Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 12));
        form.addView(Ui.text(this, "人机验证（创建时必须过）", 13, Ui.INK2, true));
        form.addView(Ui.spacer(this, 1, 6));
        Glass.GlassPanel verifyCard = new Glass.GlassPanel(this);
        verifyCard.style(22, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        apiTurnstileView = createVerifyBox(
                token -> apiTurnstileToken = token,
                () -> apiTurnstileToken = null);
        verifyCard.addView(apiTurnstileView.root, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        form.addView(verifyCard, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 12));

        // 新 Key 只显示一次
        LinearLayout newKeyWrap = Ui.column(this);
        newKeyWrap.setVisibility(View.GONE);
        form.addView(newKeyWrap, Ui.lin(Ui.MATCH, Ui.WRAP));

        // Key 列表
        form.addView(Ui.spacer(this, 1, 16));
        form.addView(Ui.text(this, "我的 API Key", 15, Ui.INK, true));
        form.addView(Ui.spacer(this, 1, 10));
        LinearLayout keyList = Ui.column(this);
        TextView keyLoading = Ui.text(this, "加载中…", 13.5f, Ui.INK2, false);
        keyList.addView(keyLoading, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(keyList, Ui.lin(Ui.MATCH, Ui.WRAP));

        final Runnable[] refreshHolder = new Runnable[1];
        Runnable refreshKeys = () -> new Thread(() -> {
            ApiClient.Result r = ApiClient.listKeys(store);
            ui.post(() -> {
                keyList.removeAllViews();
                if (!r.ok) {
                    keyList.addView(Ui.text(this,
                            r.message.isEmpty() ? "加载失败" : r.message,
                            13.5f, Ui.DANGER, false), Ui.lin(Ui.MATCH, Ui.WRAP));
                    return;
                }
                JSONObject q = r.data.optJSONObject("quota");
                if (q != null) {
                    quotaText.setText("今日剩余额度：" + q.optInt("balance", 0) + " 次");
                    if (q.optBoolean("checkedToday", false)) {
                        TextView label = findLabel(checkinBtn);
                        if (label != null) label.setText("今日已签到");
                    }
                }
                JSONArray keys = r.data.optJSONArray("keys");
                if (keys == null || keys.length() == 0) {
                    keyList.addView(Ui.text(this, "还没有 API Key，在上面创建一个。",
                            13.5f, Ui.INK2, false), Ui.lin(Ui.MATCH, Ui.WRAP));
                    return;
                }
                for (int i = 0; i < keys.length(); i++) {
                    JSONObject k = keys.optJSONObject(i);
                    if (k == null) continue;
                    final String id = k.optString("id", "");
                    final boolean disabled = k.optInt("disabled", 0) != 0;
                    Glass.GlassPanel card = new Glass.GlassPanel(this);
                    card.style(22, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
                    LinearLayout kc = Ui.column(this);
                    kc.setPadding(dp(16), dp(12), dp(16), dp(12));
                    kc.addView(Ui.text(this,
                            k.optString("name", "默认密钥") + (disabled ? "（已禁用）" : ""),
                            15, Ui.INK, true), Ui.lin(Ui.MATCH, Ui.WRAP));
                    kc.addView(Ui.spacer(this, 1, 3));
                    String created = k.optString("created_at", "");
                    if (created.length() > 10) created = created.substring(0, 10);
                    TextView meta = Ui.text(this,
                            k.optString("prefix", "") + "…　创建 " + created
                                    + "　已用 " + k.optInt("usage_count", 0) + " 次",
                            12.5f, Ui.INK2, false);
                    kc.addView(meta, Ui.lin(Ui.MATCH, Ui.WRAP));
                    kc.addView(Ui.spacer(this, 1, 10));
                    LinearLayout actions = Ui.row(this);
                    View toggleBtn = glassActionButton(disabled ? "启用" : "禁用",
                            Ui.GLASS_TINT, Ui.INK, () -> new Thread(() -> {
                                ApiClient.Result tr = ApiClient.toggleKey(store, id, !disabled);
                                ui.post(() -> {
                                    toast(tr.ok ? (disabled ? "已启用" : "已禁用")
                                            : tr.message);
                                    if (tr.ok) refreshHolder[0].run();
                                });
                            }, "api-toggle").start());
                    actions.addView(toggleBtn,
                            new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
                    actions.addView(Ui.spacer(this, 10, 1));
                    View deleteBtn = glassActionButton("删除", 0x40FF3B30, Ui.DANGER,
                            () -> confirmDialog("删除这个 API Key？",
                                    "删除后用这个 Key 的程序会立刻调用失败，无法恢复。",
                                    "删除", () -> new Thread(() -> {
                                        ApiClient.Result dr = ApiClient.deleteKey(store, id);
                                        ui.post(() -> {
                                            toast(dr.ok ? "已删除" : dr.message);
                                            if (dr.ok) refreshHolder[0].run();
                                        });
                                    }, "api-delete").start()));
                    actions.addView(deleteBtn,
                            new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
                    kc.addView(actions, Ui.lin(Ui.MATCH, Ui.WRAP));
                    card.addView(kc, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
                    LinearLayout.LayoutParams lp =
                            new LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP);
                    if (i > 0) lp.topMargin = dp(10);
                    keyList.addView(card, lp);
                }
                Glass.requestCapture(root);
            });
        }, "api-list").start();
        refreshHolder[0] = refreshKeys;

        final View[] createHolder = new View[1];
        View createBtn = glassActionButton("创建 API Key", Ui.GLASS_TINT_BLUE,
                Color.WHITE, () -> {
                    if (apiTurnstileToken == null || apiTurnstileToken.isEmpty()) {
                        toast("请先完成人机验证");
                        return;
                    }
                    View btn = createHolder[0];
                    btn.setEnabled(false);
                    btn.setAlpha(0.55f);
                    final String token = apiTurnstileToken;
                    apiTurnstileToken = null;
                    final String name = nameField.getText().toString().trim();
                    new Thread(() -> {
                        ApiClient.Result r = ApiClient.createKey(store, name, token);
                        ui.post(() -> {
                            btn.setEnabled(true);
                            btn.setAlpha(1f);
                            if (apiTurnstileView != null) apiTurnstileView.reload();
                            if (r.ok) {
                                String plain = r.data.optString("key", "");
                                newKeyWrap.removeAllViews();
                                TextView warn = Ui.text(this,
                                        "创建成功！Key 只显示这一次，马上复制保存：",
                                        13.5f, Ui.DANGER, true);
                                newKeyWrap.addView(warn, Ui.lin(Ui.MATCH, Ui.WRAP));
                                newKeyWrap.addView(Ui.spacer(this, 1, 8));
                                newKeyWrap.addView(apiCodeCard("API Key", plain),
                                        Ui.lin(Ui.MATCH, Ui.WRAP));
                                newKeyWrap.addView(Ui.spacer(this, 1, 12));
                                newKeyWrap.setVisibility(View.VISIBLE);
                                nameField.setText("");
                                refreshKeys.run();
                                Glass.requestCapture(root);
                            } else {
                                toast(r.message.isEmpty() ? "创建失败，请重试" : r.message);
                            }
                        });
                    }, "api-create").start();
                });
        createHolder[0] = createBtn;
        // 创建按钮插在新 Key 展示区之前（form 里 verifyCard 之后的位置）
        form.addView(createBtn, form.indexOfChild(newKeyWrap), Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 4), form.indexOfChild(newKeyWrap));

        // 接入文档
        form.addView(Ui.spacer(this, 1, 20));
        form.addView(Ui.text(this, "接入文档", 15, Ui.INK, true));
        form.addView(Ui.spacer(this, 1, 6));
        TextView docIntro = Ui.text(this,
                "接口和 OpenAI 一样：GET /v1/models 看模型，POST /v1/chat/completions 对话。"
                        + "请求头带 Authorization: Bearer 你的Key。系统提示词会自动注入，"
                        + "你传的 system 只能附加，不能改身份。",
                13.5f, Ui.INK2, false);
        docIntro.setLineSpacing(0, 1.55f);
        form.addView(docIntro, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 14));
        String curlExample = "curl https://your-server.example.com/v1/chat/completions \\\n"
                + "  -H \"Authorization: Bearer sk-nihao-你的Key\" \\\n"
                + "  -H \"Content-Type: application/json\" \\\n"
                + "  -d '{\"model\": \"nihao-standard\",\n"
                + "       \"messages\": [{\"role\": \"user\", \"content\": \"你好\"}]}'";
        form.addView(apiCodeCard("curl 示例", curlExample), Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 14));
        String pythonExample = "from openai import OpenAI\n\n"
                + "client = OpenAI(\n"
                + "    base_url=\"https://your-server.example.com/v1\",\n"
                + "    api_key=\"sk-nihao-你的Key\",\n"
                + ")\n"
                + "resp = client.chat.completions.create(\n"
                + "    model=\"nihao-deep\",\n"
                + "    messages=[{\"role\": \"user\", \"content\": \"你好\"}],\n"
                + "    stream=True,\n"
                + ")\n"
                + "for chunk in resp:\n"
                + "    print(chunk.choices[0].delta.content or \"\", end=\"\")";
        form.addView(apiCodeCard("Python 示例", pythonExample), Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 14));
        TextView params = Ui.text(this,
                "参数说明\n"
                        + "model：nihao-standard / nihao-deep / nihao-fast\n"
                        + "messages：对话数组，role 为 system / user / assistant\n"
                        + "stream：true 时流式返回（SSE），默认 false\n"
                        + "temperature：0~2，默认 0.7\n"
                        + "max_tokens：最大输出长度\n"
                        + "reasoning_effort：none / low / medium / high / max，思考档位\n"
                        + "search：true 时联网搜索后再回答\n\n"
                        + "额度：每日签到领 120 次，每次对话扣 1 次，所有 Key 共用；"
                        + "用完返回 429。每个 Key 每分钟最多 20 次。",
                13.5f, Ui.INK2, false);
        params.setLineSpacing(0, 1.6f);
        form.addView(params, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 14));
        form.addView(glassActionButton("复制全部文档", Ui.GLASS_TINT, Ui.INK, () ->
                copyText("接入文档",
                        "妳好AI API 接入文档\n"
                                + "Base URL: https://your-server.example.com/v1\n"
                                + "模型: nihao-standard（标准版）/ nihao-deep（深度版·限免）"
                                + " / nihao-fast（极速版）\n"
                                + "鉴权: Authorization: Bearer sk-nihao-你的Key\n"
                                + "接口: GET /v1/models，POST /v1/chat/completions\n\n"
                                + curlExample + "\n\n" + pythonExample + "\n\n"
                                + "参数: model / messages / stream / temperature / "
                                + "max_tokens / reasoning_effort / search\n"
                                + "额度: 每日签到领 120 次，每次对话扣 1 次")),
                Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 8));

        scroll.addView(form, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        col.addView(scroll, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1f));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));

        final Overlay[] holder = new Overlay[1];
        closeBtn.setOnClickListener(v -> {
            if (apiTurnstileView != null) {
                apiTurnstileView.destroy();
                apiTurnstileView = null;
            }
            closeOverlay(holder[0]);
        });
        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.BOTTOM);
        lp.leftMargin = dp(10);
        lp.rightMargin = dp(10);
        lp.topMargin = topInset + dp(26);
        lp.bottomMargin = dp(10);
        holder[0] = showPopup(panel, lp, 0.5f, 1f, true);
        refreshKeys.run();
    }

    // ------------------------------------------------------------ Bug 反馈
    private void openBugFeedback() {
        Glass.GlassPanel panel = popupPanel(30);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(20), dp(18), dp(20), dp(16));
        LinearLayout head = Ui.row(this);
        Ui.IconView iv = new Ui.IconView(this, "bug");
        iv.color(Ui.ACCENT_DARK);
        head.addView(iv, Ui.lin(dp(22), dp(22)));
        head.addView(Ui.spacer(this, 8, 1));
        head.addView(Ui.text(this, "Bug 反馈", 17, Ui.INK, true));
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 12));

        Glass.GlassPanel fieldCard = new Glass.GlassPanel(this);
        fieldCard.style(20, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        EditText field = new EditText(this);
        field.setHint("描述一下遇到的问题，比如点了什么、发生了什么…");
        field.setHintTextColor(Ui.INK3);
        field.setTextColor(Ui.INK);
        field.setTextSize(14.5f);
        field.setBackground(null);
        field.setMinLines(4);
        field.setGravity(Gravity.TOP | Gravity.START);
        field.setPadding(dp(14), dp(12), dp(14), dp(12));
        fieldCard.addView(field, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        col.addView(fieldCard, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 14));

        final Overlay[] holder = new Overlay[1];
        LinearLayout btnRow = Ui.row(this);
        View shareBtn = glassActionButton("分享发送", Ui.GLASS_TINT, Ui.INK, () -> {
            String text = field.getText().toString().trim();
            if (text.isEmpty()) { toast("先写点内容吧"); return; }
            store.addBugReport(text);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_SUBJECT, "妳好AI Bug 反馈");
            intent.putExtra(Intent.EXTRA_TEXT,
                    text + "\n\n— 妳好AI " + updates.currentVersionName()
                            + " (" + updates.currentVersionCode() + ")");
            try {
                startActivity(Intent.createChooser(intent, "发送 Bug 反馈"));
            } catch (Exception ignored) { toast("没有可用的分享应用"); }
            closeOverlay(holder[0]);
        });
        btnRow.addView(shareBtn, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        btnRow.addView(Ui.spacer(this, 10, 1));
        View submitBtn = glassActionButton("提交", Ui.GLASS_TINT_BLUE, Color.WHITE, () -> {
            String text = field.getText().toString().trim();
            if (text.isEmpty()) { toast("先写点内容吧"); return; }
            store.addBugReport(text);
            closeOverlay(holder[0]);
            toast("反馈已收到，谢谢你 🫧");
        });
        btnRow.addView(submitBtn, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        col.addView(btnRow, Ui.lin(Ui.MATCH, Ui.WRAP));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));

        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER);
        lp.leftMargin = dp(22);
        lp.rightMargin = dp(22);
        holder[0] = showPopup(panel, lp, 0.5f, 0.5f, true);
    }

    // ------------------------------------------------------------ 公告
    private void showAnnouncementDialog(UpdateManager.Announcement a) {
        Glass.GlassPanel panel = popupPanel(30);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(22), dp(20), dp(22), dp(18));
        LinearLayout head = Ui.row(this);
        Ui.IconView iv = new Ui.IconView(this, "megaphone");
        iv.color(Ui.ACCENT_DARK);
        head.addView(iv, Ui.lin(dp(23), dp(23)));
        head.addView(Ui.spacer(this, 9, 1));
        TextView title = Ui.text(this,
                a.title == null || a.title.trim().isEmpty() ? "公告" : a.title, 18, Ui.INK, true);
        head.addView(title, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        if (a.updatedAt != null && !a.updatedAt.trim().isEmpty()) {
            col.addView(Ui.spacer(this, 1, 4));
            col.addView(Ui.text(this, formatTime(a.updatedAt), 12, Ui.INK3, false));
        }
        col.addView(Ui.spacer(this, 1, 12));
        ScrollView scroll = new ScrollView(this);
        TextView body = Ui.text(this, a.content, 15, Ui.INK, false);
        body.setLineSpacing(0, 1.55f);
        scroll.addView(body, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        col.addView(scroll, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 16));
        final Overlay[] holder = new Overlay[1];
        col.addView(glassActionButton("知道了", Ui.GLASS_TINT_BLUE, Color.WHITE,
                () -> closeOverlay(holder[0])), Ui.lin(Ui.MATCH, Ui.WRAP));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER);
        lp.leftMargin = dp(26);
        lp.rightMargin = dp(26);
        holder[0] = showPopup(panel, lp, 0.5f, 0.5f, true);
    }

    private void showAnnouncementManual() {
        updates.fetchAnnouncement(new UpdateManager.AnnouncementCallback() {
            @Override public void onResult(UpdateManager.Announcement a) {
                ui.post(() -> {
                    if (a.hasContent()) {
                        showAnnouncementDialog(a);
                    } else {
                        UpdateManager.Announcement cached = updates.cachedAnnouncement();
                        if (cached != null) showAnnouncementDialog(cached);
                        else toast("暂无公告");
                    }
                });
            }
            @Override public void onError(String msg) {
                ui.post(() -> {
                    UpdateManager.Announcement cached = updates.cachedAnnouncement();
                    if (cached != null) showAnnouncementDialog(cached);
                    else toast("暂无公告（网络拉取失败）");
                });
            }
        });
    }

    private String formatTime(String iso) {
        try {
            SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
            Date d = in.parse(iso.replace("Z", ""));
            if (d != null) {
                return new SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.CHINA).format(d);
            }
        } catch (Exception ignored) {}
        return iso;
    }

    // ------------------------------------------------------------ 云更新
    private void afterEnterMain() {
        // 冷启动：先查更新（强制优先），再弹公告（每次进入弹一次），可选更新最后
        try {
        updates.checkUpdate(new UpdateManager.ManifestCallback() {
            @Override public void onResult(UpdateManager.Manifest m) {
                ui.post(() -> {
                    if (m.isForcedFor(updates.currentVersionCode())) {
                        forceMode = true;
                        buildForcePage(m);
                        return;
                    }
                    fetchAnnouncementThenOptional(m);
                });
            }
            @Override public void onError(String msg) {
                // 后端未上线/断网：静默，只尝试公告（失败同样静默）
                ui.post(() -> fetchAnnouncementThenOptional(null));
            }
        });
        } catch (Throwable ignored) {
            // 更新检查失败不影响使用
        }
    }

    private void fetchAnnouncementThenOptional(UpdateManager.Manifest optional) {
        if (announcementShownThisRun) {
            maybeShowOptional(optional);
            return;
        }
        updates.fetchAnnouncement(new UpdateManager.AnnouncementCallback() {
            @Override public void onResult(UpdateManager.Announcement a) {
                ui.post(() -> {
                    if (a.hasContent() && !announcementShownThisRun) {
                        announcementShownThisRun = true;
                        showAnnouncementDialog(a);
                    }
                    maybeShowOptional(optional);
                });
            }
            @Override public void onError(String msg) {
                ui.post(() -> maybeShowOptional(optional));
            }
        });
    }

    private void maybeShowOptional(UpdateManager.Manifest m) {
        if (m == null || forceMode) return;
        if (m.isOptionalFor(updates.currentVersionCode())
                && m.latestVersionCode != store.ignoredVersion()) {
            showOptionalUpdateDialog(m);
        }
    }

    private void checkUpdateManual() {
        toast("正在检查更新…");
        updates.checkUpdate(new UpdateManager.ManifestCallback() {
            @Override public void onResult(UpdateManager.Manifest m) {
                ui.post(() -> {
                    int cur = updates.currentVersionCode();
                    if (m.isForcedFor(cur)) {
                        forceMode = true;
                        buildForcePage(m);
                    } else if (m.isOptionalFor(cur)) {
                        showOptionalUpdateDialog(m);
                    } else {
                        toast("已经是最新版本（" + updates.currentVersionName() + "）");
                    }
                });
            }
            @Override public void onError(String msg) {
                ui.post(() -> toast(msg));
            }
        });
    }

    private void showOptionalUpdateDialog(UpdateManager.Manifest m) {
        Glass.GlassPanel panel = popupPanel(30);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(22), dp(20), dp(22), dp(18));
        LinearLayout head = Ui.row(this);
        Ui.IconView iv = new Ui.IconView(this, "download");
        iv.color(Ui.ACCENT_DARK);
        head.addView(iv, Ui.lin(dp(23), dp(23)));
        head.addView(Ui.spacer(this, 9, 1));
        head.addView(Ui.text(this,
                m.title == null || m.title.isEmpty() ? "发现新版本" : m.title,
                18, Ui.INK, true));
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 6));
        col.addView(Ui.text(this,
                "新版本 " + m.latestVersionName + "（当前 " + updates.currentVersionName() + "）",
                13.5f, Ui.INK2, false));
        if (m.changelog != null && !m.changelog.trim().isEmpty()) {
            col.addView(Ui.spacer(this, 1, 10));
            ScrollView scroll = new ScrollView(this);
            TextView body = Ui.text(this, m.changelog, 14.5f, Ui.INK, false);
            body.setLineSpacing(0, 1.5f);
            scroll.addView(body, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
            col.addView(scroll, Ui.lin(Ui.MATCH, Ui.WRAP));
        }
        col.addView(Ui.spacer(this, 1, 16));
        TextView progressLabel = Ui.text(this, "", 13, Ui.INK2, false);
        progressLabel.setVisibility(View.GONE);
        col.addView(progressLabel);
        View progressBar = buildProgressBar();
        progressBar.setVisibility(View.GONE);
        col.addView(progressBar, Ui.lin(Ui.MATCH, dp(10)));
        col.addView(Ui.spacer(this, 1, 8));

        final Overlay[] holder = new Overlay[1];
        col.addView(glassActionButton("立即更新", Ui.GLASS_TINT_BLUE, Color.WHITE, () -> {
            progressLabel.setVisibility(View.VISIBLE);
            progressBar.setVisibility(View.VISIBLE);
            startDownload(m, progressBar, progressLabel);
        }), Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 10));
        LinearLayout row = Ui.row(this);
        row.addView(glassActionButton("稍后", Ui.GLASS_TINT, Ui.INK,
                () -> closeOverlay(holder[0])), new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        row.addView(Ui.spacer(this, 10, 1));
        row.addView(glassActionButton("忽略此版本", Ui.GLASS_TINT, Ui.INK2, () -> {
            store.setIgnoredVersion(m.latestVersionCode);
            closeOverlay(holder[0]);
            toast("已忽略 " + m.latestVersionName + "，手动检查仍可更新");
        }), new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        col.addView(row, Ui.lin(Ui.MATCH, Ui.WRAP));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER);
        lp.leftMargin = dp(26);
        lp.rightMargin = dp(26);
        holder[0] = showPopup(panel, lp, 0.5f, 0.5f, true);
    }

    private View buildProgressBar() {
        FrameLayout track = new FrameLayout(this);
        GradientDrawable td = new GradientDrawable();
        td.setCornerRadius(dp(5));
        td.setColor(0x1F1A1D21);
        track.setBackground(td);
        View fill = new View(this);
        GradientDrawable fd = new GradientDrawable();
        fd.setCornerRadius(dp(5));
        fd.setColor(Ui.ACCENT);
        fill.setBackground(fd);
        track.addView(fill, Ui.frame(0, Ui.MATCH, Gravity.START));
        track.setTag(fill);
        return track;
    }

    private void setProgress(View bar, int percent) {
        View fill = (View) bar.getTag();
        bar.post(() -> {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) fill.getLayoutParams();
            lp.width = (int) (bar.getWidth() * percent / 100f);
            fill.setLayoutParams(lp);
        });
    }

    private void startDownload(UpdateManager.Manifest m, View progressBar, TextView progressLabel) {
        if (!updates.canInstall()) {
            progressLabel.setText("需要先允许「安装未知应用」，已为你打开系统设置，允许后回来再点更新。");
            updates.requestInstallPermission(this);
            return;
        }
        progressLabel.setText("正在下载… 0%");
        updates.downloadApk(m, new UpdateManager.DownloadCallback() {
            @Override public void onProgress(int percent, long done, long total) {
                ui.post(() -> {
                    setProgress(progressBar, percent);
                    progressLabel.setText("正在下载… " + percent + "%");
                });
            }
            @Override public void onReady(java.io.File apk) {
                ui.post(() -> {
                    progressLabel.setText("下载完成，正在打开安装器…");
                    try {
                        updates.installApk(A.this, apk);
                    } catch (Exception e) {
                        progressLabel.setText("打开安装器失败，请重试。");
                    }
                });
            }
            @Override public void onError(String humanMessage) {
                ui.post(() -> progressLabel.setText(humanMessage + " 点「立即更新」可重试。"));
            }
        });
    }


    // ------------------------------------------------------------ 账号登录/注册
    private boolean registerMode = false;

    private final class TurnstileBridge {
        private final VerifyBox box;
        TurnstileBridge(VerifyBox box) { this.box = box; }
        @JavascriptInterface public void onToken(String token) {
            ui.post(() -> box.onTurnstileToken(token));
        }
        @JavascriptInterface public void onReady() {
            ui.post(box::onTurnstileReady);
        }
        @JavascriptInterface public void onExpired() {
            ui.post(box::onTurnstileExpired);
        }
        @JavascriptInterface public void onError(String kind) {
            ui.post(() -> box.onTurnstileError(kind == null ? "load" : kind));
        }
    }

    /**
     * 人机验证组件：优先 Turnstile（服务器托管页，JS 桥回传 token）；
     * 老 WebView 加载不了时，8 秒无就绪回调或 JS/网络错误自动切备用通道——
     * ALTCHA 式 proof-of-work：服务器签发签名挑战，本地算 SHA-256 找 nonce，
     * 服务器验签+验算+防重放后发一次性通过标记。状态条也可手动切换。
     */
    private final class VerifyBox {
        final LinearLayout root;
        private final WebView web;
        private final TextView status;
        private final LinearLayout fallbackPanel;
        private final TextView powProgress;
        private final View powRetryBtn;
        private final java.util.function.Consumer<String> onToken;
        private final Runnable onExpired;
        private final boolean allowSkip;
        private View skipBtn;
        private TextView skipLabel;
        private int skipCountdown = 0;
        private boolean skipBusy = false;
        private final Runnable skipTick = new Runnable() {
            @Override public void run() {
                if (destroyed) return;
                if (skipCountdown > 0) {
                    skipCountdown--;
                    updateSkipBtn();
                    if (skipCountdown > 0) ui.postDelayed(this, 1000);
                }
            }
        };
        private boolean ready = false;
        private boolean tokenDone = false;
        private boolean fallbackMode = false;
        private boolean destroyed = false;
        private boolean wasAttached = false;
        private int powGen = 0;
        private String lastToken = "";
        private final Runnable timeoutRunnable = () -> {
            if (destroyed || ready || tokenDone || fallbackMode) return;
            Diag.record(A.this, "Turnstile加载超时",
                    "8秒无就绪回调，自动切本地PoW验证");
            showFallback(true);
        };
        private final Runnable[] poll = new Runnable[1];

        VerifyBox(java.util.function.Consumer<String> onToken, Runnable onExpired) {
            this(onToken, onExpired, false);
        }

        VerifyBox(java.util.function.Consumer<String> onToken, Runnable onExpired,
                  boolean allowSkip) {
            this.onToken = onToken;
            this.onExpired = onExpired;
            this.allowSkip = allowSkip;
            root = Ui.column(A.this);
            web = new WebView(A.this);
            web.setBackgroundColor(Color.TRANSPARENT);
            WebSettings settings = web.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setDatabaseEnabled(true);
            // 老 WebView 兼容：混合内容兼容模式、缓存默认、UA 带应用标识
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
            settings.setCacheMode(WebSettings.LOAD_DEFAULT);
            String ua = settings.getUserAgentString();
            if (ua != null && !ua.contains("NihaoAI")) {
                settings.setUserAgentString(ua + " NihaoAI/1.3.6");
            }
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setJavaScriptCanOpenWindowsAutomatically(false);
            settings.setSupportMultipleWindows(false);
            settings.setUseWideViewPort(true);
            settings.setLoadWithOverviewMode(true);
            settings.setTextZoom(100);
            web.setVerticalScrollBarEnabled(false);
            web.setHorizontalScrollBarEnabled(false);
            web.addJavascriptInterface(new TurnstileBridge(this), "Android");
            final String serverHost = Uri.parse(store.serverBase()).getHost();
            web.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(
                        WebView view, WebResourceRequest request) {
                    String host = request.getUrl().getHost();
                    return !(serverHost != null && serverHost.equals(host))
                            && !"challenges.cloudflare.com".equals(host);
                }
                @Override public void onReceivedError(WebView view,
                        WebResourceRequest request, WebResourceError error) {
                    String detail = (request != null && request.getUrl() != null
                            ? request.getUrl().getHost() : "?")
                            + " code=" + (error != null ? error.getErrorCode() : 0)
                            + " " + (error != null ? error.getDescription() : "");
                    Diag.record(A.this, "Turnstile资源加载失败", detail);
                    if (request != null && request.isForMainFrame()) {
                        onTurnstileError("net:" + detail);
                    }
                }
                @Override public void onReceivedHttpError(WebView view,
                        WebResourceRequest request, WebResourceResponse response) {
                    if (request != null && request.isForMainFrame()) {
                        Diag.record(A.this, "Turnstile页面HTTP错误",
                                "status=" + (response != null
                                        ? response.getStatusCode() : 0));
                        onTurnstileError("http:"
                                + (response != null ? response.getStatusCode() : 0));
                    }
                }
                @Override public void onReceivedSslError(WebView view,
                        SslErrorHandler handler, SslError error) {
                    if (handler != null) handler.cancel();
                    Diag.record(A.this, "Turnstile SSL错误",
                            "code=" + (error != null ? error.getPrimaryError() : 0));
                    onTurnstileError("ssl");
                }
            });
            FrameLayout webWrap = new FrameLayout(A.this);
            webWrap.addView(web, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.CENTER));
            root.addView(webWrap, Ui.lin(Ui.MATCH, Ui.WRAP));

            status = Ui.text(A.this, "人机验证加载中… 加载不了点这里用本地验证",
                    12.5f, Ui.ACCENT_DARK, true);
            status.setGravity(Gravity.CENTER);
            status.setPadding(dp(8), dp(4), dp(8), dp(8));
            status.setOnClickListener(v -> {
                if (!tokenDone && !fallbackMode) showFallback(true);
            });
            root.addView(status, Ui.lin(Ui.MATCH, Ui.WRAP));

            fallbackPanel = Ui.column(A.this);
            fallbackPanel.setPadding(dp(14), dp(4), dp(14), dp(12));
            fallbackPanel.setVisibility(View.GONE);
            TextView title = Ui.text(A.this, "本地验证（备用通道）", 14, Ui.INK, true);
            fallbackPanel.addView(title, Ui.lin(Ui.MATCH, Ui.WRAP));
            fallbackPanel.addView(Ui.spacer(A.this, 1, 4));
            TextView desc = Ui.text(A.this,
                    "人机验证框加载不了时用这个：手机本地算一道数学题证明是真人，"
                            + "约 1-3 秒，不用答题。", 12.5f, Ui.INK2, false);
            desc.setLineSpacing(0, 1.45f);
            fallbackPanel.addView(desc, Ui.lin(Ui.MATCH, Ui.WRAP));
            fallbackPanel.addView(Ui.spacer(A.this, 1, 8));
            powProgress = Ui.text(A.this, "正在本地验证…", 13.5f, Ui.INK, true);
            fallbackPanel.addView(powProgress, Ui.lin(Ui.MATCH, Ui.WRAP));
            fallbackPanel.addView(Ui.spacer(A.this, 1, 8));
            powRetryBtn = glassActionButton("重新本地验证", Ui.GLASS_TINT_BLUE,
                    Color.WHITE, () -> startPow(0));
            powRetryBtn.setVisibility(View.GONE);
            fallbackPanel.addView(powRetryBtn, Ui.lin(Ui.MATCH, Ui.WRAP));
            TextView backLink = Ui.text(A.this, "切回人机验证框重试", 12.5f,
                    Ui.ACCENT_DARK, true);
            backLink.setGravity(Gravity.CENTER);
            backLink.setPadding(0, dp(8), 0, 0);
            backLink.setOnClickListener(v -> {
                fallbackMode = false;
                powGen++;
                fallbackPanel.setVisibility(View.GONE);
                status.setVisibility(View.VISIBLE);
                status.setText("人机验证加载中… 加载不了点这里用本地验证");
                ready = false;
                web.setVisibility(View.VISIBLE);
                web.reload();
                armTimeout();
                Glass.requestCapture(root);
            });
            fallbackPanel.addView(backLink, Ui.lin(Ui.MATCH, Ui.WRAP));
            root.addView(fallbackPanel, Ui.lin(Ui.MATCH, Ui.WRAP));

            if (allowSkip) {
                // 低版专属：跳过验证（服务器校验，同 IP+设备 30 秒一次）
                root.addView(Ui.spacer(A.this, 1, 4));
                skipBtn = glassActionButton("跳过验证", Ui.GLASS_TINT, Ui.INK,
                        this::requestSkip);
                skipLabel = findLabel(skipBtn);
                root.addView(skipBtn, Ui.lin(Ui.MATCH, Ui.WRAP));
                TextView skipHint = Ui.text(A.this,
                        "验证加载不了可跳过，每 30 秒可跳过一次", 12f, Ui.INK3, false);
                skipHint.setGravity(Gravity.CENTER);
                skipHint.setPadding(0, dp(5), 0, dp(6));
                root.addView(skipHint, Ui.lin(Ui.MATCH, Ui.WRAP));
            }

            web.loadUrl(store.serverBase() + "/turnstile");
            armTimeout();
            // 兜底轮询：JS 桥回调丢失时从页面变量同步 token/状态
            poll[0] = () -> {
                if (destroyed) return;
                if (root.isAttachedToWindow()) wasAttached = true;
                else if (wasAttached) return;
                if (!fallbackMode && !tokenDone) {
                    web.evaluateJavascript(
                            "(window.__nhState||'')+'|'+(window.__nhToken||'')", v -> {
                        if (destroyed || fallbackMode || tokenDone) return;
                        String t = v == null ? "" : v.replace("\"", "").trim();
                        int bar = t.indexOf('|');
                        if (bar < 0) return;
                        String state = t.substring(0, bar);
                        String token = t.substring(bar + 1);
                        if (!token.isEmpty() && !"null".equals(token)
                                && !token.equals(lastToken)) {
                            lastToken = token;
                            onTurnstileToken(token);
                        } else if ("ready".equals(state) || "done".equals(state)) {
                            onTurnstileReady();
                        } else if (state.startsWith("error:")) {
                            onTurnstileError(state.substring(6));
                        }
                    });
                }
                ui.postDelayed(poll[0], 800);
            };
            ui.postDelayed(poll[0], 1200);
        }

        private void armTimeout() {
            ui.removeCallbacks(timeoutRunnable);
            ui.postDelayed(timeoutRunnable, 8000);
        }

        void onTurnstileReady() {
            if (destroyed || fallbackMode || tokenDone) return;
            ready = true;
            ui.removeCallbacks(timeoutRunnable);
            status.setText("点上方方框完成验证 · 加载不了点这里用本地验证");
        }

        void onTurnstileToken(String token) {
            if (destroyed || token == null || token.isEmpty()) return;
            tokenDone = true;
            lastToken = token;
            powGen++;
            ui.removeCallbacks(timeoutRunnable);
            fallbackPanel.setVisibility(View.GONE);
            status.setVisibility(View.VISIBLE);
            status.setText("验证通过 ✓");
            onToken.accept(token);
        }

        void onTurnstileExpired() {
            if (destroyed || fallbackMode) return;
            tokenDone = false;
            lastToken = "";
            ready = false;
            status.setText("验证已过期，重新点方框 · 或点这里用本地验证");
            armTimeout();
            onExpired.run();
        }

        void onTurnstileError(String kind) {
            if (destroyed || fallbackMode || tokenDone) return;
            Diag.record(A.this, "Turnstile JS错误", String.valueOf(kind));
            showFallback(true);
        }

        private void updateSkipBtn() {
            if (skipBtn == null) return;
            boolean enabled = !skipBusy && skipCountdown <= 0 && !tokenDone;
            skipBtn.setEnabled(enabled);
            skipBtn.setAlpha(enabled ? 1f : 0.55f);
            if (skipLabel != null) {
                skipLabel.setText(skipBusy ? "正在跳过…"
                        : skipCountdown > 0 ? "跳过验证（" + skipCountdown + " 秒）"
                        : "跳过验证");
            }
        }

        /** 向服务器申请跳过令牌；超频按服务器返回秒数倒计时。 */
        void requestSkip() {
            if (destroyed || tokenDone || skipBusy || skipCountdown > 0) return;
            skipBusy = true;
            updateSkipBtn();
            new Thread(() -> {
                AuthClient.Result r = AuthClient.captchaSkip(store);
                ui.post(() -> {
                    if (destroyed) return;
                    skipBusy = false;
                    if (r.ok && !r.token.isEmpty()) {
                        powGen++;
                        ui.removeCallbacks(timeoutRunnable);
                        fallbackPanel.setVisibility(View.GONE);
                        web.setVisibility(View.GONE);
                        status.setVisibility(View.VISIBLE);
                        status.setText("已跳过验证 ✓");
                        tokenDone = true;
                        lastToken = r.token;
                        updateSkipBtn();
                        onToken.accept(r.token);
                    } else {
                        if (r.retryAfter > 0) {
                            skipCountdown = r.retryAfter;
                            ui.removeCallbacks(skipTick);
                            ui.postDelayed(skipTick, 1000);
                        }
                        status.setVisibility(View.VISIBLE);
                        status.setText(r.message.isEmpty()
                                ? "跳过验证失败，请重试" : r.message);
                        Diag.record(A.this, "跳过验证失败", r.message);
                        updateSkipBtn();
                    }
                    Glass.requestCapture(root);
                });
            }, "captcha-skip").start();
        }

        /** 切到备用 PoW 通道并立即开始算。 */
        void showFallback(boolean autoStart) {
            if (destroyed || tokenDone) return;
            fallbackMode = true;
            ui.removeCallbacks(timeoutRunnable);
            web.setVisibility(View.GONE);
            status.setVisibility(View.GONE);
            fallbackPanel.setVisibility(View.VISIBLE);
            Glass.requestCapture(root);
            if (autoStart) startPow(0);
        }

        void startPow(int difficultyRequest) {
            if (destroyed || tokenDone) return;
            fallbackMode = true;
            fallbackPanel.setVisibility(View.VISIBLE);
            powRetryBtn.setVisibility(View.GONE);
            powProgress.setText("正在向服务器取验证题…");
            final int gen = ++powGen;
            new Thread(() -> {
                AuthClient.Result ch = AuthClient.captchaChallenge(store, difficultyRequest);
                if (gen != powGen || destroyed) return;
                if (!ch.ok || ch.captchaId.isEmpty() || ch.salt.isEmpty()) {
                    ui.post(() -> powFail(gen,
                            ch.message.isEmpty() ? "取验证题失败，请重试" : ch.message));
                    return;
                }
                ui.post(() -> {
                    if (gen == powGen && !destroyed) {
                        powProgress.setText("正在本地验证… 约 1-3 秒");
                    }
                });
                long started = System.currentTimeMillis();
                long nonce = solvePow(ch.salt, ch.difficulty, gen, started);
                if (gen != powGen || destroyed) return;
                if (nonce < 0) {
                    // 算太久：自动降难度换新题重试（服务器有难度下限）
                    if (ch.difficulty > 17) {
                        ui.post(() -> {
                            if (gen == powGen && !destroyed) {
                                powProgress.setText("这台手机算得慢，降难度重试…");
                            }
                        });
                        ui.postDelayed(() -> {
                            if (gen == powGen && !destroyed && !tokenDone) {
                                startPow(Math.max(17, ch.difficulty - 2));
                            }
                        }, 300);
                    } else {
                        ui.post(() -> powFail(gen, "本地验证超时，请重试"));
                    }
                    return;
                }
                AuthClient.Result vr = AuthClient.captchaVerify(
                        store, ch.captchaId, nonce, ch.signature);
                if (gen != powGen || destroyed) return;
                if (vr.ok && !vr.token.isEmpty()) {
                    ui.post(() -> {
                        if (gen != powGen || destroyed) return;
                        powProgress.setText("本地验证通过 ✓");
                        onTurnstileToken(vr.token);
                    });
                } else {
                    ui.post(() -> powFail(gen,
                            vr.message.isEmpty() ? "本地验证未通过，请重试" : vr.message));
                }
            }, "pow-verify").start();
        }

        private void powFail(int gen, String message) {
            if (destroyed || gen != powGen || tokenDone) return;
            Diag.record(A.this, "备用PoW验证失败", message);
            powProgress.setText(message);
            powRetryBtn.setVisibility(View.VISIBLE);
            Glass.requestCapture(root);
        }

        /** 找 nonce 使 SHA-256(salt:nonce) 前导零比特数 >= difficulty；超时返回 -1。 */
        private long solvePow(String salt, int difficulty, int gen, long started) {
            try {
                java.security.MessageDigest md =
                        java.security.MessageDigest.getInstance("SHA-256");
                byte[] prefix = (salt + ":").getBytes(StandardCharsets.UTF_8);
                byte[] buf = new byte[prefix.length + 20];
                System.arraycopy(prefix, 0, buf, 0, prefix.length);
                long nonce = 0;
                long lastReport = started;
                while (gen == powGen && !destroyed) {
                    // nonce 十进制写入 buf 尾部
                    long n = nonce;
                    int digits = 1;
                    for (long t = n; t >= 10; t /= 10) digits++;
                    int len = prefix.length + digits;
                    for (int i = len - 1; i >= prefix.length; i--) {
                        buf[i] = (byte) ('0' + (n % 10));
                        n /= 10;
                    }
                    md.update(buf, 0, len);
                    byte[] digest = md.digest();
                    int bits = 0;
                    for (byte b : digest) {
                        if (b == 0) { bits += 8; continue; }
                        bits += Integer.numberOfLeadingZeros(b & 0xFF) - 24;
                        break;
                    }
                    if (bits >= difficulty) return nonce;
                    nonce++;
                    if ((nonce & 0x3FFFF) == 0) {
                        long now = System.currentTimeMillis();
                        if (now - started > 12000) return -1;
                        if (now - lastReport > 800) {
                            lastReport = now;
                            final long done = nonce;
                            ui.post(() -> {
                                if (gen == powGen && !destroyed && !tokenDone) {
                                    powProgress.setText("正在本地验证… 已算 "
                                            + (done / 10000) + " 万次");
                                }
                            });
                        }
                    }
                }
            } catch (Exception e) {
                Diag.record(A.this, "PoW计算异常",
                        e.getClass().getName() + ": " + e.getMessage());
            }
            return -1;
        }

        /** 提交失败后刷新：备用通道换新题，Turnstile 刷新方框。 */
        void reload() {
            if (destroyed) return;
            tokenDone = false;
            lastToken = "";
            updateSkipBtn();
            if (fallbackMode) {
                startPow(0);
            } else {
                ready = false;
                status.setVisibility(View.VISIBLE);
                status.setText("人机验证加载中… 加载不了点这里用本地验证");
                web.reload();
                armTimeout();
            }
        }

        void destroy() {
            destroyed = true;
            powGen++;
            ui.removeCallbacks(timeoutRunnable);
            ui.removeCallbacks(skipTick);
            if (poll[0] != null) ui.removeCallbacks(poll[0]);
            web.destroy();
        }
    }

    private VerifyBox createVerifyBox(java.util.function.Consumer<String> onToken,
                                      Runnable onExpired) {
        return new VerifyBox(onToken, onExpired);
    }

    private VerifyBox createVerifyBox(java.util.function.Consumer<String> onToken,
                                      Runnable onExpired, boolean allowSkip) {
        return new VerifyBox(onToken, onExpired, allowSkip);
    }

    private void buildLoginPage() {
        overlays.clear();
        registerMode = false;
        root = new Glass.GlassHostLayout(this);
        root.setBackgroundColor(Ui.BG);
        root.addView(new Ui.BackgroundView(this), Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        overlayLayer = new FrameLayout(this);

        LinearLayout col = Ui.column(this);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(24), dp(36), dp(24), dp(28));

        Glass.GlassPanel iconBubble = new Glass.GlassPanel(this);
        iconBubble.style(999, 0x66FFFFFF, 52, 2.4f, 0.4f);
        iconBubble.shadowDp = 10;
        Ui.IconView drop = new Ui.IconView(this, "drop");
        drop.color(Ui.ACCENT_DARK);
        drop.strokeDp = 1.6f;
        iconBubble.addView(drop, Ui.frame(dp(44), dp(44), Gravity.CENTER));
        col.addView(iconBubble, Ui.lin(dp(88), dp(88)));
        col.addView(Ui.spacer(this, 1, 16));
        col.addView(Ui.text(this, "妳好AI", 28, Ui.INK, true));
        col.addView(Ui.spacer(this, 1, 6));
        TextView subtitle = Ui.text(this, "登录后继续使用", 14.5f, Ui.INK2, false);
        col.addView(subtitle);
        col.addView(Ui.spacer(this, 1, 20));

        Glass.GlassPanel card = new Glass.GlassPanel(this);
        card.style(30, 0xB8FFFFFF, 70, 3.2f, 0.4f);
        card.shadowDp = 10;
        LinearLayout form = Ui.column(this);
        form.setPadding(dp(20), dp(18), dp(20), dp(18));

        // 登录 / 注册切换
        LinearLayout tabs = Ui.row(this);
        final Glass.GlassPanel[] tabBtns = new Glass.GlassPanel[2];
        String[] tabNames = {"登录", "注册"};
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            Glass.GlassPanel b = new Glass.GlassPanel(this);
            b.style(999, Ui.GLASS_TINT_SOFT, 34, 2f, 0.45f);
            TextView tv = Ui.text(this, tabNames[i], 15, Ui.INK, true);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(0, dp(11), 0, dp(11));
            b.addView(tv, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
            b.enableJellyPress();
            tabBtns[i] = b;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Ui.WRAP, 1f);
            if (i > 0) lp.leftMargin = dp(8);
            tabs.addView(b, lp);
        }
        form.addView(tabs, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 16));

        EditText userField = settingsField("", false);
        userField.setHint("3-20 位字母/数字/中文");
        userField.setHintTextColor(Ui.INK3);
        form.addView(fieldCard("用户名", userField), Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 12));

        EditText passField = settingsField("", true);
        passField.setHint("6-64 位密码");
        passField.setHintTextColor(Ui.INK3);
        form.addView(fieldCard("密码", passField), Ui.lin(Ui.MATCH, Ui.WRAP));

        LinearLayout confirmWrap = Ui.column(this);
        confirmWrap.addView(Ui.spacer(this, 1, 12));
        EditText confirmField = settingsField("", true);
        confirmField.setHint("再输入一次密码");
        confirmField.setHintTextColor(Ui.INK3);
        confirmWrap.addView(fieldCard("确认密码", confirmField), Ui.lin(Ui.MATCH, Ui.WRAP));
        confirmWrap.setVisibility(View.GONE);
        form.addView(confirmWrap, Ui.lin(Ui.MATCH, Ui.WRAP));

        // 注册年龄验证：滑动条 + 数字框同步，未满 18 岁不可注册（服务器再校验）
        final int[] ageValue = {18};
        final boolean[] ageSyncing = {false};
        final View[] submitHolder = new View[1];
        LinearLayout ageWrap = Ui.column(this);
        ageWrap.addView(Ui.spacer(this, 1, 14));
        LinearLayout ageHead = Ui.row(this);
        ageHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView ageLabel = Ui.text(this, "年龄", 13, Ui.INK2, true);
        ageHead.addView(ageLabel, new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        EditText ageField = settingsField("18", false);
        ageField.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        ageField.setGravity(Gravity.CENTER);
        ageField.setHint("年龄");
        ageField.setHintTextColor(Ui.INK3);
        Glass.GlassPanel ageFieldCard = new Glass.GlassPanel(this);
        ageFieldCard.style(16, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        ageFieldCard.addView(ageField, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        ageHead.addView(ageFieldCard, Ui.lin(dp(76), Ui.WRAP));
        TextView ageUnit = Ui.text(this, " 岁", 13, Ui.INK2, true);
        ageHead.addView(ageUnit, Ui.lin(Ui.WRAP, Ui.WRAP));
        ageWrap.addView(ageHead, Ui.lin(Ui.MATCH, Ui.WRAP));
        TextView ageHint = Ui.text(this, "滑动或输入你的年龄，未满 18 岁不可注册", 12.5f, Ui.INK3, false);
        ageWrap.addView(ageHint, Ui.lin(Ui.MATCH, Ui.WRAP));
        final SliderView[] ageSliderHolder = new SliderView[1];
        Runnable updateAgeState = () -> {
            boolean under = ageValue[0] < 18;
            ageHint.setText(under ? "未满 18 岁不可注册"
                    : "滑动或输入你的年龄，未满 18 岁不可注册");
            ageHint.setTextColor(under ? Ui.DANGER : Ui.INK3);
            if (submitHolder[0] != null) {
                boolean blocked = registerMode && under;
                submitHolder[0].setEnabled(!blocked);
                submitHolder[0].setAlpha(blocked ? 0.45f : 1f);
            }
        };
        SliderView ageSlider = new SliderView(0, 100, 18, v -> {
            int a = (int) Math.round(v);
            ageValue[0] = a;
            if (!ageSyncing[0]) {
                ageSyncing[0] = true;
                ageField.setText(String.valueOf(a));
                ageField.setSelection(ageField.getText().length());
                ageSyncing[0] = false;
            }
            updateAgeState.run();
        });
        ageSliderHolder[0] = ageSlider;
        ageWrap.addView(ageSlider, Ui.lin(Ui.MATCH, dp(46)));
        ageField.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                if (ageSyncing[0]) return;
                String t = e.toString().trim();
                int a = 0;
                try { a = t.isEmpty() ? 0 : Integer.parseInt(t); }
                catch (NumberFormatException ex) { a = 0; }
                if (a > 100) a = 100;
                ageValue[0] = a;
                ageSyncing[0] = true;
                ageSliderHolder[0].setValue(a, false);
                ageSyncing[0] = false;
                updateAgeState.run();
            }
        });
        ageWrap.setVisibility(View.GONE);
        form.addView(ageWrap, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 14));

        TextView errorText = Ui.text(this, "", 13.5f, Ui.DANGER, true);
        errorText.setVisibility(View.GONE);
        form.addView(errorText, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 6));

        View submitBtn = glassActionButton("登录", Ui.GLASS_TINT_BLUE, Color.WHITE, () -> {
            String username = userField.getText().toString().trim();
            String password = passField.getText().toString();
            String error = null;
            if (username.length() < 3) error = "用户名至少 3 位";
            else if (password.length() < 6) error = "密码至少 6 位";
            else if (registerMode && !password.equals(confirmField.getText().toString())) {
                error = "两次输入的密码不一致";
            } else if (registerMode && ageValue[0] < 18) {
                error = "未满 18 岁不可注册";
            }
            if (error != null) {
                errorText.setText(error);
                errorText.setVisibility(View.VISIBLE);
                return;
            }
            errorText.setVisibility(View.GONE);
            View btn = submitHolder[0];
            btn.setEnabled(false);
            btn.setAlpha(0.55f);
            TextView btnLabel = findLabel(btn);
            if (btnLabel != null) btnLabel.setText("处理中…");
            final boolean isRegister = registerMode;
            new Thread(() -> {
                AuthClient.Result r = isRegister
                        ? AuthClient.register(store, username, password, ageValue[0])
                        : AuthClient.login(store, username, password);
                ui.post(() -> {
                    if (r.ok && !r.token.isEmpty()) {
                        store.setAccount(r.username.isEmpty() ? username : r.username, r.token);
                        buildMain();
                        afterEnterMain();
                        toast(isRegister ? "注册成功，欢迎使用妳好AI" : "欢迎回来，" + store.username());
                    } else {
                        errorText.setText(r.message.isEmpty() ? "请求失败，请重试" : r.message);
                        errorText.setVisibility(View.VISIBLE);
                        btn.setEnabled(true);
                        btn.setAlpha(1f);
                        updateAgeState.run();
                        if (btnLabel != null) btnLabel.setText(isRegister ? "注册" : "登录");
                    }
                });
            }, "auth").start();
        });
        submitHolder[0] = submitBtn;
        form.addView(submitBtn, Ui.lin(Ui.MATCH, Ui.WRAP));
        form.addView(Ui.spacer(this, 1, 12));

        TextView switchHint = Ui.text(this, "没有账号？去注册", 14, Ui.ACCENT_DARK, true);
        switchHint.setGravity(Gravity.CENTER);
        switchHint.setPadding(0, dp(6), 0, dp(2));
        form.addView(switchHint, Ui.lin(Ui.MATCH, Ui.WRAP));

        Runnable refreshMode = () -> {
            for (int i = 0; i < 2; i++) {
                boolean active = (i == 1) == registerMode;
                tabBtns[i].tintColor = active ? Ui.GLASS_TINT_BLUE : Ui.GLASS_TINT_SOFT;
                TextView tv = findLabel(tabBtns[i]);
                if (tv != null) tv.setTextColor(active ? Color.WHITE : Ui.INK);
                tabBtns[i].invalidate();
            }
            confirmWrap.setVisibility(registerMode ? View.VISIBLE : View.GONE);
            ageWrap.setVisibility(registerMode ? View.VISIBLE : View.GONE);
            updateAgeState.run();
            subtitle.setText(registerMode ? "注册一个账号，开始使用" : "登录后继续使用");
            TextView btnLabel = findLabel(submitBtn);
            if (btnLabel != null) btnLabel.setText(registerMode ? "注册" : "登录");
            switchHint.setText(registerMode ? "已有账号？去登录" : "没有账号？去注册");
            errorText.setVisibility(View.GONE);
            Glass.requestCapture(root);
        };
        tabBtns[0].setOnClickListener(v -> { registerMode = false; refreshMode.run(); });
        tabBtns[1].setOnClickListener(v -> { registerMode = true; refreshMode.run(); });
        switchHint.setOnClickListener(v -> { registerMode = !registerMode; refreshMode.run(); });
        refreshMode.run();

        card.addView(form, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        col.addView(card, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 14));
        TextView foot = Ui.text(this, "注册需年满 18 岁，填好账号密码即可", 12.5f, Ui.INK3, false);
        foot.setGravity(Gravity.CENTER);
        col.addView(foot, Ui.lin(Ui.MATCH, Ui.WRAP));

        ScrollView pageScroll = new ScrollView(this);
        pageScroll.setFillViewport(true);
        pageScroll.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        root.addView(pageScroll, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        root.addView(overlayLayer, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            topInset = insets.getInsets(WindowInsets.Type.statusBars()).top;
            bottomInset = Math.max(
                    insets.getInsets(WindowInsets.Type.navigationBars()).bottom,
                    insets.getInsets(WindowInsets.Type.ime()).bottom);
            col.setPadding(dp(24), topInset + dp(28), dp(24), bottomInset + dp(24));
            return insets;
        });
        setContentView(root);
        applySystemBarsSafely();
        root.requestCapture();
        iconBubble.setMaterialize(0f);
        iconBubble.setScaleX(0.7f);
        iconBubble.setScaleY(0.7f);
        Glass.animate(0, 1, 300, 18, x -> {
            float t = (float) x;
            iconBubble.setMaterialize(Math.min(1f, t));
            float s = 0.7f + 0.3f * t;
            iconBubble.setScaleX(s);
            iconBubble.setScaleY(s);
        }, null);
    }

    private void doLogout() {
        if (generating) { ai.cancel(); finishGeneration(true); }
        new Thread(() -> {
            AuthClient.logout(store);
            ui.post(() -> {
                store.clearAccount();
                conversations = new ArrayList<>();
                current = null;
                buildLoginPage();
                checkUpdateOnLogin();
                toast("已退出登录");
            });
        }, "auth-logout").start();
    }

    /** 异常弹窗：检测到异常，请您完成人机验证；通过后自动继续发送。 */
    private void showVerifyDialog(java.util.concurrent.CountDownLatch latch, boolean[] result) {
        if (overlayLayer == null) { latch.countDown(); return; }
        Glass.GlassPanel panel = popupPanel(30);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(22), dp(20), dp(22), dp(18));
        LinearLayout head = Ui.row(this);
        Ui.IconView iv = new Ui.IconView(this, "sparkle");
        iv.color(Ui.ACCENT_DARK);
        head.addView(iv, Ui.lin(dp(23), dp(23)));
        head.addView(Ui.spacer(this, 9, 1));
        head.addView(Ui.text(this, "检测到异常", 18, Ui.INK, true));
        col.addView(head, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 8));
        TextView body = Ui.text(this,
                "请您完成人机验证，验证通过后会自动继续发送。", 14.5f, Ui.INK2, false);
        body.setLineSpacing(0, 1.5f);
        col.addView(body, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 14));

        TextView errorText = Ui.text(this, "", 13.5f, Ui.DANGER, true);
        errorText.setVisibility(View.GONE);

        final Overlay[] holder = new Overlay[1];
        final boolean[] finished = {false};
        final VerifyBox[] webHolder = new VerifyBox[1];
        VerifyBox web = createVerifyBox(token -> {
            if (finished[0]) return;
            errorText.setVisibility(View.GONE);
            new Thread(() -> {
                AuthClient.Result r = AuthClient.verify(store, token);
                ui.post(() -> {
                    if (finished[0]) return;
                    if (r.ok) {
                        finished[0] = true;
                        result[0] = true;
                        closeOverlay(holder[0]);
                        if (webHolder[0] != null) webHolder[0].destroy();
                        latch.countDown();
                    } else {
                        errorText.setText(r.message.isEmpty()
                                ? "人机验证未通过，请重试" : r.message);
                        errorText.setVisibility(View.VISIBLE);
                        if (webHolder[0] != null) webHolder[0].reload();
                    }
                });
            }, "auth-verify").start();
        }, () -> { /* 过期/加载失败：用户可等刷新或取消 */ });
        webHolder[0] = web;
        Glass.GlassPanel verifyCard = new Glass.GlassPanel(this);
        verifyCard.style(22, Ui.GLASS_TINT_SOFT, 30, 2f, 0.5f);
        verifyCard.addView(web.root, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        col.addView(verifyCard, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 10));
        col.addView(errorText, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 8));
        col.addView(glassActionButton("取消发送", Ui.GLASS_TINT, Ui.INK, () -> {
            if (finished[0]) return;
            finished[0] = true;
            result[0] = false;
            closeOverlay(holder[0]);
            web.destroy();
            latch.countDown();
        }), Ui.lin(Ui.MATCH, Ui.WRAP));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER);
        lp.leftMargin = dp(26);
        lp.rightMargin = dp(26);
        holder[0] = showPopup(panel, lp, 0.5f, 0.5f, true);
    }

    // ------------------------------------------------------------ 强制更新页
    private void buildForcePage(UpdateManager.Manifest m) {
        overlays.clear();
        root = new Glass.GlassHostLayout(this);
        root.setBackgroundColor(Ui.BG);
        root.addView(new Ui.BackgroundView(this), Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        overlayLayer = new FrameLayout(this);

        LinearLayout col = Ui.column(this);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(28), dp(40), dp(28), dp(32));

        Glass.GlassPanel iconBubble = new Glass.GlassPanel(this);
        iconBubble.style(999, 0x66FFFFFF, 52, 2.4f, 0.4f);
        iconBubble.shadowDp = 10;
        Ui.IconView drop = new Ui.IconView(this, "drop");
        drop.color(Ui.ACCENT_DARK);
        drop.strokeDp = 1.6f;
        iconBubble.addView(drop, Ui.frame(dp(52), dp(52), Gravity.CENTER));
        col.addView(iconBubble, Ui.lin(dp(104), dp(104)));
        col.addView(Ui.spacer(this, 1, 22));
        col.addView(Ui.text(this, "妳好AI需要更新", 26, Ui.INK, true));
        col.addView(Ui.spacer(this, 1, 8));
        TextView ver = Ui.text(this,
                "新版本 " + m.latestVersionName + " · 当前 " + updates.currentVersionName()
                        + "\n旧版本已停止支持，更新后即可继续使用。",
                14.5f, Ui.INK2, false);
        ver.setGravity(Gravity.CENTER);
        ver.setLineSpacing(0, 1.5f);
        col.addView(ver);
        col.addView(Ui.spacer(this, 1, 22));

        if (m.changelog != null && !m.changelog.trim().isEmpty()) {
            Glass.GlassPanel card = new Glass.GlassPanel(this);
            card.style(24, Ui.GLASS_TINT, 44, 2.6f, 0.55f);
            card.shadowDp = 6;
            ScrollView scroll = new ScrollView(this);
            TextView body = Ui.text(this, m.changelog, 14.5f, Ui.INK, false);
            body.setLineSpacing(0, 1.55f);
            body.setPadding(dp(18), dp(14), dp(18), dp(14));
            scroll.addView(body, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
            card.addView(scroll, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
            col.addView(card, Ui.lin(Ui.MATCH, Ui.WRAP));
            col.addView(Ui.spacer(this, 1, 22));
        }

        TextView progressLabel = Ui.text(this, "", 13.5f, Ui.INK2, false);
        progressLabel.setGravity(Gravity.CENTER);
        col.addView(progressLabel, Ui.lin(Ui.MATCH, Ui.WRAP));
        col.addView(Ui.spacer(this, 1, 8));
        View progressBar = buildProgressBar();
        col.addView(progressBar, Ui.lin(Ui.MATCH, dp(10)));
        col.addView(Ui.spacer(this, 1, 18));
        col.addView(glassActionButton("立即更新", Ui.GLASS_TINT_BLUE, Color.WHITE,
                () -> startDownload(m, progressBar, progressLabel)),
                Ui.lin(Ui.MATCH, Ui.WRAP));

        ScrollView pageScroll = new ScrollView(this);
        pageScroll.setFillViewport(true);
        pageScroll.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        root.addView(pageScroll, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        root.addView(overlayLayer, Ui.frame(Ui.MATCH, Ui.MATCH, Gravity.TOP));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            topInset = insets.getInsets(WindowInsets.Type.statusBars()).top;
            bottomInset = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
            col.setPadding(dp(28), topInset + dp(40), dp(28), bottomInset + dp(32));
            return insets;
        });
        setContentView(root);
        applySystemBarsSafely();
        root.requestCapture();
        // 图标物化入场
        iconBubble.setMaterialize(0f);
        iconBubble.setScaleX(0.7f);
        iconBubble.setScaleY(0.7f);
        Glass.animate(0, 1, 300, 18, x -> {
            float t = (float) x;
            iconBubble.setMaterialize(Math.min(1f, t));
            float s = 0.7f + 0.3f * t;
            iconBubble.setScaleX(s);
            iconBubble.setScaleY(s);
        }, null);
    }

    // ------------------------------------------------------------ 模型切换 / 成人版年龄门
    private void applyModelChoice(String key) {
        store.setModelChoice(key);
        if ("adult".equals(key)) {
            // 成人版智能搜索默认关
            store.setWebSearch(false);
            if (searchBtn != null) refreshSearchButton();
        }
        if (modelLabel != null) modelLabel.setText(store.currentModelLabel());
    }

    private void requestAdultModel(Runnable after) {
        requestAdultModel(after, null);
    }

    /** 首次进成人版弹年龄确认：确认后记住并切换；取消不进，保持原模型。 */
    private void requestAdultModel(Runnable after, Runnable onCancel) {
        if (store.adultConfirmed()) {
            applyModelChoice("adult");
            if (after != null) after.run();
            return;
        }
        confirmDialog("成人版 18+",
                "成人版仅供年满 18 周岁的成年人使用，内容包含成人向聊天与创作。"
                        + "\n\n请确认你已满 18 岁。确认后会记住，下次不再弹出。",
                "我已满18岁", () -> {
                    store.setAdultConfirmed(true);
                    applyModelChoice("adult");
                    toast("已切换到成人版 18+");
                    if (after != null) after.run();
                }, onCancel);
    }

    // ------------------------------------------------------------ 通用小件
    private void confirmDialog(String title, String message, String confirmLabel, Runnable onConfirm) {
        confirmDialog(title, message, confirmLabel, onConfirm, null);
    }

    private void confirmDialog(String title, String message, String confirmLabel,
                               Runnable onConfirm, Runnable onCancel) {
        Glass.GlassPanel panel = popupPanel(28);
        LinearLayout col = Ui.column(this);
        col.setPadding(dp(22), dp(20), dp(22), dp(18));
        col.addView(Ui.text(this, title, 17, Ui.INK, true));
        col.addView(Ui.spacer(this, 1, 8));
        TextView body = Ui.text(this, message, 14.5f, Ui.INK2, false);
        body.setLineSpacing(0, 1.5f);
        col.addView(body);
        col.addView(Ui.spacer(this, 1, 18));
        final Overlay[] holder = new Overlay[1];
        LinearLayout row = Ui.row(this);
        row.addView(glassActionButton("取消", Ui.GLASS_TINT, Ui.INK, () -> {
            closeOverlay(holder[0]);
            if (onCancel != null) onCancel.run();
        }), new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        row.addView(Ui.spacer(this, 10, 1));
        row.addView(glassActionButton(confirmLabel, 0xB3FF3B30, Color.WHITE, () -> {
            closeOverlay(holder[0]);
            onConfirm.run();
        }), new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));
        col.addView(row, Ui.lin(Ui.MATCH, Ui.WRAP));
        panel.addView(col, Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.MATCH, Ui.WRAP, Gravity.CENTER);
        lp.leftMargin = dp(30);
        lp.rightMargin = dp(30);
        holder[0] = showPopup(panel, lp, 0.5f, 0.5f, true);
    }

    private Overlay toastOverlay;
    private void toast(String message) {
        if (overlayLayer == null) return;
        if (toastOverlay != null) closeOverlay(toastOverlay);
        Glass.GlassPanel panel = popupPanel(999);
        TextView tv = Ui.text(this, message, 13.5f, Ui.INK, true);
        tv.setPadding(dp(18), dp(11), dp(18), dp(11));
        tv.setGravity(Gravity.CENTER);
        panel.addView(tv, Ui.frame(Ui.WRAP, Ui.WRAP, Gravity.CENTER));
        FrameLayout.LayoutParams lp = Ui.frame(Ui.WRAP, Ui.WRAP,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = bottomInset + dp(118);
        lp.leftMargin = dp(24);
        lp.rightMargin = dp(24);
        toastOverlay = showPopup(panel, lp, 0.5f, 1f, false);
        final Overlay mine = toastOverlay;
        ui.postDelayed(() -> {
            if (toastOverlay == mine) {
                closeOverlay(mine);
                toastOverlay = null;
            }
        }, 2400);
    }

    @Override protected void onPause() {
        super.onPause();
        if (current != null && !forceMode && store != null && store.isLoggedIn()) {
            persistConversations();
        }
    }

    @Override protected void onDestroy() {
        stopTypewriter();
        super.onDestroy();
    }
}
