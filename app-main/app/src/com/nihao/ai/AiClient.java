package com.nihao.ai;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenAI 兼容流式客户端（SSE）。解析 delta.content 与
 * delta.reasoning_content / delta.reasoning（思考流）。
 * 没填 Key 时走演示模式：本地模拟思考流 + 回复，UI 效果立刻可体验。
 */
public final class AiClient {

    // 深度思考 5 档：名称 / 说明 / reasoning_effort / 思考预算 token
    public static final String[] THINK_NAMES = {"关闭", "快速", "标准", "深度", "极深"};
    public static final String[] THINK_DESCS = {
            "直接回答，不展开思考",
            "想一下就答，适合闲聊速答",
            "均衡推理，日常问题推荐",
            "多步推演，适合复杂问题",
            "全力深挖，数学与代码攻坚"};
    public static final String[] THINK_EFFORT = {"none", "low", "medium", "high", "max"};
    public static final int[] THINK_BUDGET = {0, 1024, 4096, 16384, 65536};

    public static final String[] SPEED_NAMES = {"极速", "均衡", "精细"};
    public static final String[] SPEED_DESCS = {
            "文字哗哗上屏，追更式阅读",
            "舒适的打字机节奏",
            "慢慢浮现，逐字品读"};
    public static final int[] SPEED_CPS = {120, 60, 24};

    public interface Callback {
        void onReasoning(String delta);
        void onContent(String delta);
        void onDone();
        default void onError(String humanMessage) {}
        /** code 为失败原因密文（NHERR1.…），可复制发给开发者解密。 */
        default void onError(String humanMessage, String code) { onError(humanMessage); }
        default void onSearching(String query) {}
        default void onFetching(String url) {}
        default void onSources(String sourcesJson) {}
        /** 服务器判定异常（高频请求）：在后台线程调用，弹人机验证，过了返回 true 自动重试。 */
        default boolean onNeedVerify() { return false; }
        /** 登录失效：界面跳回登录页。 */
        default void onUnauthorized() {}
    }

    public volatile String extraSystem = "";
    /** 智能搜索：true 时服务器给模型挂搜索/打开网页工具，模型自己调用。 */
    public volatile boolean webSearch = false;

    private final Store store;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile HttpURLConnection conn;
    private volatile Thread thread;

    public AiClient(Store store) { this.store = store; }

    /** 演示模式仅作兜底：服务器未配置/连不上时自动切换并明确提示。 */
    public volatile boolean lastWasDemo = false;
    public boolean isDemo() { return lastWasDemo; }

    public void cancel() {
        cancelled.set(true);
        HttpURLConnection c = conn;
        if (c != null) c.disconnect();
        Thread t = thread;
        if (t != null) t.interrupt();
    }

    /** history 含本轮用户消息（最后一条）。回调在后台线程，UI 侧自行切主线程。 */
    public void send(List<Store.Message> history, Callback cb) {
        cancelled.set(false);
        thread = new Thread(() -> {
            // 异常验证通过后自动重试一次，用户不用重新发送
            for (int attempt = 0; attempt < 2; attempt++) {
                int result = runRemote(history, cb);
                if (result != RESULT_NEED_VERIFY || cancelled.get()) return;
                if (!cb.onNeedVerify()) {
                    if (!cancelled.get()) {
                        cb.onError("检测到异常，请您完成人机验证后再发送",
                                localCode("need_verify"));
                    }
                    return;
                }
            }
        }, "ai-client");
        thread.start();
    }

    private static final int RESULT_DONE = 0;
    private static final int RESULT_NEED_VERIFY = 1;

    // ------------------------------------------------------------ 真模型
    private int runRemote(List<Store.Message> history, Callback cb) {
        try {
            String base = store.apiBase();
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            // 默认走服务器中转 /api/chat；高级设置填了 OpenAI 兼容 base 时拼 /chat/completions
            String endpoint = base.endsWith("/chat") ? base : base + "/chat/completions";
            URL url = new URL(endpoint);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(180000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (!store.authToken().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + store.authToken());
            }
            conn.setRequestProperty("Accept", "text/event-stream");

            JSONObject body = new JSONObject();
            body.put("model", store.currentModelId());
            body.put("stream", true);
            if (webSearch) body.put("search", true);
            body.put("temperature", store.temperature());
            int think = store.thinkLevel();
            // 滑块选哪档就发哪档，深度版也不再强制抬档
            body.put("reasoning_effort", THINK_EFFORT[think]);
            JSONObject thinking = new JSONObject();
            if (think == 0) {
                thinking.put("type", "disabled");
            } else {
                thinking.put("type", "enabled");
                thinking.put("budget_tokens", THINK_BUDGET[think]);
            }
            body.put("thinking", thinking);

            JSONArray msgs = new JSONArray();
            JSONObject sys = new JSONObject();
            sys.put("role", "system");
            sys.put("content", "回答简洁清晰，"
                    + "善用 Markdown 排版（标题、列表、代码块）。"
                    + (extraSystem == null ? "" : extraSystem));
            msgs.put(sys);
            for (Store.Message m : history) {
                JSONObject o = new JSONObject();
                o.put("role", m.role);
                o.put("content", m.content);
                msgs.put(o);
            }
            body.put("messages", msgs);

            String payload = body.toString();
            try {
                String ts = String.valueOf(System.currentTimeMillis() / 1000L);
                javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
                mac.init(new javax.crypto.spec.SecretKeySpec(
                        store.signingKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                byte[] sig = mac.doFinal(("POST\n" + url.getPath() + "\n" + ts + "\n" + payload).getBytes(StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder();
                for (byte b : sig) hex.append(String.format("%02x", b));
                conn.setRequestProperty("X-App-Timestamp", ts);
                conn.setRequestProperty("X-App-Sign", hex.toString());
            } catch (Exception ignored) { }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload.getBytes(StandardCharsets.UTF_8));
            }

            int code = conn.getResponseCode();
            if (code != 200) {
                String err = readAll(conn.getErrorStream());
                if (isNeedVerify(err)) return RESULT_NEED_VERIFY;
                if (!cancelled.get()) {
                    if (code == 401 && err.contains("need_login")) {
                        cb.onUnauthorized();
                        cb.onError("登录已过期，请重新登录", localCode("need_login"));
                    } else {
                        Diag.record(store.appContext, "聊天HTTP",
                                "HTTP " + code + " model=" + store.modelChoice()
                                + " search=" + webSearch + " 响应:" + err);
                        cb.onError(humanHttpError(code, err), errorCodeOf(err, "http_" + code));
                    }
                }
                return RESULT_DONE;
            }
            lastWasDemo = false;
            boolean[] gotAnyBox = {false};
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (!cancelled.get() && (line = reader.readLine()) != null) {
                    line = line.trim();
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    if (data.equals("[DONE]")) break;
                    try {
                        JSONObject chunk = new JSONObject(data);
                        if (chunk.has("searching")) { cb.onSearching(chunk.optString("searching")); continue; }
                        if (chunk.has("fetching")) { cb.onFetching(chunk.optString("fetching")); continue; }
                        if (chunk.has("sources")) {
                            JSONArray src = chunk.optJSONArray("sources");
                            if (src != null && src.length() > 0) cb.onSources(src.toString());
                            continue;
                        }
                        JSONObject errObj = chunk.optJSONObject("error");
                        if (errObj != null) {
                            Diag.record(store.appContext, "聊天流式错误",
                                    "model=" + store.modelChoice() + " search=" + webSearch
                                    + " 错误:" + errObj.toString());
                            String ec = errObj.optString("code", "");
                            cb.onError("服务器繁忙，当前使用妳好AI人数过多，请稍后再试",
                                    ec.isEmpty() ? localCode("stream_error") : ec);
                            return RESULT_DONE;
                        }
                        JSONArray choices = chunk.optJSONArray("choices");
                        if (choices == null || choices.length() == 0) continue;
                        JSONObject delta = choices.getJSONObject(0).optJSONObject("delta");
                        if (delta == null) continue;
                        String reasoning = delta.optString("reasoning_content", "");
                        if (reasoning.isEmpty()) reasoning = delta.optString("reasoning", "");
                        if (!reasoning.isEmpty()) { gotAnyBox[0] = true; cb.onReasoning(reasoning); }
                        String content = delta.optString("content", "");
                        if (!content.isEmpty()) { gotAnyBox[0] = true; cb.onContent(content); }
                    } catch (Exception ignored) {
                        // 单个 chunk 解析失败不中断整条流
                    }
                }
            }
            if (!cancelled.get()) {
                if (!gotAnyBox[0]) { Diag.record(store.appContext, "聊天空流",
                        "model=" + store.modelChoice() + " search=" + webSearch);
                    cb.onError("服务器繁忙，当前使用妳好AI人数过多，请稍后再试",
                        localCode("empty_stream")); }
                else cb.onDone();
            }
        } catch (Exception e) {
            if (!cancelled.get()) {
                Diag.record(store.appContext, "聊天网络异常",
                        e.getClass().getName() + ": " + e.getMessage()
                        + " model=" + store.modelChoice() + " search=" + webSearch);
                cb.onError("服务器繁忙，当前使用妳好AI人数过多，请稍后再试",
                        localCode("network_" + e.getClass().getSimpleName()));
            }
        } finally {
            conn = null;
        }
        return RESULT_DONE;
    }

    private boolean isNeedVerify(String body) {
        try {
            JSONObject err = new JSONObject(body).optJSONObject("error");
            return err != null && err.optBoolean("need_verify", false);
        } catch (Exception e) {
            return false;
        }
    }

    /** 从服务器错误响应里取密文；没有就生成本地通用码（无密钥，只含类型/时间/模型档）。 */
    private String errorCodeOf(String body, String fallbackType) {
        try {
            JSONObject err = new JSONObject(body).optJSONObject("error");
            if (err != null) {
                String c = err.optString("code", "");
                if (!c.isEmpty()) return c;
            }
        } catch (Exception ignored) {}
        return localCode(fallbackType);
    }

    private String localCode(String type) {
        return "NHERR-LOCAL type=" + type
                + " time=" + new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX",
                        java.util.Locale.CHINA).format(new java.util.Date())
                + " model=" + store.modelChoice()
                + " search=" + webSearch;
    }

    private String humanHttpError(int code, String body) {
        String detail = "";
        try {
            JSONObject o = new JSONObject(body);
            JSONObject err = o.optJSONObject("error");
            if (err != null) detail = err.optString("message", "");
        } catch (Exception ignored) {}
        if (detail.contains("签名") || detail.contains("过期")) return detail;
        return "服务器繁忙，当前使用妳好AI人数过多，请稍后再试";
    }


    private String readAll(InputStream in) {
        if (in == null) return "";
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null && sb.length() < 4000) sb.append(line);
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private void fallbackDemo(List<Store.Message> history, Callback cb, String reason) {
        lastWasDemo = true;
        cb.onContent("> ⚠️ " + reason + "，已自动切换到**演示模式**，下面的回复是本地模拟的。\n\n");
        runDemo(history, cb);
    }

    // ------------------------------------------------------------ 演示模式
    private void runDemo(List<Store.Message> history, Callback cb) {
        String question = "";
        for (int i = history.size() - 1; i >= 0; i--) {
            if ("user".equals(history.get(i).role)) { question = history.get(i).content; break; }
        }
        int think = store.thinkLevel();
        try {
            if (think > 0) {
                String[] steps = {
                        "先理解问题：「" + trim(question, 40) + "」。\n",
                        "拆解关键点，看看需要哪些信息、有哪些角度。\n",
                        think >= 3 ? "多推演几步：比较不同方案的取舍，检查有没有遗漏的前提。\n" : "",
                        think >= 4 ? "再往深挖一层：验证结论在边界情况下是否依然成立。\n" : "",
                        "组织语言，用清晰的结构给出回答。\n"};
                for (String s : steps) {
                    if (s.isEmpty()) continue;
                    if (!emit(cb, s, true, think)) return;
                }
            }
            String reply = demoReply(question);
            if (!emit(cb, reply, false, think)) return;
            if (!cancelled.get()) cb.onDone();
        } catch (InterruptedException ignored) {
            // 被停止生成打断
        }
    }

    /** 逐字吐出，模拟流式。返回 false 表示已取消。 */
    private boolean emit(Callback cb, String text, boolean reasoning, int think)
            throws InterruptedException {
        int chunk = reasoning ? 3 : 2;
        long delay = reasoning ? (think >= 3 ? 26 : 16) : 14;
        for (int i = 0; i < text.length(); i += chunk) {
            if (cancelled.get()) return false;
            String part = text.substring(i, Math.min(text.length(), i + chunk));
            if (reasoning) cb.onReasoning(part); else cb.onContent(part);
            Thread.sleep(delay);
        }
        return true;
    }

    private String demoReply(String q) {
        String topic = trim(q, 30);
        return "你好，我是**妳好AI** 🫧\n\n"
                + "你问的是「" + topic + "」——这段回复是本地模拟生成的，"
                + "思考过程、流式上屏、液态玻璃的动效都是真的。"
                + "正常情况下我会通过服务器中转调用大模型回答，你不用填任何 Key；"
                + "等服务器配置好，再问我一次就能得到真回答。\n\n"
                + (extraSystem != null && !extraSystem.isEmpty()
                        ? "刚才已经帮你联网搜了参考资料，来源列在回答下方，点开就能看原文；"
                        + "接上真模型后我会基于这些资料回答并标注来源序号。\n\n" : "")
                + "另外可以试试底部按钮：**深度思考**有五档可调，"
                + "**速度**能控制文字上屏的节奏；左上角两条杠打开侧边栏，"
                + "历史对话都在里面。";
    }

    private String trim(String s, int max) {
        s = s.replace("\n", " ").trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
