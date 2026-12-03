package top.srcrs.workbuddy;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 国际版（www.workbuddy.ai）每日活跃链与等级任务。
 *
 * <p>国际版的「每日奖励」不是签到，而是一条活跃链：先探测活动是否开放、今天是否已领，
 * 再分别用三种互补方式点亮活跃：</p>
 * <ol>
 *   <li>{@code POST /v2/report} 活跃上报 → 点亮成长中心「连登」并回读天数；</li>
 *   <li>{@code POST /v2/chat/completions} 保活对话 → 维持「账号有调用」（免费模型，不耗积分）；</li>
 *   <li>{@code POST /console/as/conversations/} 网页会话 → 上游「当日活跃」只认这一发。</li>
 * </ol>
 *
 * <p>等级任务默认<b>只读</b>：官方 provider 标记 {@code growth:false}，没有可验证的结算协议，
 * 因此只读取状态，服务端已 completed/claimed 时才领奖，不伪造事件冒充完成。</p>
 *
 * @author srcrs
 */
public final class WbIntl {

    public static final String BASE = "https://www.workbuddy.ai";
    private static final String STATUS_PATH = "/billing/meter/checkin-activity-status";
    private static final String CLAIM_PATH = "/v2/billing/meter/daily-checkin";
    private static final String CHAT_PATH = "/v2/chat/completions";
    private static final String REPORT_PATH = "/v2/report";
    private static final String STREAK_PATH = "/activity/growth/streak";
    private static final String WEB_CONVERSATIONS_PATH = "/console/as/conversations/";
    private static final String CREDIT_SUMMARY_PATH = "/billing/meter/get-user-resource-summary";
    private static final String UA = "WorkBuddy/5.5.2 WorkBuddy AI/5.5.2 CLI/2.137.1";
    private static final String CHAT_UA = "WorkBuddy/5.8.4 workbuddy-ai/5.8.4 CLI/2.161.0";
    private static final String CHAT_IDE_VERSION = "5.8.4";
    private static final String WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/152.0.0.0 Safari/537.36";
    private static final String[] DEFAULT_MODELS = {
            "deepseek-v4.1-flash", "hy3", "hy4-preview", "hy4-preview-f"};
    private static final List<String> TARGET_TASKS = Arrays.asList(
            "first_chat", "skill_installed", "wechat_linked", "expert_summoned", "template_used");
    private static final Map<String, String> TASK_LABELS = new LinkedHashMap<>();
    private static final String[] TASKS_SOURCES = {"level", "desktop", "mp"};

    static {
        TASK_LABELS.put("first_chat", "完成一次对话");
        TASK_LABELS.put("skill_installed", "完成技能安装");
        TASK_LABELS.put("wechat_linked", "链接微信");
        TASK_LABELS.put("expert_summoned", "召唤一次专家");
        TASK_LABELS.put("template_used", "使用一次模板");
    }

    private WbIntl() {
    }

    /**
     * 一个国际版账号
     */
    public static final class Account {

        public final String note;
        public final String token;
        public final String uid;
        public final String refreshToken;

        Account(String note, String token, String uid, String refreshToken) {
            this.note = note;
            this.token = token;
            this.uid = uid;
            this.refreshToken = refreshToken == null ? "" : refreshToken;
        }
    }

    /**
     * 是否有国际版账号配置
     */
    public static boolean configured() {
        return !WbTokenStore.env("WORKBUDDY_INTL_TOKENS").isEmpty()
                || !WbTokenStore.env("WORKBUDDY_TOKEN").isEmpty();
    }

    /**
     * 解析 WORKBUDDY_INTL_TOKENS：换行或 & 分隔，每行 备注|token|uid|refresh_token
     */
    public static List<Account> parseAccounts() {
        String raw = WbTokenStore.env("WORKBUDDY_INTL_TOKENS");
        if (raw.isEmpty()) {
            raw = WbTokenStore.env("WORKBUDDY_TOKEN");
        }
        List<Account> accounts = new ArrayList<>();
        String[] lines = raw.replace("&", "\n").split("\\r?\\n");
        int index = 0;
        for (String line : lines) {
            index++;
            String value = line.trim();
            while (value.startsWith("\"") || value.startsWith("'")) {
                value = value.substring(1).trim();
            }
            while (value.endsWith("\"") || value.endsWith("'")) {
                value = value.substring(0, value.length() - 1).trim();
            }
            if (value.isEmpty() || value.startsWith("#")) {
                continue;
            }
            String[] parts = value.split("\\|", -1);
            String note = "账号" + index;
            String token = "";
            String uid = "";
            String rt = "";
            if (parts.length == 1) {
                token = parts[0].trim();
            } else if (parts.length == 2) {
                note = parts[0].trim();
                token = parts[1].trim();
            } else if (parts.length == 3) {
                note = parts[0].trim();
                token = parts[1].trim();
                uid = parts[2].trim();
            } else {
                note = parts[0].trim();
                token = parts[1].trim();
                uid = parts[2].trim();
                rt = parts[3].trim();
            }
            if (token.isEmpty()) {
                continue;
            }
            accounts.add(new Account(note, token, uid.isEmpty() ? WbJwt.uid(token) : uid, rt));
        }
        return accounts;
    }

    // ---------- 请求头 ----------

    private static Map<String, String> apiHeaders(String token, String uid) {
        Map<String, String> headers = WbHttp.headers(
                "Accept", "application/json",
                "Content-Type", "application/json",
                "Authorization", "Bearer " + token,
                "User-Agent", UA,
                "X-IDE-Type", "WorkBuddy",
                "X-IDE-Name", "WorkBuddy AI",
                "X-IDE-Version", "5.5.2",
                "X-Product", "WorkBuddy AI");
        if (!uid.isEmpty()) {
            headers.put("X-User-Id", uid);
        }
        return headers;
    }

    private static Map<String, String> growthHeaders(String token, String uid, String platform) {
        Map<String, String> headers = WbHttp.headers(
                "Authorization", "Bearer " + token,
                "Accept", "application/json, text/plain, */*",
                "Content-Type", "application/json",
                "X-Domain", "www.workbuddy.ai",
                "Origin", BASE,
                "Referer", BASE + "/profile/growth-center",
                "User-Agent", CHAT_UA,
                "X-Product", "SaaS");
        if (platform != null && !platform.isEmpty()) {
            headers.put("X-Client-Platform", platform);
        }
        if (!uid.isEmpty()) {
            headers.put("X-User-Id", uid);
        }
        return headers;
    }

    /**
     * 对话链路头族：国际版的渠道校验（11-128）就是按这组头识别客户端的
     */
    private static Map<String, String> chatHeaders(String token, String uid) {
        String traceId = UUID.randomUUID().toString().replace("-", "");
        String spanId = traceId.substring(0, 16);
        Map<String, String> headers = WbHttp.headers(
                "Content-Type", "application/json",
                "Accept", "text/event-stream",
                "User-Agent", CHAT_UA,
                "X-IDE-Type", "WorkBuddy",
                "X-IDE-Name", "WorkBuddy",
                "X-IDE-Version", CHAT_IDE_VERSION,
                "X-Product", "SaaS",
                "X-Agent-Intent", "craft",
                "X-Agent-Purpose", "conversation",
                "X-Agent-Type", "main",
                "X-Private-Data", "true",
                "X-Conversation-ID", UUID.randomUUID().toString(),
                "X-Conversation-Request-ID", UUID.randomUUID().toString().replace("-", ""),
                "X-Root-Request-ID", UUID.randomUUID().toString().replace("-", ""),
                "X-Conversation-Message-ID", UUID.randomUUID().toString().replace("-", ""),
                "X-Request-ID", UUID.randomUUID().toString().replace("-", ""),
                "X-Trace-ID", traceId,
                "traceparent", "00-" + traceId + "-" + spanId + "-01",
                "b3", traceId + "-" + spanId + "-1",
                "X-B3-TraceId", traceId,
                "X-B3-SpanId", spanId,
                "X-B3-Sampled", "1",
                "Accept-Language", "en-US",
                "X-Requested-With", "XMLHttpRequest",
                "X-CodeBuddy-Request", "1",
                "Origin", BASE,
                "Referer", BASE + "/",
                "X-Domain", "www.workbuddy.ai",
                "Authorization", "Bearer " + token);
        if (!uid.isEmpty()) {
            headers.put("X-User-Id", uid);
        }
        return headers;
    }

    // ---------- 单账号流程 ----------

    /**
     * 单账号执行结果
     */
    public static final class Result {

        /** 报告行 */
        public final String line;
        /** 是否至少有一条链路拿到回执（全 401 时判为失败） */
        public final boolean ok;

        Result(String line, boolean ok) {
            this.line = line;
            this.ok = ok;
        }
    }

    /**
     * 跑完一个账号，返回摘要与是否正常
     */
    public static Result run(Account account, WbLog log) {
        String note = account.note;
        Double before = creditTotal(account.token, account.uid);
        if (before == null) {
            log.log("   💰 操作前积分回读失败");
        } else {
            log.log("   💰 操作前剩余积分: " + WbCheckin.clean(before));
        }

        String[] detect = detectActivity(account.token, account.uid);
        boolean available = Boolean.parseBoolean(detect[0]);
        boolean active = Boolean.parseBoolean(detect[1]);
        boolean checked = Boolean.parseBoolean(detect[2]);
        String message = detect[3];
        log.log("   探测: " + message);

        boolean claimOk = false;
        if (available && active && !checked) {
            String[] claim = claimDaily(account.token, account.uid);
            claimOk = Boolean.parseBoolean(claim[0]);
            message = claim[1];
            log.log("   " + (claimOk ? "✅" : "❌") + " 领取: " + message);
        }

        String[] report = reportActivity(account.token, account.uid);
        boolean reportOk = Boolean.parseBoolean(report[0]);
        log.log("   " + (reportOk ? "✅" : "⚠️") + " 活跃上报: " + report[1]);

        String[] keep = keepalive(account.token, account.uid);
        boolean keepOk = Boolean.parseBoolean(keep[0]);
        log.log("   " + (keepOk ? "✅" : "⚠️") + " 保活: " + keep[1]);

        String[] web = webConversation(account.token, account.uid);
        boolean webOk = Boolean.parseBoolean(web[0]);
        log.log("   " + (webOk ? "✅" : "⚠️") + " 网页会话: " + web[1]);

        message = dayNote(message, available, active, checked, claimOk, reportOk, webOk);

        List<String> taskResults = runLevelTasks(account.token, account.uid, log);
        String taskText = taskResults.isEmpty() ? "未执行或未下发" : String.join("；", taskResults);

        Double after = creditTotal(account.token, account.uid);
        String creditText = creditDelta(before, after);
        log.log("   💰 " + creditText);

        String line = "账号 " + note + "：" + message
                + "；活跃上报" + (reportOk ? "成功（" + report[1] + "）" : "未成功（" + report[1] + "）")
                + "；保活" + (keepOk ? "成功（" + keep[1] + "）" : "未成功（" + keep[1] + "）")
                + "；网页会话" + (webOk ? "成功（" + web[1] + "）" : "未成功（" + web[1] + "）")
                + "；" + creditText + "；等级任务：" + taskText;
        // 所有链路都没拿到回执（典型是 AT 失效）时不算正常，否则会被误报成「活动未开放」
        boolean ok = before != null || after != null || claimOk || reportOk || keepOk || webOk
                || !taskResults.isEmpty();
        return new Result(line, ok);
    }

    // ---------- 每日奖励 ----------

    /**
     * 探测活动：返回 {available, active, checked, note}
     */
    private static String[] detectActivity(String token, String uid) {
        WbHttp.Resp resp = WbHttp.postRetry(BASE + STATUS_PATH, apiHeaders(token, uid), "{}", 3, 1, 25);
        JSONObject payload = resp.jsonOrEmpty();
        Object code = payload.get("code");
        JSONObject data = payload.getJSONObject("data");
        boolean available = resp.status() == 200 && code != null
                && "0".equals(String.valueOf(code));
        boolean active = data != null && WbTasks.truthy(data.get("active"));
        boolean checked = data != null && (WbTasks.truthy(data.get("today_checked_in"))
                || WbTasks.truthy(data.get("todayCheckedIn")));
        String note;
        if (!available) {
            String detail = WbTasks.text(payload.get("msg"));
            if (detail.isEmpty()) {
                detail = WbTasks.text(payload.get("message"));
            }
            note = "活动未开放（" + (detail.isEmpty() ? "HTTP " + resp.status() : detail) + "）";
        } else if (checked) {
            note = "今日已领取";
        } else if (active) {
            note = "活动开放，今日未领";
        } else {
            note = "活动已关闭";
        }
        return new String[]{String.valueOf(available), String.valueOf(active),
                String.valueOf(checked), note};
    }

    /**
     * 领取每日奖励；重复领取算已完成
     */
    private static String[] claimDaily(String token, String uid) {
        WbHttp.Resp resp = WbHttp.postRetry(BASE + CLAIM_PATH, apiHeaders(token, uid), "{}", 3, 1, 25);
        JSONObject payload = resp.jsonOrEmpty();
        Object code = payload.get("code");
        String message = WbTasks.text(payload.get("msg"));
        if (message.isEmpty()) {
            message = WbTasks.text(payload.get("message"));
        }
        if (resp.status() == 200 && code != null && "0".equals(String.valueOf(code))) {
            JSONObject data = payload.getJSONObject("data");
            if (data == null) {
                data = new JSONObject();
            }
            Object gained = data.get("credit");
            if (gained == null) {
                gained = data.get("credits");
            }
            if (gained == null) {
                gained = data.get("reward");
            }
            if (gained == null) {
                gained = data.get("amount");
            }
            if (WbTasks.truthy(data.get("credit_delayed")) || WbTasks.truthy(data.get("creditDelayed"))) {
                return new String[]{"true", "领取成功，积分待入账"};
            }
            return new String[]{"true", gained == null ? "领取成功（未返回积分数）"
                    : "领取成功 +" + gained};
        }
        String lower = message.toLowerCase();
        boolean duplicate = message.contains("已签") || message.contains("已领") || lower.contains("already");
        if ((resp.status() == 400 || resp.status() == 409) && duplicate) {
            return new String[]{"true", "今日已领取"};
        }
        return new String[]{"false", message.isEmpty() ? "HTTP " + resp.status() : message};
    }

    /**
     * 活跃上报（点亮连登）并回读天数
     */
    private static String[] reportActivity(String token, String uid) {
        if (uid.isEmpty()) {
            return new String[]{"false", "缺少账号 uid，无法上报活跃"};
        }
        long now = System.currentTimeMillis();
        String conversationId = "wbintl-" + UUID.randomUUID().toString().replace("-", "");
        JSONObject event = new JSONObject(true);
        event.put("eventCode", "chat_request_send");
        event.put("timestamp", now);
        event.put("reportDelay", 0);
        event.put("mode", "craft");
        event.put("conversationId", conversationId);
        event.put("requestId", conversationId);
        event.put("inputLength", 12);
        event.put("requestModelId", "deepseek-v4.1-flash");
        event.put("requestModelName", "DeepSeek V4.1 Flash");
        event.put("isPlan", false);
        event.put("isAutoExecuteTerminal", false);
        event.put("isAutoModify", false);
        event.put("codebaseEnable", false);
        event.put("maxToken", 0);
        event.put("maxSteps", 0);
        event.put("temperature", 0);
        event.put("maxRetries", 0);
        event.put("mentionContexts", new JSONArray());
        event.put("knowledgeId", new JSONArray());
        event.put("knowledgeName", new JSONArray());
        event.put("codebaseId", "");
        event.put("mentionContextCount", 0);
        event.put("command", "");
        event.put("expertId", "");
        event.put("recommendId", "");
        event.put("skillId", "");
        event.put("skillCount", 0);
        event.put("totalCount", 0);
        event.put("fileUri", "");
        event.put("presentAt", now);
        event.put("traceId", "");
        event.put("rootRequestId", conversationId);
        event.put("parentConversationId", conversationId);
        event.put("agentName", "default");
        event.put("agentType", "conversation");
        event.put("userId", uid);
        JSONArray payload = new JSONArray();
        payload.add(event);
        WbHttp.Resp resp = WbHttp.post(BASE + REPORT_PATH, apiHeaders(token, uid),
                JSON.toJSONString(payload), 25);
        JSONObject body = resp.json();
        if (resp.status() != 200 || body == null || !body.containsKey("code")
                || !"0".equals(String.valueOf(body.get("code")))) {
            return new String[]{"false", "上报未确认: HTTP " + resp.status()
                    + " code=" + (body == null ? null : body.get("code"))};
        }
        WbHttp.Resp streak = WbHttp.get(BASE + STREAK_PATH, apiHeaders(token, uid), 20);
        JSONObject streakPayload = streak.json();
        if (streak.status() != 200 || streakPayload == null
                || !"0".equals(String.valueOf(streakPayload.get("code")))) {
            return new String[]{"false", "上报请求已接受但回读失败"};
        }
        JSONObject data = streakPayload.getJSONObject("data");
        JSONObject streakData = data == null ? null : data.getJSONObject("streak");
        Object days = streakData == null ? null : streakData.get("days");
        if (!(days instanceof Number)) {
            return new String[]{"false", "上报请求已接受但回读失败: 缺少有效 days"};
        }
        return new String[]{"true", "活跃上报成功，连登 " + ((Number) days).intValue() + " 天"};
    }

    /**
     * 保活对话：发一次最小流式请求，维持「账号有调用」
     */
    private static String[] keepalive(String token, String uid) {
        String last = "";
        for (String model : models()) {
            JSONObject body = new JSONObject(true);
            body.put("model", model);
            body.put("stream", true);
            body.put("max_tokens", 16);
            JSONArray messages = new JSONArray();
            JSONObject system = new JSONObject(true);
            system.put("role", "system");
            system.put("content", "You are a helpful assistant.");
            JSONObject user = new JSONObject(true);
            user.put("role", "user");
            user.put("content", "hi");
            messages.add(system);
            messages.add(user);
            body.put("messages", messages);
            int status = WbHttp.postStream(BASE + CHAT_PATH, chatHeaders(token, uid),
                    JSON.toJSONString(body), 60, line -> {
                    });
            if (status == 200) {
                return new String[]{"true", model};
            }
            if (status == 403) {
                last = "HTTP 403（模型无权限，非账号风控）";
            } else {
                last = "HTTP " + status;
            }
        }
        return new String[]{"false", last.isEmpty() ? "未知错误" : last};
    }

    /**
     * 网页会话：当日活跃计数只认这一发，逐个免费模型尝试
     */
    private static String[] webConversation(String token, String uid) {
        if (uid.isEmpty()) {
            return new String[]{"false", "缺少账号 uid，无法建网页会话"};
        }
        String last = "";
        for (String model : models()) {
            Map<String, String> headers = WbHttp.headers(
                    "Content-Type", "application/json",
                    "Accept", "application/json, text/plain, */*",
                    "User-Agent", WEB_UA,
                    "Origin", BASE,
                    "Referer", BASE + "/app",
                    "Authorization", "Bearer " + token,
                    "X-User-Id", uid);
            JSONObject body = new JSONObject(true);
            body.put("prompt", "Hi");
            body.put("model", model);
            body.put("conversationOrigin", "workbuddy-app");
            JSONArray plugins = new JSONArray();
            JSONObject plugin = new JSONObject(true);
            plugin.put("name", "weixinpay");
            plugin.put("marketplace", "codebuddy-builtin");
            plugins.add(plugin);
            body.put("plugins", plugins);
            WbHttp.Resp resp = WbHttp.post(BASE + WEB_CONVERSATIONS_PATH, headers,
                    JSON.toJSONString(body), 40);
            JSONObject payload = resp.jsonOrEmpty();
            JSONObject data = payload.getJSONObject("data");
            String id = data == null ? "" : WbTasks.text(data.get("id"));
            if (id.isEmpty() && data != null) {
                id = WbTasks.text(data.get("conversationId"));
            }
            Object code = payload.get("code");
            if (resp.status() == 200 && (code == null || "0".equals(String.valueOf(code)))
                    && !id.isEmpty()) {
                return new String[]{"true", "网页会话已创建"};
            }
            last = "HTTP " + resp.status() + " code=" + code;
        }
        return new String[]{"false", last.isEmpty() ? "网页会话创建失败（模型链全部未建成）" : last};
    }

    /**
     * 活动未开启但活跃链路有回执时，明确区分「活跃已更新」与「积分已到账」
     */
    private static String dayNote(String message, boolean available, boolean active, boolean checked,
                                  boolean claimOk, boolean reportOk, boolean webOk) {
        if (claimOk || !(reportOk || webOk)) {
            return message;
        }
        List<String> reasons = new ArrayList<>();
        if (reportOk) {
            reasons.add("连登已点亮");
        }
        if (webOk) {
            reasons.add("网页会话已建");
        }
        String joined = String.join("、", reasons);
        if (!(available && active && !checked)) {
            return "活动未开启；活跃链路已更新（" + joined + "），未调用每日签到，积分未确认";
        }
        return message + "；活跃链路已更新（" + joined + "），但未取得签到奖励回执，积分未确认";
    }

    // ---------- 等级任务（只读） ----------

    /**
     * 等级任务：默认只读，服务端已达标才领奖，不发送没有官方协议依据的事件
     */
    private static List<String> runLevelTasks(String token, String uid, WbLog log) {
        Map<String, JSONObject> rows = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        for (String source : TASKS_SOURCES) {
            String platform = "mp".equals(source) ? "miniprogram" : null;
            String path = "level".equals(source) ? "/activity/growth/tasks" : "/v2/activity/growth/tasks";
            WbHttp.Resp resp = WbHttp.get(BASE + path,
                    growthHeaders(token, uid, platform), 25);
            JSONObject payload = resp.json();
            if (resp.status() != 200 || payload == null
                    || !"0".equals(String.valueOf(payload.get("code")))) {
                errors.add(path + " HTTP " + resp.status());
                continue;
            }
            JSONObject data = payload.getJSONObject("data");
            JSONArray tasks = data == null ? null : data.getJSONArray("tasks");
            if (tasks == null) {
                errors.add(path + " 未返回 tasks 列表");
                continue;
            }
            for (int i = 0; i < tasks.size(); i++) {
                JSONObject row = tasks.getJSONObject(i);
                if (row == null) {
                    continue;
                }
                String code = taskCode(row);
                if (!TARGET_TASKS.contains(code)) {
                    continue;
                }
                JSONObject item = new JSONObject(true);
                item.putAll(row);
                item.put("_source", source);
                JSONObject old = rows.get(code);
                if (old == null || mergeRank(item) > mergeRank(old)) {
                    rows.put(code, item);
                }
            }
        }
        if (!errors.isEmpty()) {
            log.log("   ⚠️等级任务列表部分失败: " + String.join("；", errors));
        }
        List<String> results = new ArrayList<>();
        if (rows.isEmpty()) {
            log.log("   ⏭️等级任务: 当前账号未下发或列表不可用");
            return results;
        }
        for (String code : TARGET_TASKS) {
            String label = TASK_LABELS.get(code);
            JSONObject row = rows.get(code);
            if (row == null) {
                log.log("   ⏭️" + label + ": 未下发");
                continue;
            }
            String status = taskStatus(row);
            if (isClaimed(row)) {
                log.log("   ✅" + label + ": 已领取");
                results.add(label + "=已领取");
                continue;
            }
            if ("mp".equals(WbTasks.text(row.get("_source")))) {
                log.log("   ⏭️" + label + ": 仅小程序口径下发，当前不伪造 MP 事件");
                results.add(label + "=仅 MP 下发，未执行");
                continue;
            }
            if ("wechat_linked".equals(code)) {
                String note = "completed".equals(status)
                        ? "服务端已达标，需官方客户端确认绑定" : "需客户端绑定微信";
                log.log("   ⚠️" + label + ": " + note + "，本轮不伪造完成");
                results.add(label + "=" + note);
                continue;
            }
            if (WbTasks.truthy(row.get("locked"))) {
                log.log("   ⏭️" + label + ": 未解锁");
                results.add(label + "=未解锁");
                continue;
            }
            if (isReady(row)) {
                String[] claim = claimTask(token, uid, code, log);
                log.log("   " + ("true".equals(claim[0]) ? "🎁" : "⚠️") + label + ": " + claim[1]);
                results.add(label + "=" + claim[1]);
                continue;
            }
            String state = progressText(row);
            log.log("   ℹ️" + label + ": 国际版上游未开放自动任务事件，只读（" + state + "）");
            results.add(label + "=只读（" + state + "）");
        }
        return results;
    }

    private static String[] claimTask(String token, String uid, String code, WbLog log) {
        WbHttp.Resp resp = WbHttp.post(BASE + "/activity/growth/tasks/" + code + "/claim",
                growthHeaders(token, uid, null), "{}", 20);
        JSONObject payload = resp.jsonOrEmpty();
        Object businessCode = payload.get("code");
        JSONObject data = payload.getJSONObject("data");
        if (data == null) {
            data = new JSONObject();
        }
        String message = WbTasks.text(payload.get("msg"));
        boolean already = WbTasks.truthy(data.get("already_claimed"))
                || message.toLowerCase().contains("already") || message.contains("已领取");
        boolean hasReward = false;
        for (String key : new String[]{"credit", "energy", "reward", "reward_credit", "reward_energy"}) {
            Object value = data.get(key);
            if (value != null && !"".equals(String.valueOf(value)) && !"0".equals(String.valueOf(value))) {
                hasReward = true;
                break;
            }
        }
        if (!(resp.status() == 200 && businessCode != null
                && "0".equals(String.valueOf(businessCode))
                && (already || hasReward || WbTasks.truthy(data.get("claimed"))))) {
            return new String[]{"false", "领奖未确认 HTTP " + resp.status() + " code=" + businessCode};
        }
        // 领奖后必须回读 claimed，只收到 HTTP 200 不算完成
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) {
                WbHttp.sleep(1);
            }
            JSONObject row = fetchOne(token, uid, code);
            if (row != null && isClaimed(row)) {
                return new String[]{"true", "已领取（回读确认）"};
            }
        }
        return new String[]{"false", "领奖已提交但回读仍未确认"};
    }

    private static JSONObject fetchOne(String token, String uid, String code) {
        WbHttp.Resp resp = WbHttp.get(BASE + "/v2/activity/growth/tasks",
                growthHeaders(token, uid, null), 25);
        JSONObject payload = resp.json();
        JSONObject data = payload == null ? null : payload.getJSONObject("data");
        JSONArray tasks = data == null ? null : data.getJSONArray("tasks");
        if (tasks == null) {
            return null;
        }
        for (int i = 0; i < tasks.size(); i++) {
            JSONObject row = tasks.getJSONObject(i);
            if (row != null && code.equals(taskCode(row))) {
                return row;
            }
        }
        return null;
    }

    // ---------- 积分 ----------

    /**
     * 剩余积分合计；失败返回 null
     */
    public static Double creditTotal(String token, String uid) {
        WbHttp.Resp resp = WbHttp.postRetry(BASE + CREDIT_SUMMARY_PATH,
                apiHeaders(token, uid), "{}", 3, 1, 25);
        JSONObject payload = resp.json();
        if (payload == null) {
            return null;
        }
        JSONObject data = payload.getJSONObject("data");
        JSONArray packages = data == null ? null : data.getJSONArray("Packages");
        if (packages == null) {
            return null;
        }
        double total = 0;
        for (int i = 0; i < packages.size(); i++) {
            JSONObject item = packages.getJSONObject(i);
            if (item == null) {
                continue;
            }
            Object remain = item.get("CycleRemainCapacity");
            try {
                total += remain == null ? 0 : Double.parseDouble(String.valueOf(remain));
            } catch (NumberFormatException ignored) {
                // 字段异常按 0 处理
            }
        }
        return total;
    }

    private static String creditDelta(Double before, Double after) {
        if (before == null && after == null) {
            return "积分回读失败，本轮无变化";
        }
        if (before == null) {
            return "操作后剩余积分 " + WbCheckin.clean(after) + "（操作前读取失败）";
        }
        if (after == null) {
            return "操作前剩余积分 " + WbCheckin.clean(before) + "（操作后读取失败）";
        }
        double delta = after - before;
        String sign = delta > 0 ? "+" : "";
        String note = Math.abs(delta) < 0.0001 ? "本轮无变化" : sign + WbCheckin.clean(delta);
        return "积分 " + WbCheckin.clean(before) + " → " + WbCheckin.clean(after) + "（" + note + "）";
    }

    // ---------- 小工具 ----------

    private static List<String> models() {
        String raw = WbTokenStore.env("WORKBUDDY_INTL_MODELS");
        List<String> models = new ArrayList<>();
        if (!raw.isEmpty()) {
            for (String item : raw.split(",")) {
                if (!item.trim().isEmpty()) {
                    models.add(item.trim());
                }
            }
        }
        if (models.isEmpty()) {
            models.addAll(Arrays.asList(DEFAULT_MODELS));
        }
        return models;
    }

    private static String taskCode(JSONObject row) {
        String code = WbTasks.text(row.get("task_code"));
        return code.isEmpty() ? WbTasks.text(row.get("code")) : code;
    }

    private static String taskStatus(JSONObject row) {
        String status = WbTasks.text(row.get("accept_status"));
        if (status.isEmpty()) {
            status = WbTasks.text(row.get("status"));
        }
        return status.toLowerCase();
    }

    private static boolean isClaimed(JSONObject row) {
        return "claimed".equals(taskStatus(row)) || WbTasks.truthy(row.get("claimed"));
    }

    private static boolean isReady(JSONObject row) {
        String status = taskStatus(row);
        if ("completed".equals(status)) {
            return true;
        }
        if (!"accepted".equals(status)) {
            return false;
        }
        JSONObject progress = row.getJSONObject("progress");
        Integer current = progress == null ? null : WbTasks.asInt(progress.get("current"));
        Integer target = progress == null ? null : WbTasks.asInt(progress.get("target"));
        return target != null && target > 0 && current != null && current >= target;
    }

    private static String progressText(JSONObject row) {
        JSONObject progress = row.getJSONObject("progress");
        Integer current = progress == null ? null : WbTasks.asInt(progress.get("current"));
        Integer target = progress == null ? null : WbTasks.asInt(progress.get("target"));
        return taskStatus(row) + " " + (current == null ? "-" : current) + "/"
                + (target == null ? "-" : target);
    }

    /**
     * 合并三套口径时的优先级：mp > desktop > level，其次按状态新旧
     */
    private static int mergeRank(JSONObject row) {
        String source = WbTasks.text(row.get("_source"));
        String status = taskStatus(row);
        int rank = 0;
        if ("mp".equals(source)) {
            rank += 30;
        } else if ("desktop".equals(source)) {
            rank += 20;
        } else {
            rank += 10;
        }
        if ("claimed".equals(status)) {
            rank += 4;
        } else if ("completed".equals(status)) {
            rank += 3;
        } else if ("accepted".equals(status)) {
            rank += 2;
        }
        return rank;
    }
}
