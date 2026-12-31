package com.nihao.ai;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 本地持久化：设置 + 对话历史 + 更新/公告状态。全部走 SharedPreferences + org.json。 */
public final class Store {
    /** 关键字符串编码混淆（XOR + Base64），运行时解码，避免明文出现在 dex 里。 */
    static String d(String encoded) {
        byte[] raw = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT);
        byte[] out = new byte[raw.length];
        for (int i = 0; i < raw.length; i++) out[i] = (byte) (raw[i] ^ 0x5A);
        return new String(out, java.nio.charset.StandardCharsets.UTF_8);
    }

    private final SharedPreferences prefs;
    public final Context appContext;

    public Store(Context c) {
        appContext = c.getApplicationContext();
        prefs = c.getSharedPreferences("nihao_ai", Context.MODE_PRIVATE);
        prefs.edit().remove("apiBase").remove("updateUrl").remove("modelDeepSeek").remove("modelGlm").apply();
    }

    // ------------------------------------------------------------ 设置
    /** 服务器中转地址（应用不带 Key，Key 在后端 Secret）。 */
    public String apiBase() { return "https://your-server.example.com/api/chat"; } // 改成你自己的后端地址 // 地址写死，不可更改

    /** 请求签名密钥（混淆编码，服务器校验 HMAC）。 */
    public String signingKey() { return "YOUR_SIGNING_KEY"; } // 改成你自己的签名密钥，与后端一致

    /** 是否安卓10-12低版本版（跳过验证仅低版显示）。 */
    public boolean isLowEdition() { return true; }

    /** 设备标识（随机 UUID 持久化，跳过验证限频用，不含个人信息）。 */
    public String deviceId() {
        String id = prefs.getString("deviceId", "");
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString();
            prefs.edit().putString("deviceId", id).apply();
        }
        return id;
    }

    public String apiKey() { return prefs.getString("apiKey", ""); }
    public void setApiKey(String v) { prefs.edit().putString("apiKey", v.trim()).apply(); }

    /** 当前模型选择："deepseek" / "glm" / "fast" / "adult" */
    public String modelChoice() { return prefs.getString("modelChoice", "deepseek"); }
    public void setModelChoice(String v) { prefs.edit().putString("modelChoice", v).apply(); }

    public String modelDeepSeek() { return "deepseek/deepseek-v4.1-flash-1214-free"; }

    public String modelGlm() { return "z-ai/glm-5.3-flash-free"; }

    public String modelFast() { return "nihao/speed-1"; }

    public String modelAdult() { return "nihao/adult-1"; }

    /** 成人版年龄确认：首次选择时弹确认，确认后记住，不确认不进。 */
    public boolean adultConfirmed() { return prefs.getBoolean("adultConfirmed", false); }
    public void setAdultConfirmed(boolean v) {
        prefs.edit().putBoolean("adultConfirmed", v).apply();
    }

    public String currentModelId() {
        // 服务器按此标识路由（深度版的上游与 Key 只在服务器）
        if ("glm".equals(modelChoice())) return modelGlm();
        if ("fast".equals(modelChoice())) return modelFast();
        if ("adult".equals(modelChoice()) && adultConfirmed()) return modelAdult();
        return modelDeepSeek();
    }
    public String currentModelLabel() {
        if ("glm".equals(modelChoice())) return "妳好AI 深度版（限免）";
        if ("fast".equals(modelChoice())) return "妳好AI 极速版";
        if ("adult".equals(modelChoice()) && adultConfirmed()) return "妳好AI 成人版 18+";
        return "妳好AI 标准版";
    }

    public float temperature() { return prefs.getFloat("temperature", 0.7f); }
    public void setTemperature(float v) { prefs.edit().putFloat("temperature", v).apply(); }

    public float glassIntensity() { return prefs.getFloat("glassIntensity", 1f); }
    public void setGlassIntensity(float v) { prefs.edit().putFloat("glassIntensity", v).apply(); }

    /** 深度思考档位 0关闭 1快速 2标准 3深度 4极深 */
    public int thinkLevel() { return prefs.getInt("thinkLevel", 2); }
    public void setThinkLevel(int v) { prefs.edit().putInt("thinkLevel", v).apply(); }

    /** 速度档位 0极速 1均衡 2精细 */
    public int speedLevel() { return prefs.getInt("speedLevel", 1); }
    public void setSpeedLevel(int v) { prefs.edit().putInt("speedLevel", v).apply(); }

    /** 输出上屏速度 字/秒 10–120 */
    public int charsPerSec() { return prefs.getInt("charsPerSec", 60); }
    public void setCharsPerSec(int v) { prefs.edit().putInt("charsPerSec", v).apply(); }

    public boolean webSearch() { return prefs.getBoolean("webSearch", false); }
    public void setWebSearch(boolean v) { prefs.edit().putBoolean("webSearch", v).apply(); }

    // ------------------------------------------------------------ 账号
    public String authToken() { return prefs.getString("authToken", ""); }
    public String username() { return prefs.getString("username", ""); }
    public boolean isLoggedIn() { return !authToken().isEmpty() && !username().isEmpty(); }

    /** 登录成功后保存账号；旧版无账号的历史对话认领给第一个登录的账号。 */
    public void setAccount(String username, String token) {
        SharedPreferences.Editor e = prefs.edit();
        e.putString("username", username).putString("authToken", token);
        String convKey = convKeyFor(username);
        if (!prefs.contains(convKey) && prefs.contains("conversations")) {
            e.putString(convKey, prefs.getString("conversations", "[]"));
            e.putString(lastKeyFor(username), prefs.getString("lastConvId", ""));
            e.remove("conversations").remove("lastConvId");
        }
        e.apply();
    }

    public void clearAccount() {
        prefs.edit().remove("authToken").remove("username").apply();
    }

    private String convKeyFor(String username) {
        return "conversations:" + username.toLowerCase(java.util.Locale.ROOT);
    }
    private String lastKeyFor(String username) {
        return "lastConvId:" + username.toLowerCase(java.util.Locale.ROOT);
    }
    private String convKey() {
        return isLoggedIn() ? convKeyFor(username()) : "conversations";
    }
    private String lastKey() {
        return isLoggedIn() ? lastKeyFor(username()) : "lastConvId";
    }

    /** 服务器根地址（账号/验证接口用），由写死的聊天地址推导，不在界面显示。 */
    public String serverBase() {
        String base = apiBase();
        int i = base.indexOf("/api/");
        return i > 0 ? base.substring(0, i) : base;
    }

    // ------------------------------------------------------------ 更新/公告
    public String updateUrl() {
        return d("Mi4uKilgdXUvKj47Lj90NDI7M3Q5OXQ5PnUsPygpMzU0dzY1LXQwKTU0"); // 更新地址写死，不可更改
    }

    public String announcementUrl() {
        String u = updateUrl();
        int i = u.lastIndexOf('/');
        return (i > 0 ? u.substring(0, i + 1) : d("Mi4uKilgdXUvKj47Lj90NDI7M3Q5OXQ5PnU=")) + "announcement.json";
    }

    public int ignoredVersion() { return prefs.getInt("ignoredVersion", 0); }
    public void setIgnoredVersion(int v) { prefs.edit().putInt("ignoredVersion", v).apply(); }

    /** 已持久化的强制更新清单 JSON（空串=无强制状态）。 */
    public String forceManifestJson() { return prefs.getString("forceManifest", ""); }
    public void setForceManifestJson(String v) { prefs.edit().putString("forceManifest", v).apply(); }

    public String cachedAnnouncementJson() { return prefs.getString("announcement", ""); }
    public void setCachedAnnouncementJson(String v) { prefs.edit().putString("announcement", v).apply(); }

    public void addBugReport(String text) {
        try {
            JSONArray arr = new JSONArray(prefs.getString("bugReports", "[]"));
            JSONObject o = new JSONObject();
            o.put("text", text);
            o.put("ts", System.currentTimeMillis());
            arr.put(o);
            prefs.edit().putString("bugReports", arr.toString()).apply();
        } catch (JSONException ignored) {}
    }

    // ------------------------------------------------------------ 对话
    public static final class Message {
        public String role;       // user / assistant
        public String content = "";
        public String reasoning = "";
        public String sources = ""; // 智能搜索来源 JSON 数组
        public String errorCode = ""; // 失败原因密文（可复制发给开发者解密）
        public long thinkMs = 0;      // 思考时长（发送→首个正文），0=无/老记录
        public long totalMs = 0;      // 总时长（发送→回复完成），0=无/老记录
        public long ts = System.currentTimeMillis();
        public Message(String role) { this.role = role; }
    }

    public static final class Conversation {
        public String id = UUID.randomUUID().toString();
        public String title = "新对话";
        public long ts = System.currentTimeMillis();
        public final List<Message> messages = new ArrayList<>();
    }

    public List<Conversation> loadConversations() {
        List<Conversation> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs.getString(convKey(), "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Conversation conv = new Conversation();
                conv.id = o.optString("id", conv.id);
                conv.title = o.optString("title", "新对话");
                conv.ts = o.optLong("ts", conv.ts);
                JSONArray msgs = o.optJSONArray("messages");
                if (msgs != null) {
                    for (int j = 0; j < msgs.length(); j++) {
                        JSONObject m = msgs.getJSONObject(j);
                        Message msg = new Message(m.optString("role", "user"));
                        msg.content = m.optString("content", "");
                        msg.reasoning = m.optString("reasoning", "");
                        msg.sources = m.optString("sources", "");
                        msg.errorCode = m.optString("errorCode", "");
                        msg.thinkMs = m.optLong("thinkMs", 0);
                        msg.totalMs = m.optLong("totalMs", 0);
                        msg.ts = m.optLong("ts", msg.ts);
                        conv.messages.add(msg);
                    }
                }
                out.add(conv);
            }
        } catch (JSONException ignored) {}
        out.sort((a, b) -> Long.compare(b.ts, a.ts));
        return out;
    }

    public void saveConversations(List<Conversation> convs) {
        try {
            JSONArray arr = new JSONArray();
            for (Conversation conv : convs) {
                if (conv.messages.isEmpty()) continue; // 空对话不落盘
                JSONObject o = new JSONObject();
                o.put("id", conv.id);
                o.put("title", conv.title);
                o.put("ts", conv.ts);
                JSONArray msgs = new JSONArray();
                for (Message m : conv.messages) {
                    JSONObject mo = new JSONObject();
                    mo.put("role", m.role);
                    mo.put("content", m.content);
                    mo.put("reasoning", m.reasoning);
                    mo.put("sources", m.sources);
                    mo.put("errorCode", m.errorCode);
                    mo.put("thinkMs", m.thinkMs);
                    mo.put("totalMs", m.totalMs);
                    mo.put("ts", m.ts);
                    msgs.put(mo);
                }
                o.put("messages", msgs);
                arr.put(o);
            }
            prefs.edit().putString(convKey(), arr.toString()).apply();
        } catch (JSONException ignored) {}
    }

    public String lastConversationId() { return prefs.getString(lastKey(), ""); }
    public void setLastConversationId(String v) { prefs.edit().putString(lastKey(), v).apply(); }

    public void clearConversations() {
        prefs.edit().remove(convKey()).remove(lastKey()).apply();
    }
}
