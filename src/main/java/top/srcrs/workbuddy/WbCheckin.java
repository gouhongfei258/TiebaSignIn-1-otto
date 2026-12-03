package top.srcrs.workbuddy;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 签到、签到活动读数、每日活跃与积分查询。
 *
 * <p>三条口径必须分清，否则报告会自相矛盾：</p>
 * <ul>
 *   <li><b>签到连签</b>：{@code /v2/billing/meter/checkin-activity-status} 的 streak_days，只跟签到有关；</li>
 *   <li><b>活跃连签</b>：成长中心热力墙的 {@code growth/streak}，只认使用类事件；</li>
 *   <li><b>积分</b>：{@code get-user-resource-summary} 的剩余合计，领取成功与否以它为准。</li>
 * </ul>
 *
 * @author srcrs
 */
public final class WbCheckin {

    private static final String STATUS_PATH = "/v2/billing/meter/checkin-activity-status";
    private static final String CLAIM_PATH = "/v2/billing/meter/daily-checkin";
    private static final String ACTIVITY_STATE = "workbuddy_activity_state.json";

    private WbCheckin() {
    }

    // ---------- 签到活动读数 ----------

    /**
     * 签到活动状态（只读）
     */
    public static JSONObject statusData(String token, String uid) {
        WbHttp.Resp resp = WbHttp.postRetry(WbEvents.BASE + STATUS_PATH,
                WbEvents.apiHeaders(token, uid), "{}", 3, 2, 20);
        JSONObject payload = resp.jsonOrEmpty();
        JSONObject data = payload.getJSONObject("data");
        return data == null ? new JSONObject() : data;
    }

    /**
     * 签到读数尾注：签到连签 / 累计积分 / 连签奖励日 / 到期预警
     */
    public static String tail(String token, String uid) {
        JSONObject data = statusData(token, uid);
        if (data.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        Object streakDays = data.get("streak_days");
        if (streakDays != null) {
            parts.add("签到连签" + streakDays + "天");
        }
        Object total = data.get("total_credits");
        if (total != null) {
            parts.add("累计" + total);
        }
        if (WbTasks.truthy(data.get("is_streak_day"))) {
            parts.add("🎉今日为连签奖励日");
        } else if (data.get("next_streak_day") != null) {
            parts.add("距下一连签奖励 " + data.get("next_streak_day") + " 天");
        }
        String warn = activityWarn(data);
        if (!warn.isEmpty()) {
            parts.add(warn);
        }
        return parts.isEmpty() ? "" : "（" + String.join("，", parts) + "）";
    }

    /**
     * 签到活动到期预警：距 end_time 不足 7 天或已关闭时给出提示
     */
    private static String activityWarn(JSONObject data) {
        String name = WbTasks.text(data.get("activity_name"));
        if (name.isEmpty()) {
            name = "签到活动";
        }
        if (Boolean.FALSE.equals(data.get("active"))) {
            return "⚠️" + name + "已结束";
        }
        String raw = WbTasks.text(data.get("end_time"));
        if (raw.length() < 19) {
            return "";
        }
        try {
            LocalDateTime end = LocalDateTime.parse(raw.substring(0, 19),
                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            LocalDateTime now = WbTime.now();
            long days = ChronoUnit.DAYS.between(now.toLocalDate(), end.toLocalDate());
            if (days < 0) {
                return "⚠️" + name + "已到期";
            }
            if (days <= 7) {
                String when = end.toLocalDate().equals(now.toLocalDate())
                        ? "今日" : end.getMonthValue() + "-" + end.getDayOfMonth();
                return "⚠️" + name + when + "结束";
            }
        } catch (Exception ignored) {
            return "";
        }
        return "";
    }

    // ---------- 每日签到 ----------

    /**
     * 每日签到：先查状态，确认在活动期且今天未签才 POST；成功与否都回读确认
     *
     * @param statusOut 长度 1 的数组，回传「今天是否确实已签」
     */
    public static void sign(String token, String uid, String nick, WbLog log, boolean[] statusOut) {
        WbHttp.Resp statusResp = WbHttp.postRetry(WbEvents.BASE + STATUS_PATH,
                WbEvents.apiHeaders(token, uid), "{}", 3, 2, 20);
        JSONObject statusPayload = statusResp.jsonOrEmpty();
        if (isEnterpriseDenial(statusResp.status(), statusPayload)) {
            log.log("   🏢 企业版账号：上游不支持签到与个人成长任务（本次跳过）");
            return;
        }
        if (!statusResp.ok()) {
            log.log("   ❌签到状态查询失败: HTTP " + statusResp.status());
            return;
        }
        if (!WbTasks.apiCodeOk(statusPayload.get("code"))) {
            log.log("   ❌签到状态查询失败: " + WbTasks.cut(WbTasks.text(statusPayload.get("msg")), 60));
            return;
        }
        JSONObject data = statusPayload.getJSONObject("data");
        if (data == null) {
            data = new JSONObject();
        }
        if (Boolean.FALSE.equals(data.get("active"))) {
            String name = WbTasks.text(data.get("activity_name"));
            log.log("   ℹ️签到活动未开启" + (name.isEmpty() ? "" : "（" + name + "）"));
            dailyActivity(token, uid, nick, log);
            return;
        }
        if (WbTasks.truthy(data.get("today_checked_in"))) {
            log.log("   ✅签到: 今天已签到" + tail(token, uid));
            if (statusOut != null && statusOut.length > 0) {
                statusOut[0] = true;
            }
            dailyActivity(token, uid, nick, log);
            return;
        }

        WbHttp.Resp claimResp = WbHttp.postRetry(WbEvents.BASE + CLAIM_PATH,
                WbEvents.apiHeaders(token, uid), "{}", 3, 2, 20);
        JSONObject claimPayload = claimResp.jsonOrEmpty();
        if (isEnterpriseDenial(claimResp.status(), claimPayload)) {
            log.log("   🏢 企业版账号：上游不支持签到与个人成长任务（本次跳过）");
            return;
        }
        if (isRetryableCheckinFailure(claimResp.status(), claimPayload)) {
            log.log("   ⏳签到瞬时失败（HTTP 500 / code 10001）：官方要求稍后重试，"
                    + "本轮不判定失败，下次运行会自动补签");
            return;
        }
        if (!claimResp.ok()) {
            log.log("   ❌签到失败: HTTP " + claimResp.status());
            return;
        }
        Integer code = claimPayload.getInteger("code");
        JSONObject claimData = claimPayload.getJSONObject("data");
        if (claimData == null) {
            claimData = new JSONObject();
        }
        String message = WbTasks.text(claimPayload.get("msg"));
        Object credit = claimData.get("credit");
        boolean creditDelayed = WbTasks.truthy(claimData.get("credit_delayed"));
        if (WbTasks.apiCodeOk(code) && (credit != null || creditDelayed)) {
            String reward = credit != null ? "+" + credit + "积分" : "积分待入账（credit_delayed=true）";
            log.log("   ✅签到成功 " + reward + tail(token, uid));
            if (statusOut != null && statusOut.length > 0) {
                statusOut[0] = true;
            }
            dailyActivity(token, uid, nick, log);
            return;
        }
        String lower = message.toLowerCase();
        if (WbTasks.apiCodeOk(code) && (lower.contains("已签到") || lower.contains("已领取")
                || lower.contains("already"))) {
            log.log("   ✅签到: " + message + tail(token, uid));
            if (statusOut != null && statusOut.length > 0) {
                statusOut[0] = true;
            }
            dailyActivity(token, uid, nick, log);
            return;
        }
        if (code != null && code == 10001) {
            JSONObject fresh = statusData(token, uid);
            if (WbTasks.truthy(fresh.get("today_checked_in"))) {
                log.log("   ✅签到: 状态回读确认今日已签" + tail(token, uid));
                if (statusOut != null && statusOut.length > 0) {
                    statusOut[0] = true;
                }
            } else {
                log.log("   ❌签到未确认: code 10001 但状态未显示今日已签 " + WbTasks.cut(message, 60));
            }
            dailyActivity(token, uid, nick, log);
            return;
        }
        log.log("   ❌签到未确认: " + (message.isEmpty()
                ? "code " + code + "，回执缺少 credit" : WbTasks.cut(message, 80)));
        dailyActivity(token, uid, nick, log);
    }

    /**
     * 企业版账号判定：403「growth system is only available for personal users」
     * 或 400 + code 10001 + 企业文案
     */
    public static boolean isEnterpriseDenial(int status, JSONObject payload) {
        String blob = JSON.toJSONString(payload == null ? new JSONObject() : payload).toLowerCase();
        if (status == 403) {
            return blob.contains("growth system") || blob.contains("personal user")
                    || (blob.contains("成长") && blob.contains("个人"));
        }
        Integer code = payload == null ? null : payload.getInteger("code");
        if ((status == 400 || status == 0) && code != null && code == 10001) {
            return blob.contains("企业") || blob.contains("enterprise");
        }
        return false;
    }

    /**
     * 签到瞬时失败：HTTP 500 + code 10001 + 「稍后重试」才排队补签，业务错误不重试
     */
    private static boolean isRetryableCheckinFailure(int status, JSONObject payload) {
        Integer code = payload.getInteger("code");
        String message = WbTasks.text(payload.get("msg"));
        return status == 500 && code != null && code == 10001
                && (message.contains("稍后") || message.toLowerCase().contains("retry"));
    }

    // ---------- 每日活跃（热力墙） ----------

    /**
     * 点亮成长中心活跃连登：签到接口只推进签到活动自己的连签，
     * 热力墙只认 {@code /v2/report} 的 chat_request_send。
     */
    public static void dailyActivity(String token, String uid, String nick, WbLog log) {
        File stateFile = new File(WbTokenStore.stateDir(), ACTIVITY_STATE);
        String today = WbTime.today().toString();
        JSONObject state = readState(stateFile);
        if (today.equals(WbTasks.text(state.get(uid)))) {
            log.log("   🔥每日活跃: 今日已上报，跳过");
            return;
        }
        Integer score = heatmapScore(token, uid);
        if (score != null && score > 0) {
            log.log("   🔥每日活跃: 热力图已有点数 " + score + " 分，无需补");
            markDone(state, stateFile, uid, today, log);
            return;
        }

        long now = System.currentTimeMillis();
        String conversationId = WbEvents.newConversationId();
        String requestId = WbEvents.newMessageId();
        JSONObject event = new JSONObject(true);
        event.put("eventCode", "chat_request_send");
        event.put("timestamp", now);
        event.put("reportDelay", 0);
        event.put("mode", "craft");
        event.put("conversationId", conversationId);
        event.put("requestId", requestId);
        event.put("inputLength", 12);
        event.put("requestModelId", "deepseek-v4-flash");
        event.put("requestModelName", "DeepSeek V4 Flash");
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
        event.put("rootRequestId", requestId);
        event.put("parentConversationId", conversationId);
        event.put("agentName", "default");
        event.put("agentType", "conversation");
        event.put("userId", uid);

        JSONArray events = new JSONArray();
        events.add(event);
        Map<String, String> headers = WbHttp.headers(
                "Origin", WbEvents.CBDOMAIN,
                "Referer", WbEvents.CBDOMAIN + "/",
                "User-Agent", WbEvents.UA_CN,
                "X-User-Id", uid,
                "X-Domain", "copilot.tencent.com",
                "Authorization", "Bearer " + token,
                "Content-Type", "application/json");
        int status = WbEvents.report(token, uid, nick, events, WbEvents.CBDOMAIN, headers);
        if (status != 200 && status != 201) {
            log.log("   🔥每日活跃: 上报失败 HTTP " + status);
            return;
        }
        // HTTP 200 只代表事件已受理，必须由热力图 score 确认真正计分
        Integer fresh = heatmapScore(token, uid);
        if (fresh == null) {
            log.log("   🔥每日活跃: 合成事件已发送，热力图回读失败（不写本地完成标记）");
        } else if (fresh > 0) {
            log.log("   🔥每日活跃: 热力图已点亮 " + fresh + " 分");
        } else {
            log.log("   🔥每日活跃: 合成事件未计分，尝试一次真实对话兜底");
            WbChat.ChatResult chat = WbChat.chat(token, uid, "activity", "你好，回答OK即可");
            if (chat.ok()) {
                WbHttp.sleep(3);
                fresh = heatmapScore(token, uid);
                if (fresh != null && fresh > 0) {
                    log.log("   🔥每日活跃: 真实对话兜底成功，热力图 " + fresh + " 分");
                }
            } else {
                log.log("   🔥每日活跃: 真实对话未建立会话");
            }
        }
        if (fresh == null || fresh <= 0) {
            log.log("   🔥每日活跃: 今日计分仍未确认，下轮继续重试");
            return;
        }
        markDone(state, stateFile, uid, today, log);
        JSONObject streak = streak(token, uid);
        JSONObject streakData = streak.getJSONObject("streak");
        Object days = streakData == null ? null : streakData.get("days");
        if (days == null || "0".equals(String.valueOf(days))) {
            log.log("   🔥每日活跃: 已上报，连登读数稍后刷新");
        } else {
            log.log("   🔥每日活跃: 已点亮，连登 " + days + " 天");
        }
    }

    private static void markDone(JSONObject state, File stateFile, String uid, String today, WbLog log) {
        state.put(uid, today);
        try {
            Files.write(stateFile.toPath(), JSON.toJSONString(state).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.log("   🔥每日活跃: 本地去重状态保存失败 " + WbTasks.cut(e.toString(), 50));
        }
    }

    private static JSONObject readState(File stateFile) {
        if (!stateFile.isFile()) {
            return new JSONObject(true);
        }
        try {
            JSONObject parsed = WbHttp.parse(new String(Files.readAllBytes(stateFile.toPath()),
                    StandardCharsets.UTF_8));
            return parsed == null ? new JSONObject(true) : parsed;
        } catch (Exception e) {
            return new JSONObject(true);
        }
    }

    /**
     * 读取热力图今日 score；未找到或失败返回 null
     */
    public static Integer heatmapScore(String token, String uid) {
        WbHttp.Resp resp = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/heatmap",
                WbEvents.apiHeaders(token, uid), 20);
        JSONObject payload = resp.json();
        if (payload == null) {
            return null;
        }
        JSONObject data = payload.getJSONObject("data");
        if (data == null) {
            return null;
        }
        Object todayValue = data.get("today");
        String today;
        if (todayValue instanceof JSONObject) {
            today = WbTasks.cut(WbTasks.text(((JSONObject) todayValue).get("date")), 10);
        } else {
            today = WbTasks.cut(WbTasks.text(todayValue), 10);
        }
        if (today.isEmpty()) {
            today = WbTime.today().toString();
        }
        JSONArray cells = data.getJSONArray("cells");
        if (cells == null) {
            return null;
        }
        for (int i = 0; i < cells.size(); i++) {
            JSONObject cell = cells.getJSONObject(i);
            if (cell == null) {
                continue;
            }
            if (!today.equals(WbTasks.cut(WbTasks.text(cell.get("date")), 10))) {
                continue;
            }
            Object score = cell.get("score");
            if (score instanceof Number) {
                return ((Number) score).intValue();
            }
        }
        return null;
    }

    /**
     * 成长中心活跃连登读数
     */
    public static JSONObject streak(String token, String uid) {
        WbHttp.Resp resp = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/streak",
                WbEvents.apiHeaders(token, uid), 20);
        JSONObject payload = resp.jsonOrEmpty();
        JSONObject data = payload.getJSONObject("data");
        return data == null ? new JSONObject() : data;
    }

    /**
     * 能量余额
     */
    public static Object energy(String token, String uid) {
        WbHttp.Resp resp = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/energy",
                WbEvents.apiHeaders(token, uid), 20);
        JSONObject data = resp.jsonOrEmpty().getJSONObject("data");
        return data == null ? null : data.get("balance");
    }

    /**
     * 成长资料（等级等）
     */
    public static JSONObject profile(String token, String uid) {
        WbHttp.Resp resp = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/profile",
                WbEvents.apiHeaders(token, uid), 25);
        JSONObject payload = resp.jsonOrEmpty();
        JSONObject data = payload.getJSONObject("data");
        return data == null ? new JSONObject() : data;
    }

    // ---------- 积分与用量 ----------

    /**
     * 积分查询结果
     */
    public static final class Credits {

        public String text = "";
        public Double totalRemain;
        public String expiryLine = "";
    }

    /**
     * 积分查询：剩余合计 + 各套餐明细 + 到期提醒
     */
    public static Credits credits(String token, String uid) {
        Credits credits = new Credits();
        WbHttp.Resp resp = WbHttp.postRetry(WbEvents.BASE + "/billing/meter/get-user-resource-summary",
                WbEvents.apiHeaders(token, uid), "{}", 3, 2, 25);
        JSONObject payload = resp.json();
        if (payload == null) {
            credits.text = "查询失败:" + (resp.status() == 0 ? "网络异常" : "HTTP " + resp.status());
            return credits;
        }
        JSONObject data = payload.getJSONObject("data");
        JSONArray packages = data == null ? null : data.getJSONArray("Packages");
        double total = 0;
        List<String> parts = new ArrayList<>();
        if (packages != null) {
            for (int i = 0; i < packages.size(); i++) {
                JSONObject item = packages.getJSONObject(i);
                if (item == null) {
                    continue;
                }
                double remain = number(item.get("CycleRemainCapacity"));
                double capacity = number(item.get("CycleTotalCapacity"));
                double used = number(item.get("CycleUsedCapacity"));
                total += remain;
                String name = i == 0 ? "主套餐" : "加量包" + i;
                parts.add(name + "剩余" + clean(remain) + "(共" + clean(capacity)
                        + ",已用" + clean(used) + ")");
            }
        }
        credits.totalRemain = total;
        credits.text = parts.isEmpty() ? "暂无套餐"
                : "剩余积分合计" + clean(total) + "（" + String.join("；", parts) + "）";
        String expiry = expiryLine(token, uid);
        if (!expiry.isEmpty()) {
            credits.expiryLine = expiry;
            credits.text = credits.text + "\n   " + expiry;
        }
        return credits;
    }

    /**
     * 用量查询：资源总数 / 总用量
     */
    public static String usage(String token, String uid) {
        WbHttp.Resp resp = WbHttp.postRetry(WbEvents.BASE + "/billing/meter/get-user-resource",
                WbEvents.apiHeaders(token, uid), "{}", 3, 2, 25);
        JSONObject payload = resp.json();
        if (payload == null) {
            return "用量数据延迟2-3小时";
        }
        JSONObject data = payload.getJSONObject("data");
        JSONObject response = data == null ? null : data.getJSONObject("Response");
        JSONObject inner = response == null ? null : response.getJSONObject("Data");
        if (inner == null) {
            return "用量数据延迟2-3小时";
        }
        Object total = inner.get("TotalCount");
        Object dosage = inner.get("TotalDosage");
        return "共" + (total == null ? "?" : total) + "类资源，本月已使用"
                + (dosage == null ? "?" : dosage) + "次";
    }

    /**
     * 积分到期提醒：按到期日聚合剩余积分，给出最近两批与 7 天内的预警
     */
    private static String expiryLine(String token, String uid) {
        LocalDateTime now = WbTime.now();
        LocalDateTime end = now.plusDays(365L * 101);
        DateTimeFormatter format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        JSONObject body = new JSONObject(true);
        body.put("PageNumber", 1);
        body.put("PageSize", 100);
        body.put("ProductCode", "p_tcaca");
        JSONArray statusList = new JSONArray();
        statusList.add(0);
        statusList.add(3);
        body.put("Status", statusList);
        body.put("PackageEndTimeRangeBegin", now.format(format));
        body.put("PackageEndTimeRangeEnd", end.format(format));
        WbHttp.Resp resp = WbHttp.postRetry(WbEvents.BASE + "/billing/meter/get-user-resource",
                WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 3, 2, 25);
        JSONObject payload = resp.json();
        if (payload == null) {
            return "";
        }
        JSONArray accounts = extractAccounts(payload);
        Map<LocalDate, double[]> buckets = new LinkedHashMap<>();
        Map<LocalDate, Boolean> monthlyFlags = new LinkedHashMap<>();
        for (int i = 0; i < accounts.size(); i++) {
            JSONObject account = accounts.getJSONObject(i);
            if (account == null) {
                continue;
            }
            boolean monthly = isMonthly(account);
            Double remain = accountRemain(account, monthly);
            if (remain == null || remain <= 0) {
                continue;
            }
            LocalDate expire = accountEnd(account, monthly);
            if (expire == null || (!monthly && !expire.isAfter(now.toLocalDate()))) {
                continue;
            }
            double[] slot = buckets.get(expire);
            if (slot == null) {
                buckets.put(expire, new double[]{remain});
                monthlyFlags.put(expire, monthly);
            } else {
                slot[0] += remain;
            }
        }
        if (buckets.isEmpty()) {
            return "";
        }
        List<LocalDate> keys = new ArrayList<>(buckets.keySet());
        keys.sort(Comparator.naturalOrder());
        List<String> segments = new ArrayList<>();
        LocalDate horizon = now.toLocalDate().plusDays(7);
        for (int i = 0; i < keys.size() && i < 2; i++) {
            segments.add(segment(keys.get(i), buckets.get(keys.get(i))[0],
                    Boolean.TRUE.equals(monthlyFlags.get(keys.get(i))), now.toLocalDate()));
        }
        if (keys.size() > 2 && !keys.get(2).isAfter(horizon)) {
            double sum = 0;
            for (LocalDate key : keys) {
                if (!key.isAfter(horizon)) {
                    sum += buckets.get(key)[0];
                }
            }
            segments.add("7 天内共 " + keys.size() + " 批 " + clean(sum) + " 分");
        }
        return "⏰ " + String.join("｜", segments);
    }

    private static String segment(LocalDate date, double remain, boolean monthly, LocalDate today) {
        long left = ChronoUnit.DAYS.between(today, date);
        String when = left <= 0 ? "今天" : left + " 天后";
        String tag = monthly ? "月包清零" : "到期";
        return String.format("%02d-%02d %s %s 分（%s）",
                date.getMonthValue(), date.getDayOfMonth(), tag, clean(remain), when);
    }

    private static JSONArray extractAccounts(JSONObject payload) {
        JSONObject data = payload.getJSONObject("data");
        if (data == null) {
            return new JSONArray();
        }
        JSONObject response = data.getJSONObject("Response");
        if (response != null) {
            JSONObject inner = response.getJSONObject("Data");
            if (inner != null && inner.getJSONArray("Accounts") != null) {
                return inner.getJSONArray("Accounts");
            }
        }
        JSONArray accounts = data.getJSONArray("Accounts");
        return accounts == null ? new JSONArray() : accounts;
    }

    private static boolean isMonthly(JSONObject account) {
        Object type = account.get("CapacityType");
        if (type != null) {
            try {
                return Double.parseDouble(String.valueOf(type)) == 4;
            } catch (NumberFormatException ignored) {
                // 落到日期判断
            }
        }
        LocalDateTime cycleEnd = parseTime(account.get("CycleEndTime"));
        LocalDateTime deductionEnd = parseTime(account.get("DeductionEndTime"));
        return cycleEnd != null && deductionEnd != null
                && deductionEnd.isAfter(cycleEnd.plusDays(2));
    }

    private static Double accountRemain(JSONObject account, boolean monthly) {
        if (account.containsKey("CycleCapacityRemain") || account.containsKey("CycleCapacityRemainPrecise")) {
            return precise(account, "CycleCapacityRemain");
        }
        if (monthly) {
            return null;
        }
        return precise(account, "CapacityRemain");
    }

    private static Double precise(JSONObject account, String key) {
        for (String name : new String[]{key + "Precise", key}) {
            if (!account.containsKey(name)) {
                continue;
            }
            try {
                double value = Double.parseDouble(String.valueOf(account.get(name)));
                if (!Double.isNaN(value) && !Double.isInfinite(value)) {
                    return value;
                }
            } catch (NumberFormatException ignored) {
                // 换下一个字段
            }
        }
        return null;
    }

    private static LocalDate accountEnd(JSONObject account, boolean monthly) {
        LocalDateTime value = monthly
                ? firstTime(account.get("CycleEndTime"), account.get("DeductionEndTime"))
                : firstTime(account.get("ExpiredTime"), account.get("CycleEndTime"));
        return value == null ? null : value.toLocalDate();
    }

    private static LocalDateTime firstTime(Object first, Object second) {
        LocalDateTime value = parseTime(first);
        return value != null ? value : parseTime(second);
    }

    private static LocalDateTime parseTime(Object value) {
        String text = WbTasks.text(value).replace("T", " ");
        if (text.length() < 19) {
            return null;
        }
        try {
            return LocalDateTime.parse(text.substring(0, 19),
                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (Exception e) {
            return null;
        }
    }

    private static double number(Object value) {
        if (value == null) {
            return 0;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 数值清理：整数去掉小数点，小数最多两位并去尾 0
     */
    public static String clean(Object value) {
        if (value == null) {
            return "?";
        }
        try {
            BigDecimal decimal = new BigDecimal(String.valueOf(value)).setScale(2, RoundingMode.HALF_UP);
            return decimal.stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return String.valueOf(value);
        }
    }
}
