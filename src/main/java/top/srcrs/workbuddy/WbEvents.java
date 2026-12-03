package top.srcrs.workbuddy;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;

/**
 * 埋点事件与请求头工厂。
 *
 * <p>WorkBuddy 的成长任务几乎全靠「埋点事件 → 进度推进 → 领奖」这条链路，
 * 事件里的设备指纹（machineId / sessionId / qimei36 / 版本号）是上游判重的依据，
 * 因此这里全部按官方客户端实测形状固化，不做「看起来差不多」的简化。</p>
 *
 * @author srcrs
 */
public final class WbEvents {

    /** 国内版主域 */
    public static final String BASE = "https://www.workbuddy.cn";
    /** codebuddy 域：小程序埋点、技能市场、桌面任务 */
    public static final String CBDOMAIN = "https://www.codebuddy.cn";
    /** 桌面端遥测域 */
    public static final String COPILOT = "https://copilot.tencent.com";
    /** 桌面端 UA / 版本（对齐 5.9.3 官方安装包） */
    public static final String UA_CN = "WorkBuddy/5.9.3 WorkBuddy/5.9.3 CLI/2.165.0";
    public static final String DESKTOP_VERSION = "5.9.3";
    public static final String DESKTOP_COMMIT = "d46924219e79332f49c37ccebf27292f87001b19";
    public static final long DESKTOP_RELEASE = 1793093056315L;
    /** 小程序任务列表口径（缺这个头任务不下发） */
    public static final String MP_UA = "Mozilla/5.0 (Linux; Android 14; MicroMessenger/8.0.49 WeChat/0.8.0 "
            + "MiniProgramEnv/android; wkbrowser xweb)";
    public static final String MP_VERSION = "2.4.0";

    private WbEvents() {
    }

    // ---------- 请求头 ----------

    /**
     * 国内版 API 会话头（等价上游 new_api 里的 Session.headers）
     */
    public static Map<String, String> apiHeaders(String token, String uid) {
        Map<String, String> headers = WbHttp.headers(
                "Authorization", "Bearer " + token,
                "Content-Type", "application/json",
                "Accept", "application/json, text/plain, */*",
                "Origin", BASE,
                "Referer", BASE + "/profile/growth-center",
                "User-Agent", UA_CN);
        if (uid != null && !uid.isEmpty()) {
            headers.put("X-User-Id", uid);
        }
        return headers;
    }

    /**
     * 小程序口径的成长任务查询头
     */
    public static Map<String, String> mpTaskHeaders() {
        return WbHttp.headers(
                "X-Client-Platform", "miniprogram",
                "User-Agent", MP_UA);
    }

    /**
     * 小程序埋点上报头
     */
    public static Map<String, String> mpReportHeaders(String token, String uid) {
        Map<String, String> headers = WbHttp.headers(
                "Content-Type", "application/json",
                "Accept", "application/json",
                "X-Client-Product", "workbuddy-mp",
                "X-Client-Version", MP_VERSION,
                "X-Client-Platform", "mp-weixin",
                "X-Platform", "wechatmp",
                "Authorization", "Bearer " + token);
        if (uid != null && !uid.isEmpty()) {
            headers.put("X-User-Id", uid);
        }
        return headers;
    }

    // ---------- 标识生成 ----------

    /**
     * 会话级 ID：UUID v4（36 字符带横线），与官方客户端一致
     */
    public static String newConversationId() {
        return UUID.randomUUID().toString();
    }

    /**
     * 消息/请求级 ID：32 hex，前 12 位为毫秒时间戳
     */
    public static String newMessageId() {
        String uuid = UUID.randomUUID().toString().replace("-", "");
        return String.format("%012x", System.currentTimeMillis()) + uuid.substring(0, 20);
    }

    /**
     * 由 uid 稳定派生 36 位十六进制设备标识（sha256 前 18 字节）
     */
    public static String deriveId(String uid, String salt) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((salt + ":" + uid).getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder();
            for (byte value : hash) {
                builder.append(String.format("%02x", value));
            }
            return builder.substring(0, 36);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 小程序 machineId：UUID 形态，按 uid 稳定派生（多账号不共用设备号）
     */
    public static String mpMachineId(String uid) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] hash = digest.digest(("mp:" + uid).getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder();
            for (byte value : hash) {
                builder.append(String.format("%02x", value));
            }
            String hex = builder.toString();
            return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16)
                    + "-" + hex.substring(16, 20) + "-" + hex.substring(20, 32);
        } catch (Exception e) {
            return UUID.randomUUID().toString();
        }
    }

    // ---------- 桌面端指纹 ----------

    /**
     * 公共桌面指纹：注入每个桌面事件，业务字段可覆盖同名键
     */
    public static JSONObject desktopFingerprint(String uid, String nick) {
        long now = System.currentTimeMillis();
        JSONObject fp = new JSONObject(true);
        fp.put("timezone", "Asia/Shanghai");
        fp.put("reportDelay", 2000);
        fp.put("userId", uid);
        fp.put("username", nick);
        fp.put("userNickname", nick);
        fp.put("product", "SaaS");
        fp.put("releaseDate", DESKTOP_RELEASE);
        fp.put("commit", DESKTOP_COMMIT);
        fp.put("qimei36", deriveId(uid, "qimei"));
        fp.put("ideName", "WorkBuddy");
        fp.put("ideType", "WorkBuddy");
        fp.put("ideVersion", DESKTOP_VERSION);
        fp.put("machineId", deriveId(uid, "machine"));
        fp.put("sessionId", deriveId(uid, "session"));
        fp.put("extName", "workbuddy-desktop");
        fp.put("extVersion", DESKTOP_VERSION);
        fp.put("os", "win32");
        fp.put("arch", "x64");
        fp.put("osVersion", "10.0.28000");
        fp.put("cpuModel", "11th Gen Intel(R) Core(TM) i5-11320H @ 3.20GHz");
        fp.put("cpuCores", 8);
        fp.put("memorySize", 16);
        fp.put("timestamp", now);
        fp.put("presentAt", now);
        return fp;
    }

    /**
     * 6 连「桌面端成功对话」事件链（点亮 RichMeow_Chat）
     */
    public static JSONArray desktopChatSequence(String conversationId, String requestId, String messageId,
                                                String modelId, String modelName) {
        long now = System.currentTimeMillis();
        JSONArray events = new JSONArray();

        JSONObject created = new JSONObject(true);
        created.put("eventCode", "agent_task_created");
        created.put("source", "LOCAL");
        created.put("name", "working");
        created.put("task_target", "local");
        created.put("mode", "craft");
        created.put("requestModelId", modelId);
        created.put("requestModelName", modelName);
        created.put("has_repo", false);
        created.put("repo_type", "none");
        created.put("workspace_type", "empty");
        created.put("has_connector", false);
        created.put("connector_types", new JSONArray());
        created.put("has_mention", false);
        created.put("mention_types", new JSONArray());
        created.put("has_template", false);
        created.put("action", "");
        created.put("template_name", "");
        created.put("has_expert", false);
        created.put("expert_id", "");
        created.put("expert_name", "");
        created.put("expert_industry_id", "");
        created.put("has_skill", false);
        created.put("skill_names", new JSONArray());
        created.put("conversationId", conversationId);
        created.put("messageId", messageId);
        created.put("buddyId", "");
        created.put("buddyName", "");
        events.add(created);

        events.add(chatMessageSend(conversationId, requestId, messageId));
        events.add(chatRequestSend(conversationId, requestId));
        events.add(chatMessageResponse(conversationId, requestId, messageId, modelId, now));
        events.add(chatMessageStatus(conversationId, requestId, messageId));
        events.add(chatRequestResponse(conversationId, requestId));
        return events;
    }

    private static JSONObject chatMessageSend(String conversationId, String requestId, String messageId) {
        JSONObject event = new JSONObject(true);
        event.put("eventCode", "chat_message_send");
        event.put("messageId", messageId + "-assistant");
        event.put("historyCount", 0);
        event.put("isContextTruncated", false);
        event.put("currentStepCount", 1);
        event.put("traceId", requestId);
        event.put("rootRequestId", requestId);
        event.put("parentConversationId", conversationId);
        event.put("agentName", "cli");
        event.put("agentType", "main");
        return event;
    }

    private static JSONObject chatRequestSend(String conversationId, String requestId) {
        JSONObject event = new JSONObject(true);
        event.put("eventCode", "chat_request_send");
        event.put("inputLength", 24);
        event.put("isPlan", false);
        event.put("isAutoExecuteTerminal", false);
        event.put("isAutoModify", false);
        event.put("codebaseEnable", false);
        event.put("maxToken", 0);
        event.put("maxSteps", 500);
        event.put("temperature", 0);
        event.put("maxRetries", 0);
        event.put("mentionContexts", new JSONArray());
        event.put("knowledgeId", new JSONArray());
        event.put("knowledgeName", new JSONArray());
        event.put("codebaseId", "");
        event.put("mentionContextCount", 0);
        event.put("command", "");
        event.put("recommendId", "");
        event.put("skillId", "");
        event.put("skillCount", 0);
        event.put("totalCount", 0);
        event.put("traceId", requestId);
        event.put("rootRequestId", requestId);
        event.put("parentConversationId", conversationId);
        event.put("agentName", "cli");
        event.put("agentType", "main");
        return event;
    }

    private static JSONObject chatMessageResponse(String conversationId, String requestId, String messageId,
                                                  String modelId, long now) {
        JSONObject event = new JSONObject(true);
        event.put("eventCode", "chat_message_response");
        event.put("messageId", messageId + "-assistant");
        event.put("responseModelId", modelId);
        event.put("inputToken", 120);
        event.put("outputToken", 80);
        event.put("totalToken", 200);
        event.put("cachedTokens", 0);
        event.put("cachedWriteTokens", 0);
        event.put("cachedMissTokens", 0);
        event.put("isSuccessful", true);
        event.put("messageErrorCode", "");
        event.put("finishReason", "stop");
        event.put("firstTokenAt", now);
        event.put("traceId", requestId);
        event.put("conversationId", conversationId);
        event.put("rootRequestId", requestId);
        event.put("parentConversationId", conversationId);
        event.put("agentName", "cli");
        event.put("agentType", "main");
        return event;
    }

    private static JSONObject chatMessageStatus(String conversationId, String requestId, String messageId) {
        JSONObject event = new JSONObject(true);
        event.put("eventCode", "chat_message_status");
        event.put("messageId", messageId + "-assistant");
        event.put("messageErrorCode", "0");
        event.put("traceId", requestId);
        event.put("rootRequestId", requestId);
        event.put("parentConversationId", conversationId);
        event.put("agentName", "cli");
        event.put("agentType", "main");
        return event;
    }

    private static JSONObject chatRequestResponse(String conversationId, String requestId) {
        JSONObject event = new JSONObject(true);
        event.put("eventCode", "chat_request_response");
        event.put("mode", "craft");
        event.put("toolCallCount", 0);
        event.put("inputToken", 120);
        event.put("outputToken", 80);
        event.put("totalToken", 200);
        event.put("cachedTokens", 0);
        event.put("cachedWriteTokens", 0);
        event.put("cachedMissTokens", 0);
        event.put("isSuccessful", true);
        event.put("messageErrorCode", "");
        event.put("finishReason", "stop");
        event.put("rootRequestId", requestId);
        event.put("parentConversationId", conversationId);
        event.put("agentName", "cli");
        event.put("agentType", "main");
        return event;
    }

    /**
     * 五连「进入 Buddy 应用」事件（点亮 Buddy_App / Buddy_App_QQ）
     */
    public static JSONArray desktopBuddySequence(String buddyId, String buddyName) {
        JSONArray events = new JSONArray();
        events.add(buddyEvent("buddyapp_discover_click", buddyId, buddyName, null));
        events.add(buddyEvent("buddyapp_show", buddyId, buddyName, "2"));
        events.add(buddyEvent("buddyapp_enter_click", buddyId, buddyName, "2"));
        events.add(buddyEvent("buddyapp_auth_confirm_click", buddyId, buddyName, null));
        events.add(buddyEvent("buddyapp_bindaccount_skip_click", buddyId, buddyName, null));
        return events;
    }

    private static JSONObject buddyEvent(String code, String buddyId, String buddyName, String position) {
        JSONObject event = new JSONObject(true);
        event.put("eventCode", code);
        event.put("mode", "LOCAL");
        event.put("buddyId", buddyId);
        event.put("buddyName", buddyName);
        if (position != null) {
            event.put("elementId", buddyId);
            event.put("elementName", buddyName);
            event.put("position", Integer.parseInt(position));
        }
        if ("buddyapp_enter_click".equals(code)) {
            event.put("isFirstPage", true);
        }
        return event;
    }

    /**
     * 灵感（playbook）任务：桌面对话链 + 点击/发送两个事件
     */
    public static JSONArray desktopPlaybookEvents(String caseId, String caseName) {
        String conversationId = newConversationId();
        String requestId = newMessageId();
        String messageId = "msg-" + requestId.substring(requestId.length() - 8);
        JSONArray events = desktopChatSequence(conversationId, requestId, messageId, "fast-model", "fast-model");

        JSONObject cta = new JSONObject(true);
        cta.put("eventCode", "playbook_cta_click");
        cta.put("id", caseId);
        cta.put("name", caseName);
        cta.put("type", "document");
        cta.put("categoryId", "");
        cta.put("categoryName", "");
        cta.put("source", "discover");
        cta.put("position", 0);
        cta.put("conversationId", conversationId);
        cta.put("requestId", requestId);
        cta.put("messageId", messageId);
        events.add(cta);

        JSONObject send = new JSONObject(true);
        send.put("eventCode", "playbook_prompt_send");
        send.put("id", caseId);
        send.put("name", caseName);
        send.put("type", "document");
        send.put("categoryId", "");
        send.put("categoryName", "");
        send.put("source", "discover");
        send.put("promptLength", 30);
        send.put("isOfficial", 1);
        send.put("conversationId", conversationId);
        send.put("requestId", requestId);
        send.put("messageId", messageId);
        send.put("skills", "");
        send.put("skillNames", "");
        events.add(send);
        return events;
    }

    // ---------- 上报通道 ----------

    /**
     * 桌面指纹上报：copilot.tencent.com/v2/report，裸数组 + 桌面头族
     */
    public static int reportDesktop(String token, String uid, String nick, JSONArray events) {
        JSONObject fingerprint = desktopFingerprint(uid, nick);
        JSONArray payload = new JSONArray();
        for (int i = 0; i < events.size(); i++) {
            JSONObject merged = new JSONObject(true);
            merged.putAll(fingerprint);
            merged.putAll(events.getJSONObject(i));
            payload.add(merged);
        }
        Map<String, String> headers = WbHttp.headers(
                "Authorization", "Bearer " + token,
                "Accept", "application/json, text/plain, */*",
                "Content-Type", "application/json;charset=UTF-8",
                "User-Agent", UA_CN,
                "X-Domain", "copilot.tencent.com",
                "X-Product", "SaaS",
                "X-Request-ID", newMessageId());
        if (uid != null && !uid.isEmpty()) {
            headers.put("X-User-Id", uid);
        }
        return WbHttp.post(COPILOT + "/v2/report", headers, JSON.toJSONString(payload), 20).status();
    }

    /**
     * 国内版成长中心事件上报：www.workbuddy.cn/v2/report
     */
    public static int report(String token, String uid, String nick, JSONArray events) {
        return report(token, uid, nick, events, BASE, apiHeaders(token, uid));
    }

    /**
     * 事件上报（可指定域名与请求头）：部分链路要打到 codebuddy 域并带专用头
     */
    public static int report(String token, String uid, String nick, JSONArray events,
                             String base, Map<String, String> headers) {
        JSONArray payload = new JSONArray();
        long now = System.currentTimeMillis();
        for (int i = 0; i < events.size(); i++) {
            JSONObject envelope = new JSONObject(true);
            envelope.put("timestamp", now);
            envelope.put("reportDelay", 0);
            envelope.put("userId", uid);
            envelope.put("userNickname", nick);
            envelope.put("ideName", "WorkBuddy");
            envelope.put("ideType", "WorkBuddy");
            envelope.put("ideVersion", DESKTOP_VERSION);
            envelope.put("machineId", deriveId(uid, "machine"));
            envelope.put("sessionId", deriveId(uid, "session"));
            envelope.put("mode", "CLOUD");
            envelope.put("userAgent", UA_CN);
            envelope.put("os", "Win32");
            envelope.put("arch", "x64");
            envelope.put("osVersion", "10.0.28000");
            envelope.put("timezone", "Asia/Shanghai");
            envelope.put("product", "SaaS");
            envelope.put("releaseDate", DESKTOP_RELEASE);
            envelope.put("commit", DESKTOP_COMMIT);
            envelope.put("qimei36", deriveId(uid, "qimei"));
            envelope.put("extName", "workbuddy-desktop");
            envelope.put("extVersion", DESKTOP_VERSION);
            envelope.put("cpuModel", "11th Gen Intel(R) Core(TM) i5-11320H @ 3.20GHz");
            envelope.put("cpuCores", 8);
            envelope.put("memorySize", 16);
            envelope.putAll(events.getJSONObject(i));
            payload.add(envelope);
        }
        return WbHttp.post(base + "/v2/report", headers, JSON.toJSONString(payload), 15).status();
    }

    /**
     * web 域单事件上报（资料库等「网页点击」判据）
     */
    public static WbHttp.Resp reportWeb(String token, String uid, String nick, String eventCode,
                                        String pageUrl, String elementId, String elementName) {
        long now = System.currentTimeMillis();
        JSONObject event = new JSONObject(true);
        event.put("eventCode", eventCode);
        event.put("timestamp", now);
        event.put("reportDelay", 0);
        event.put("pageURL", pageUrl);
        event.put("elementId", elementId);
        event.put("elementName", elementName);
        event.put("os", "Win32");
        event.put("arch", "");
        event.put("osVersion", "10.0");
        event.put("userAgent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
        event.put("machineId", deriveId(uid, "webmachine"));
        event.put("userId", uid);
        event.put("userNickname", nick);
        JSONArray payload = new JSONArray();
        payload.add(event);
        return WbHttp.postRetry(BASE + "/v2/report", apiHeaders(token, uid),
                JSON.toJSONString(payload), 3, 1, 25);
    }

    /**
     * 小程序埋点上报：www.codebuddy.cn/v2/report
     */
    public static int mpReport(String token, String uid, String nick, JSONArray events) {
        JSONObject base = mpBase(uid, nick);
        JSONArray payload = new JSONArray();
        for (int i = 0; i < events.size(); i++) {
            JSONObject merged = new JSONObject(true);
            merged.putAll(base);
            merged.putAll(events.getJSONObject(i));
            payload.add(merged);
        }
        return WbHttp.post(CBDOMAIN + "/v2/report", mpReportHeaders(token, uid),
                JSON.toJSONString(payload), 20).status();
    }

    // ---------- 小程序事件 ----------

    /**
     * 小程序埋点公共指纹（官方包 module 22015 的 wQ() + Ao()）
     */
    public static JSONObject mpBase(String uid, String nick) {
        JSONObject base = new JSONObject(true);
        base.put("timestamp", System.currentTimeMillis());
        base.put("ideType", "WorkBuddy_MP");
        base.put("ideVersion", MP_VERSION);
        base.put("extName", "workbuddy-mp");
        base.put("extVersion", MP_VERSION);
        base.put("product", "SaaS");
        base.put("ideName", "wx_app_cloud");
        base.put("platform", "mini_program");
        base.put("source", "mini_program");
        base.put("os", "android");
        base.put("osVersion", "14");
        base.put("arch", "arm64");
        base.put("machineId", mpMachineId(uid));
        base.put("timezone", "Asia/Shanghai");
        base.put("userId", uid);
        base.put("userNickname", nick);
        return base;
    }

    /**
     * 小程序 chat_request_send（Tasks_1/3/6 的判据）
     */
    public static JSONObject mpChatEvent(String conversationId, String activityId) {
        String conv = conversationId == null || conversationId.isEmpty() ? newConversationId() : conversationId;
        String rid = newMessageId();
        JSONObject event = new JSONObject(true);
        event.put("eventCode", "chat_request_send");
        event.put("mode", "chat");
        event.put("inputLength", 12);
        event.put("isPlan", false);
        event.put("isAutoExecuteTerminal", false);
        event.put("isAutoModify", false);
        event.put("codebaseEnable", false);
        event.put("maxToken", 0);
        event.put("maxSteps", 500);
        event.put("temperature", 0);
        event.put("maxRetries", 0);
        event.put("mentionContexts", new JSONArray());
        event.put("knowledgeId", new JSONArray());
        event.put("knowledgeName", new JSONArray());
        event.put("codebaseId", "");
        event.put("mentionContextCount", 0);
        event.put("command", "");
        event.put("recommendId", "");
        event.put("skillId", "");
        event.put("skillCount", 0);
        event.put("totalCount", 0);
        event.put("requestId", rid);
        event.put("traceId", rid);
        event.put("rootRequestId", rid);
        event.put("parentConversationId", conv);
        event.put("conversationId", conv);
        event.put("messageId", "msg-" + rid.substring(rid.length() - 8));
        event.put("agentName", "mp");
        event.put("agentType", "main");
        event.put("codebuddy.session_id", conv);
        event.put("codebuddy.conversation_request_id", rid);
        if (activityId != null && !activityId.isEmpty()) {
            event.put("activityId", activityId);
        }
        return event;
    }

    /**
     * 小程序 chat_request_send + 模型字段（Tasks_5 判据）
     */
    public static JSONObject mpModelChatEvent(String conversationId, String modelId, String modelName) {
        JSONObject event = mpChatEvent(conversationId, null);
        event.put("requestModelId", modelId);
        event.put("requestModelName", modelName);
        return event;
    }

    /**
     * 小程序专家召唤 4 事件链（Tasks_2 / 专家类判据）
     */
    public static JSONArray mpExpertUseEvents(String expertId, String expertName, String conversationId,
                                              String category, String activityId) {
        String rid = newMessageId();
        String conv = conversationId == null || conversationId.isEmpty() ? newConversationId() : conversationId;
        JSONArray events = new JSONArray();

        JSONObject click = new JSONObject(true);
        click.put("eventCode", "expert_summon_click");
        click.put("id", expertId);
        click.put("name", expertId);
        click.put("expertTitle", expertName);
        click.put("type", category);
        click.put("position", 0);
        events.add(click);

        JSONObject summoned = new JSONObject(true);
        summoned.put("eventCode", "expert_summoned");
        summoned.put("id", expertId);
        summoned.put("name", expertId);
        summoned.put("expertTitle", expertName);
        events.add(summoned);

        JSONObject used = new JSONObject(true);
        used.put("eventCode", "expert_actual_use");
        used.put("id", expertId);
        used.put("name", expertId);
        used.put("expertTitle", expertName);
        used.put("type", category);
        used.put("characterCount", 14);
        used.put("expertType", "builtin");
        events.add(used);

        JSONObject chat = new JSONObject(true);
        chat.put("eventCode", "chat_request_send");
        chat.put("inputLength", 14);
        chat.put("isPlan", false);
        chat.put("isAutoExecuteTerminal", false);
        chat.put("isAutoModify", false);
        chat.put("codebaseEnable", false);
        chat.put("maxToken", 0);
        chat.put("maxSteps", 500);
        chat.put("temperature", 0);
        chat.put("maxRetries", 0);
        chat.put("mentionContexts", new JSONArray());
        chat.put("knowledgeId", new JSONArray());
        chat.put("knowledgeName", new JSONArray());
        chat.put("codebaseId", "");
        chat.put("mentionContextCount", 0);
        chat.put("command", "");
        chat.put("recommendId", "");
        chat.put("skillId", "");
        chat.put("skillCount", 0);
        chat.put("totalCount", 0);
        chat.put("traceId", rid);
        chat.put("rootRequestId", rid);
        chat.put("parentConversationId", conv);
        chat.put("conversationId", conv);
        chat.put("messageId", "msg-" + rid.substring(rid.length() - 8));
        chat.put("agentName", "mp");
        chat.put("agentType", "main");
        chat.put("expertId", expertId);
        chat.put("expertName", expertName);
        chat.put("codebuddy.session_id", conv);
        chat.put("codebuddy.conversation_request_id", rid);
        events.add(chat);

        if (activityId != null && !activityId.isEmpty()) {
            for (int i = 0; i < events.size(); i++) {
                events.getJSONObject(i).put("activityId", activityId);
            }
        }
        return events;
    }

    /**
     * 小程序单条 expert_actual_use（Tasks_2 实测判据：不带 activityId / conversationId）
     */
    public static JSONObject mpMiniExpertEvent(String uid, String expertId, String expertName) {
        JSONObject event = new JSONObject(true);
        event.put("eventCode", "expert_actual_use");
        event.put("timestamp", System.currentTimeMillis());
        event.put("reportDelay", 0);
        event.put("ideName", "wx_app_cloud");
        event.put("ideType", "WorkBuddy_MP");
        event.put("extName", "workbuddy-mp");
        event.put("extVersion", "2.2.8");
        event.put("product", "SaaS");
        event.put("source", "mini_program");
        event.put("os", "android");
        event.put("osVersion", "14");
        event.put("arch", "arm64");
        event.put("timezone", "Asia/Shanghai");
        event.put("machineId", mpMachineId(uid));
        event.put("userId", uid);
        event.put("id", expertId);
        event.put("name", expertId);
        event.put("expertTitle", expertName);
        event.put("type", "send_message");
        event.put("characterCount", 12);
        event.put("expertType", "agent");
        return event;
    }

    /**
     * 小程序灵感事件（playbook_cta_click + playbook_prompt_send）
     */
    public static JSONArray mpPlaybookEvents(String caseId, String caseName) {
        JSONArray events = new JSONArray();
        String conversationId = newConversationId();

        JSONObject cta = new JSONObject(true);
        cta.put("eventCode", "playbook_cta_click");
        cta.put("id", caseId);
        cta.put("name", caseName);
        cta.put("type", "document");
        cta.put("categoryId", "");
        cta.put("categoryName", "");
        cta.put("skills", "");
        cta.put("skillNames", "");
        cta.put("source", "discover");
        cta.put("position", 1);
        cta.put("extVersion", "2.2.8");
        events.add(cta);

        JSONObject send = new JSONObject(true);
        send.put("eventCode", "playbook_prompt_send");
        send.put("id", caseId);
        send.put("name", caseName);
        send.put("type", "document");
        send.put("categoryId", "");
        send.put("categoryName", "");
        send.put("skills", "");
        send.put("skillNames", "");
        send.put("source", "discover");
        send.put("promptLength", 96);
        send.put("isOfficial", 1);
        send.put("conversationId", conversationId);
        send.put("extVersion", "2.2.8");
        events.add(send);
        return events;
    }

    /**
     * 真实对话的 3 条遥测事件（chat_request_send / response / message_send）
     */
    public static JSONArray chatRequestEvents(String uid, String nick, String conversationId,
                                              String prompt, String reply, String mode) {
        long now = System.currentTimeMillis();
        String rid = "cmb-" + UUID.randomUUID();
        JSONArray events = new JSONArray();

        JSONObject send = new JSONObject(true);
        send.put("eventCode", "chat_request_send");
        send.put("timestamp", now);
        send.put("reportDelay", 0);
        send.put("userId", uid);
        send.put("userNickname", nick);
        send.put("ideName", "web-Agents");
        send.put("ideType", "web-Agents");
        send.put("machineId", deriveId(uid, "machine"));
        send.put("mode", mode);
        send.put("userAgent", UA_CN);
        send.put("os", "Win32");
        send.put("timezone", "Asia/Shanghai");
        send.put("conversationId", conversationId);
        send.put("requestId", rid);
        send.put("requestModelId", "glm-5.2");
        send.put("requestModelName", "GLM-5.2");
        send.put("inputLength", prompt == null ? 0 : prompt.length());
        send.put("customAgentName", "");
        events.add(send);

        JSONObject response = new JSONObject(true);
        response.put("eventCode", "chat_request_response");
        response.put("timestamp", now + 100);
        response.put("reportDelay", 0);
        response.put("userId", uid);
        response.put("userNickname", nick);
        response.put("ideName", "web-Agents");
        response.put("ideType", "web-Agents");
        response.put("machineId", deriveId(uid, "machine"));
        response.put("mode", "CLOUD");
        response.put("userAgent", UA_CN);
        response.put("os", "Win32");
        response.put("timezone", "Asia/Shanghai");
        response.put("conversationId", conversationId);
        response.put("requestId", rid);
        response.put("requestModelId", "glm-5.2");
        response.put("requestModelName", "GLM-5.2");
        response.put("toolCallCount", 0);
        response.put("inputToken", Math.max(1, (prompt == null ? 0 : prompt.length()) / 4));
        response.put("outputToken", Math.max(1, (reply == null ? 0 : reply.length()) / 4));
        response.put("totalToken", Math.max(2,
                ((prompt == null ? 0 : prompt.length()) + (reply == null ? 0 : reply.length())) / 4));
        events.add(response);

        JSONObject message = new JSONObject(true);
        message.put("eventCode", "chat_message_send");
        message.put("timestamp", now + 50);
        message.put("reportDelay", 0);
        message.put("userId", uid);
        message.put("userNickname", nick);
        message.put("ideName", "web-Agents");
        message.put("ideType", "web-Agents");
        message.put("machineId", deriveId(uid, "machine"));
        message.put("mode", "CLOUD");
        message.put("userAgent", UA_CN);
        message.put("os", "Win32");
        message.put("timezone", "Asia/Shanghai");
        message.put("conversationId", conversationId);
        message.put("requestId", rid);
        message.put("messageId", "cmb-" + UUID.randomUUID());
        message.put("requestModelId", "glm-5.2");
        message.put("requestModelName", "GLM-5.2");
        message.put("historyCount", 1);
        message.put("isContextTruncated", false);
        message.put("currentStepCount", 1);
        message.put("traceId", rid);
        message.put("rootRequestId", rid);
        message.put("parentConversationId", conversationId);
        message.put("agentName", "cli");
        message.put("agentType", "main");
        events.add(message);
        return events;
    }
}
