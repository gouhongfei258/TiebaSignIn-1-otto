package top.srcrs.workbuddy;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 网页会话：真实对话（SSE）+ 会话回收。
 *
 * <p>成长中心里大量任务（和 AI 聊天 5 次、GLM-5.2、夜猫子…）的判据不是「发了请求」，
 * 而是「真的完成了一次对话」。所以这里走官方网页会话：建会话 → 流式对话 → 收尾停会话，
 * 并且把服务端返回的消息 id（{@code cmb-xxxx}）带回去，专家/技能类任务必须用它。</p>
 *
 * <p>上游对活跃会话数有账号级上限（撞到 10105 时），因此收尾必须无条件执行，
 * 否则跑几天就再也建不出会话。</p>
 *
 * @author srcrs
 */
public final class WbChat {

    private static final String CONVERSATIONS_PATH = "/console/webchat/conversations";
    private static final String CHAT_PATH = "/console/chat/completions";
    private static final Set<String> ACTIVE_STATUSES = new HashSet<>(
            Arrays.asList("working", "creating", "pending"));
    private static final int PRUNE_KEEP = 8;
    private static final String DEFAULT_MODEL = "glm-5.2";

    private WbChat() {
    }

    /**
     * 一次真实对话的结果
     */
    public static final class ChatResult {

        public final String conversationId;
        public final String text;
        public final String messageId;

        ChatResult(String conversationId, String text, String messageId) {
            this.conversationId = conversationId;
            this.text = text == null ? "" : text;
            this.messageId = messageId == null ? "" : messageId;
        }

        public boolean ok() {
            return !conversationId.isEmpty() && (!text.isEmpty() || !messageId.isEmpty());
        }
    }

    /**
     * 建一个网页会话；失败返回空串
     */
    public static String create(String token, String uid, String name) {
        JSONObject body = new JSONObject(true);
        body.put("name", name + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        WbHttp.Resp resp = WbHttp.post(WbEvents.BASE + CONVERSATIONS_PATH,
                WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20);
        JSONObject payload = resp.jsonOrEmpty();
        String conversationId = extractId(payload);
        if (limitHit(resp.status(), payload)) {
            int freed = prune(token, uid);
            if (freed > 0) {
                resp = WbHttp.post(WbEvents.BASE + CONVERSATIONS_PATH,
                        WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20);
                payload = resp.jsonOrEmpty();
                conversationId = extractId(payload);
            }
        }
        if (!resp.ok() || !WbTasks.apiCodeOk(payload.get("code"))) {
            return "";
        }
        return conversationId;
    }

    private static String extractId(JSONObject payload) {
        JSONObject data = payload.getJSONObject("data");
        if (data == null) {
            return "";
        }
        String id = data.getString("conversationId");
        if (id == null || id.isEmpty()) {
            id = data.getString("id");
        }
        return id == null ? "" : id;
    }

    private static boolean limitHit(int status, JSONObject payload) {
        if (status != 429) {
            Integer code = payload.getInteger("code");
            if (code == null || code != 10105) {
                return false;
            }
        }
        String blob = JSON.toJSONString(payload).toLowerCase();
        return blob.contains("10105") || blob.contains("maximum number of active conversations");
    }

    /**
     * 停掉最旧的活跃会话，最多保留 keep 条；返回停掉的条数
     */
    public static int prune(String token, String uid) {
        WbHttp.Resp resp = WbHttp.get(WbEvents.BASE + CONVERSATIONS_PATH
                + "?page=1&pageSize=50", WbEvents.apiHeaders(token, uid), 20);
        JSONObject payload = resp.jsonOrEmpty();
        JSONObject data = payload.getJSONObject("data");
        JSONArray conversations = data == null ? null : data.getJSONArray("conversations");
        if (conversations == null) {
            return 0;
        }
        List<JSONObject> active = new ArrayList<>();
        for (int i = 0; i < conversations.size(); i++) {
            JSONObject row = conversations.getJSONObject(i);
            if (row == null) {
                continue;
            }
            String status = WbTasks.text(row.get("status")).toLowerCase();
            if (ACTIVE_STATUSES.contains(status)) {
                active.add(row);
            }
        }
        if (active.size() < 10) {
            return 0;
        }
        active.sort(Comparator.comparing(row -> WbTasks.text(row.get("createdAt"))));
        int stopped = 0;
        for (JSONObject row : active) {
            if (active.size() - stopped <= PRUNE_KEEP) {
                break;
            }
            if (action(token, uid, row.getString("id"), "stop")) {
                stopped++;
            }
        }
        return stopped;
    }

    /**
     * 结束/删除会话；清理失败不影响主流程
     */
    public static boolean release(String token, String uid, String conversationId, boolean delete) {
        boolean stopped = action(token, uid, conversationId, "stop");
        if (delete) {
            return action(token, uid, conversationId, "delete") || stopped;
        }
        return stopped;
    }

    private static boolean action(String token, String uid, String conversationId, String action) {
        if (conversationId == null || conversationId.isEmpty()) {
            return false;
        }
        WbHttp.Resp resp = WbHttp.post(WbEvents.BASE + CONVERSATIONS_PATH + "/"
                + encode(conversationId) + "/" + action,
                WbEvents.apiHeaders(token, uid), "{}", 15);
        JSONObject payload = resp.jsonOrEmpty();
        Object code = payload.get("code");
        return resp.ok() && (code == null || WbTasks.apiCodeOk(code));
    }

    /**
     * 真实对话：建会话 → SSE 流式收全文 → 收尾
     */
    public static ChatResult chat(String token, String uid, String name, String prompt,
                                  JSONObject meta, String model) {
        String conversationId = create(token, uid, name);
        if (conversationId.isEmpty()) {
            return new ChatResult("", "", "");
        }
        JSONObject message = new JSONObject(true);
        message.put("role", "user");
        message.put("content", prompt);
        JSONArray messages = new JSONArray();
        messages.add(message);
        JSONObject body = new JSONObject(true);
        body.put("messages", messages);
        body.put("model", model == null || model.isEmpty() ? DEFAULT_MODEL : model);
        body.put("stream", true);
        body.put("conversationId", conversationId);
        if (meta != null && !meta.isEmpty()) {
            body.put("_meta", meta);
        }
        Map<String, String> headers = WbEvents.apiHeaders(token, uid);
        headers.put("Accept", "text/event-stream");

        final StringBuilder text = new StringBuilder();
        final String[] serverMessageId = {""};
        final boolean[] finished = {false};
        int status = WbHttp.postStream(WbEvents.BASE + CHAT_PATH, headers,
                JSON.toJSONString(body), 90, line -> {
                    if (line == null || !line.startsWith("data: ")) {
                        return;
                    }
                    String data = line.substring(6).trim();
                    if ("[DONE]".equals(data) || "[完成]".equals(data) || "[✅完成]".equals(data)) {
                        finished[0] = true;
                        return;
                    }
                    JSONObject chunk = WbHttp.parse(data);
                    if (chunk == null) {
                        return;
                    }
                    if (serverMessageId[0].isEmpty() && chunk.getString("id") != null) {
                        serverMessageId[0] = chunk.getString("id");
                    }
                    JSONArray choices = chunk.getJSONArray("choices");
                    if (choices == null) {
                        return;
                    }
                    for (int i = 0; i < choices.size(); i++) {
                        JSONObject choice = choices.getJSONObject(i);
                        if (choice == null) {
                            continue;
                        }
                        JSONObject delta = choice.getJSONObject("delta");
                        if (delta == null) {
                            continue;
                        }
                        String content = delta.getString("content");
                        if (content != null && !content.isEmpty()) {
                            text.append(content);
                        }
                    }
                });
        boolean completed = finished[0] || (status >= 200 && status < 300)
                || text.length() > 0 || !serverMessageId[0].isEmpty();
        // 会话占用上游活跃名额，无论成功失败都必须收尾
        release(token, uid, conversationId, !completed);
        return new ChatResult(conversationId, text.toString(), serverMessageId[0]);
    }

    /**
     * 兼容包装：只要会话 id 与回复正文
     */
    public static ChatResult chat(String token, String uid, String name, String prompt) {
        return chat(token, uid, name, prompt, null, DEFAULT_MODEL);
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return value;
        }
    }
}
