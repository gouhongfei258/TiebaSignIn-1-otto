package top.srcrs.workbuddy;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 互动玩法：抽奖、盲盒、Buddy、派猫猫旅行、连登兑换、补签卡、礼包补偿、徽章。
 *
 * <p>这几项都要消耗能量或次数，顺序很关键：先领已达标任务的奖励再开盒，
 * 否则今天任务发的能量要等下一轮才可见，盲盒会误报「能量不足」。
 * 旅行链路同理：只有回读确认 {@code idle} 才允许开盒与派出。</p>
 *
 * @author srcrs
 */
public final class WbPlay {

    private static final String BENEFIT_STATE = "workbuddy_benefit_state.json";
    private static final double WRITE_GAP = 1.5;

    private WbPlay() {
    }

    /**
     * 旅行状态
     */
    public static final class TravelState {

        public final String state;
        public final boolean dailyLimitReached;

        TravelState(String state, boolean dailyLimitReached) {
            this.state = state;
            this.dailyLimitReached = dailyLimitReached;
        }
    }

    // ---------- 抽奖 ----------

    /**
     * 抽奖：查剩余次数并全部抽完
     */
    public static void lottery(String token, String uid, WbLog log) {
        try {
            JSONObject payload = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/lottery/chances",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty();
            JSONObject data = payload.getJSONObject("data");
            if (data == null) {
                data = new JSONObject();
            }
            int chances = firstInt(data, "balance", "chances", "remaining");
            if (chances <= 0) {
                // 备用口径：/lottery/summary 的 chances
                JSONObject summary = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/lottery/summary",
                        WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty().getJSONObject("data");
                if (summary != null) {
                    chances = firstInt(summary, "chances", "balance");
                }
            }
            if (chances <= 0) {
                log.log("   🎰抽奖: 无次数");
                return;
            }
            List<String> won = new ArrayList<>();
            for (int i = 0; i < chances; i++) {
                if (i > 0) {
                    WbHttp.sleep(2);
                }
                JSONObject body = new JSONObject(true);
                body.put("client_token", "draw-" + UUID.randomUUID());
                JSONObject result = WbHttp.post(WbEvents.BASE + "/v2/activity/growth/lottery/draw",
                        WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20).jsonOrEmpty();
                Integer code = result.getInteger("code");
                if (code != null && code == 0) {
                    JSONObject data2 = result.getJSONObject("data");
                    if (data2 == null) {
                        data2 = new JSONObject();
                    }
                    String prize = WbTasks.text(data2.get("prize_name"));
                    if (prize.isEmpty()) {
                        prize = WbTasks.text(data2.get("name"));
                    }
                    if ("physical".equals(WbTasks.text(data2.get("prize_type")))) {
                        prize += "（实物奖，需在成长中心填写收货地址）";
                    }
                    won.add(prize.isEmpty() ? "?" : prize);
                } else {
                    log.log("   🎰抽奖失败: " + WbTasks.cut(WbTasks.text(result.get("msg")), 40));
                    break;
                }
            }
            log.log("   🎰抽奖: " + (won.isEmpty() ? "无结果" : String.join("、", won)));
        } catch (Exception e) {
            log.log("   🎰抽奖异常: " + WbTasks.cut(e.toString(), 50));
        }
    }

    // ---------- 盲盒 ----------

    /**
     * 盲盒：仅在旅行状态已确认 idle 时开（每次 10 能量，最多 5 次）
     */
    public static int blindbox(String token, String uid, WbLog log, TravelState travelState) {
        String state = travelState == null ? "" : travelState.state;
        if (!"idle".equals(state)) {
            log.log("   📦盲盒: 旅行状态" + (state.isEmpty() ? "未知" : state) + "，跳过");
            return 0;
        }
        try {
            JSONObject quota = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/buddy/quota",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty().getJSONObject("data");
            if (quota == null) {
                quota = new JSONObject();
            }
            int affordable = firstInt(quota, "affordable");
            if (affordable <= 0) {
                log.log("   📦盲盒: 能量不足 (" + WbTasks.text(quota.get("balance")) + "/10)");
                return 0;
            }
            int times = Math.min(affordable, 5);
            List<String> got = new ArrayList<>();
            for (int i = 0; i < times; i++) {
                JSONObject body = new JSONObject(true);
                body.put("count", 1);
                JSONObject result = WbHttp.post(WbEvents.BASE + "/v2/activity/growth/buddy/open",
                        WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20).jsonOrEmpty();
                Integer code = result.getInteger("code");
                if (code == null || code != 0) {
                    break;
                }
                JSONObject data = result.getJSONObject("data");
                JSONArray results = data == null ? null : data.getJSONArray("results");
                if (results != null && !results.isEmpty()) {
                    JSONObject item = results.getJSONObject(0);
                    JSONObject instance = item.getJSONObject("instance");
                    JSONObject template = item.getJSONObject("template");
                    String name = instance != null ? WbTasks.text(instance.get("name"))
                            : WbTasks.text(template == null ? null : template.get("name"));
                    String rarity = instance != null ? WbTasks.text(instance.get("rarity"))
                            : WbTasks.text(template == null ? null : template.get("rarity"));
                    got.add((name.isEmpty() ? "?" : name) + "(" + rarity + ")");
                }
                WbHttp.sleep(1.5);
            }
            log.log("   📦盲盒: " + (got.isEmpty() ? "开启失败" : String.join("、", got)));
            return got.size();
        } catch (Exception e) {
            log.log("   📦盲盒异常: " + WbTasks.cut(e.toString(), 50));
            return 0;
        }
    }

    // ---------- Buddy ----------

    /**
     * Buddy 信息
     */
    public static void buddyInfo(String token, String uid, WbLog log) {
        try {
            JSONObject payload = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/buddy/info",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty();
            Integer code = payload.getInteger("code");
            if (code == null || code != 0) {
                return;
            }
            JSONObject data = payload.getJSONObject("data");
            if (data == null) {
                return;
            }
            JSONObject buddy = data.getJSONObject("buddy");
            if (buddy == null) {
                buddy = data;
            }
            String personality = WbTasks.text(buddy.get("personality"));
            log.log("   🐱Buddy: " + WbTasks.text(buddy.get("name")) + " ("
                    + WbTasks.text(buddy.get("rarity")) + ")"
                    + (personality.isEmpty() ? "" : ", " + personality));
        } catch (Exception ignored) {
            // 只读信息，失败不打断主流程
        }
    }

    /**
     * 服务端是否已有 Buddy 实例：TRUE/FALSE，查询失败返回 null
     */
    public static Boolean hasBuddy(String token, String uid) {
        try {
            JSONObject visible = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/buddy/visible",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty();
            JSONObject data = visible.getJSONObject("data");
            if (data != null && data.containsKey("has_buddy")) {
                return WbTasks.truthy(data.get("has_buddy"));
            }
            JSONObject info = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/buddy/info",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty();
            JSONObject infoData = info.getJSONObject("data");
            return infoData != null && infoData.getJSONObject("buddy") != null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 确保账号有 Buddy 实例——其余任务 accept 的真实前置条件
     */
    public static boolean ensureFirstBuddy(String token, String uid, String nick, WbLog log) {
        if (Boolean.TRUE.equals(hasBuddy(token, uid))) {
            return true;
        }
        try {
            JSONArray events = new JSONArray();
            JSONObject view = new JSONObject(true);
            view.put("eventCode", "buddy_agreement_view");
            view.put("timestamp", System.currentTimeMillis());
            events.add(view);
            WbEvents.report(token, uid, nick, events);
            WbHttp.sleep(2);
            JSONObject agree = new JSONObject(true);
            agree.put("agree", true);
            WbHttp.post(WbEvents.BASE + "/v2/activity/growth/buddy/agreement",
                    WbEvents.apiHeaders(token, uid), JSON.toJSONString(agree), 20);
            WbHttp.sleep(WRITE_GAP);
            JSONObject result = WbHttp.post(WbEvents.BASE + "/v2/activity/growth/buddy/first",
                    WbEvents.apiHeaders(token, uid), "{}", 20).jsonOrEmpty();
            JSONObject data = result.getJSONObject("data");
            Object credit = data == null ? null : data.get("credit");
            Object energy = data == null ? null : data.get("energy");
            Integer code = result.getInteger("code");
            log.log("   🐱首只Buddy: " + (code != null && code == 0 ? "领养成功"
                    : WbTasks.cut(WbTasks.text(result.get("msg")), 40))
                    + " (credit=+" + credit + " energy=+" + energy + ")");
            WbHttp.sleep(2);
            return Boolean.TRUE.equals(hasBuddy(token, uid));
        } catch (Exception e) {
            log.log("   🐱首只Buddy异常: " + WbTasks.cut(e.toString(), 40));
            return false;
        }
    }

    // ---------- 派猫猫旅行 ----------

    /**
     * 读取并校验旅行状态；未知状态返回 null，调用方不得继续开盒或派出
     */
    private static JSONObject readTravelStatus(String token, String uid, WbLog log) {
        JSONObject payload = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/buddy/travel/status",
                WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty();
        if (!WbTasks.apiCodeOk(payload.get("code"))) {
            log.log("   🐾旅行: 状态获取失败");
            return null;
        }
        JSONObject data = payload.getJSONObject("data");
        if (data == null) {
            log.log("   🐾旅行: 状态无法识别(空)，跳过盲盒与派出");
            return null;
        }
        String state = WbTasks.text(data.get("state")).toLowerCase();
        if (!"idle".equals(state) && !"traveling".equals(state) && !"arrived".equals(state)) {
            log.log("   🐾旅行: 状态无法识别(" + (state.isEmpty() ? "空" : state) + ")，跳过盲盒与派出");
            return null;
        }
        return data;
    }

    /**
     * 观察旅行状态；启用旅行时领取 arrived 礼物并回读确认 idle
     */
    private static TravelState observe(String token, String uid, WbLog log, boolean claimArrived) {
        try {
            JSONObject visible = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/buddy/visible",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty();
            if (WbTasks.apiCodeOk(visible.get("code"))) {
                JSONObject data = visible.getJSONObject("data");
                if (data != null && (!truthyDefault(data.get("buddy_visible"))
                        || !truthyDefault(data.get("has_buddy")))) {
                    log.log("   🐾旅行: 无Buddy，跳过盲盒与派出");
                    return new TravelState("no_buddy", false);
                }
            }
            JSONObject status = readTravelStatus(token, uid, log);
            if (status == null) {
                return null;
            }
            String state = WbTasks.text(status.get("state")).toLowerCase();
            if ("arrived".equals(state)) {
                if (!claimArrived) {
                    log.log("   🐾旅行: 已到达但礼物尚未领取，跳过盲盒");
                    return new TravelState("arrived", WbTasks.truthy(status.get("daily_limit_reached")));
                }
                Object recordId = status.get("record_id");
                if (recordId == null || "".equals(recordId) || "0".equals(String.valueOf(recordId))) {
                    log.log("   🐾旅行: 已到达但状态缺少 record_id，本轮不领奖也不重新派出");
                    return null;
                }
                JSONObject body = new JSONObject(true);
                body.put("record_id", recordId);
                WbHttp.Resp claimResp = WbHttp.post(WbEvents.BASE
                                + "/v2/activity/growth/buddy/travel/claim",
                        WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20);
                JSONObject claimPayload = claimResp.jsonOrEmpty();
                Object reward = dig(claimPayload, "reward_credit");
                if (claimResp.ok() && WbTasks.apiCodeOk(claimPayload.get("code")) && reward != null) {
                    log.log("   🐾旅行: 🎉领取礼物 +" + reward + "积分");
                } else {
                    log.log("   🐾旅行: 领取未确认 " + WbTasks.cut(
                            claimPayload.getString("msg") != null ? claimPayload.getString("msg")
                                    : "HTTP " + claimResp.status(), 60));
                    return null;
                }
                status = readTravelStatus(token, uid, log);
                if (status == null) {
                    return null;
                }
                state = WbTasks.text(status.get("state")).toLowerCase();
                if (!"idle".equals(state)) {
                    log.log("   🐾旅行: 领取后状态仍为 " + state + "，跳过盲盒与派出");
                    return new TravelState(state, WbTasks.truthy(status.get("daily_limit_reached")));
                }
            }
            if ("traveling".equals(state)) {
                long arriveAt = longValue(status.get("arrive_at"));
                long serverNow = longValue(status.get("server_now"));
                long remain = Math.max(0, (arriveAt - serverNow) / 60);
                log.log("   🐾旅行: 旅行中，约" + remain + "分钟后到达");
                return new TravelState("traveling", false);
            }
            return new TravelState("idle", WbTasks.truthy(status.get("daily_limit_reached")));
        } catch (Exception e) {
            log.log("   🐾旅行异常: " + WbTasks.cut(e.toString(), 50));
            return null;
        }
    }

    /**
     * 在旅行状态已确认 idle 且今日次数未用尽时派出
     */
    public static boolean travelDepart(String token, String uid, WbLog log, TravelState travelState) {
        if (travelState == null || !"idle".equals(travelState.state)) {
            return false;
        }
        if (travelState.dailyLimitReached) {
            log.log("   🐾旅行: 今日次数已用尽");
            return false;
        }
        try {
            JSONObject config = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/buddy/travel/config",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty().getJSONObject("data");
            JSONArray locations = config == null ? null : config.getJSONArray("locations");
            if (locations == null || locations.isEmpty()) {
                log.log("   🐾旅行: 无目的地");
                return false;
            }
            JSONObject body = new JSONObject(true);
            body.put("location_id", locations.getJSONObject(0).get("id"));
            JSONObject result = WbHttp.post(WbEvents.BASE + "/v2/activity/growth/buddy/travel/depart",
                    WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20).jsonOrEmpty();
            Integer code = result.getInteger("code");
            if (code != null && code == 0) {
                JSONObject data = result.getJSONObject("data");
                long arriveAt = data == null ? 0 : longValue(data.get("arrive_at"));
                long serverNow = data == null ? 0 : longValue(data.get("server_now"));
                long remain = Math.max(0, (arriveAt - serverNow) / 3600);
                log.log("   🐾旅行: ✅已出发，约" + remain + "小时后到达（下次运行自动领取）");
                return true;
            }
            log.log("   🐾旅行: 出发失败 " + WbTasks.cut(WbTasks.text(result.get("msg")), 40));
            return false;
        } catch (Exception e) {
            log.log("   🐾旅行异常: " + WbTasks.cut(e.toString(), 50));
            return false;
        }
    }

    /**
     * 固定顺序：旅行礼物/状态 → 盲盒 → 旅行派出
     */
    public static void travelBlindboxCycle(String token, String uid, WbLog log,
                                           boolean doTravel, boolean doBlindbox) {
        TravelState state = doTravel
                ? observe(token, uid, log, true)
                : observe(token, uid, log, false);
        if (doBlindbox) {
            blindbox(token, uid, log, state);
        }
        if (doTravel) {
            travelDepart(token, uid, log, state);
        }
    }

    // ---------- 连登兑换 ----------

    /**
     * 连登奖励兑换（7d/14d/28d 三档）：以服务端 redemption_status 为准
     */
    public static void redeem(String token, String uid, WbLog log, Integer streakDays) {
        Map<String, String> status = new HashMap<>();
        try {
            JSONObject data = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/streak",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty().getJSONObject("data");
            JSONObject redemption = data == null ? null : data.getJSONObject("redemption_status");
            if (redemption != null) {
                status.put("7d", WbTasks.text(redemption.get("tier_7d_status")));
                status.put("14d", WbTasks.text(redemption.get("tier_14d_status")));
                status.put("28d", WbTasks.text(redemption.get("tier_28d_status")));
            }
        } catch (Exception ignored) {
            // 落到备用口径
        }
        boolean any = false;
        for (String value : status.values()) {
            if (!value.isEmpty()) {
                any = true;
                break;
            }
        }
        if (!any) {
            try {
                JSONObject summary = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/redeem/summary",
                        WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty().getJSONObject("data");
                if (summary != null) {
                    String[][] mapping = {{"7d", "starter"}, {"14d", "advanced"}, {"28d", "legendary"}};
                    for (String[] item : mapping) {
                        String value = WbTasks.text(summary.get(item[1] + "_status"));
                        if (!value.isEmpty()) {
                            status.put(item[0], value);
                        }
                    }
                }
            } catch (Exception ignored) {
                // 备用口径也失败就按天数判断
            }
        }
        String[][] tiers = {{"7d", "7", "入门"}, {"14d", "14", "进阶"}, {"28d", "28", "巅峰"}};
        for (String[] tier : tiers) {
            String state = status.get(tier[0]);
            if ("claimed".equals(state)) {
                log.log("   🎁兑换" + tier[2] + "档: 已兑换过");
                continue;
            }
            int need = Integer.parseInt(tier[1]);
            if ("locked".equals(state) || (streakDays != null && streakDays < need)) {
                continue;
            }
            JSONObject body = new JSONObject(true);
            body.put("tier", tier[0]);
            body.put("client_token", "redeem-" + tier[0] + "-" + UUID.randomUUID());
            JSONObject result = WbHttp.post(WbEvents.BASE + "/v2/activity/growth/redeem",
                    WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20).jsonOrEmpty();
            Integer code = result.getInteger("code");
            if (code != null && code == 0) {
                JSONObject data = result.getJSONObject("data");
                if (data == null) {
                    data = new JSONObject();
                }
                Object cards = data.get("cards_granted");
                String extra = cards != null && !"0".equals(String.valueOf(cards))
                        ? " +" + cards + "补签卡" : "";
                log.log("   🎁兑换" + tier[2] + "档: +" + WbTasks.text(data.get("credit_granted"))
                        + "积分 +" + WbTasks.text(data.get("energy_granted"))
                        + "能量 +" + WbTasks.text(data.get("chances_granted")) + "抽奖" + extra);
            } else if (code != null && code == 409) {
                log.log("   🎁兑换" + tier[2] + "档: 已兑换过");
            }
        }
    }

    // ---------- 补签卡 ----------

    /**
     * 补签卡：按服务端日历选断点，每轮默认只补最近一张；返回最新活跃连签天数
     */
    public static Integer makeup(String token, String uid, WbLog log) {
        try {
            JSONObject streakBody = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/streak",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty();
            JSONObject heatmapBody = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/heatmap",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty();
            JSONObject currentStreak = streakBody.getJSONObject("data") == null ? null
                    : streakBody.getJSONObject("data").getJSONObject("streak");
            if (currentStreak == null) {
                currentStreak = digObject(streakBody, "streak");
            }
            Integer currentDays = currentStreak == null ? null : WbTasks.asInt(currentStreak.get("days"));

            int balance;
            JSONObject data = streakBody.getJSONObject("data");
            Object cards = data == null ? null : data.get("makeup_cards");
            if (cards instanceof JSONObject) {
                Integer value = WbTasks.asInt(((JSONObject) cards).get("balance"));
                balance = value == null ? 0 : value;
            } else if (cards instanceof Number) {
                balance = ((Number) cards).intValue();
            } else {
                Integer value = data == null ? null : WbTasks.asInt(data.get("makeup_card_count"));
                balance = value == null ? 0 : value;
            }

            List<String> candidates = makeupCandidates(streakBody, heatmapBody);
            if (candidates.isEmpty()) {
                log.log("   🩹无漏签，无需补签");
                return currentDays;
            }
            if (balance <= 0) {
                log.log("   🩹发现" + candidates.size() + "个可补日期，但无补签卡");
                return currentDays;
            }
            int maxPerRun = Math.min(10, Math.max(1, envInt("WORKBUDDY_MAKEUP_MAX_PER_RUN", 1)));
            int useCount = Math.min(Math.min(balance, maxPerRun), candidates.size());
            List<String> repaired = new ArrayList<>();
            for (int i = 0; i < useCount; i++) {
                String targetDate = candidates.get(i);
                JSONObject body = new JSONObject(true);
                body.put("target_date", targetDate);
                JSONObject result = WbHttp.post(WbEvents.BASE + "/v2/activity/growth/makeup-cards/use",
                        WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20).jsonOrEmpty();
                if (WbTasks.apiCodeOk(result.get("code"))) {
                    repaired.add(targetDate);
                } else {
                    log.log("   🩹补签" + targetDate + "失败: " + WbTasks.cut(
                            WbTasks.text(result.get("msg")), 60));
                    break;
                }
            }
            if (!repaired.isEmpty()) {
                JSONObject fresh = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/streak",
                        WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty();
                JSONObject freshStreak = digObject(fresh, "streak");
                if (freshStreak != null && WbTasks.asInt(freshStreak.get("days")) != null) {
                    currentDays = WbTasks.asInt(freshStreak.get("days"));
                }
                log.log("   🩹补签成功: " + String.join("、", repaired) + "（活跃连签"
                        + (currentDays == null ? "待刷新" : currentDays) + "天）");
            }
            return currentDays;
        } catch (Exception e) {
            log.log("   🩹补签检查异常: " + WbTasks.cut(e.toString(), 60));
            return null;
        }
    }

    /**
     * 从服务端日历选出可补日期：当月且晚于上线日、分数为 0、未补过，倒序
     */
    private static List<String> makeupCandidates(JSONObject streakBody, JSONObject heatmapBody) {
        LocalDate today;
        Object todayValue = dig(heatmapBody, "today");
        if (todayValue instanceof JSONObject) {
            today = LocalDate.parse(WbTasks.cut(WbTasks.text(((JSONObject) todayValue).get("date")), 10));
        } else {
            today = LocalDate.parse(WbTasks.cut(WbTasks.text(todayValue), 10));
        }
        String launchValue = WbTasks.text(dig(streakBody, "launch_date"));
        LocalDate launch = launchValue.isEmpty() ? LocalDate.of(2026, 6, 17)
                : LocalDate.parse(WbTasks.cut(launchValue, 10));
        LocalDate floor = LocalDate.of(2026, 6, 17);
        LocalDate start = today.withDayOfMonth(1);
        if (launch.isAfter(start)) {
            start = launch;
        }
        if (floor.isAfter(start)) {
            start = floor;
        }
        Set<LocalDate> madeUp = new HashSet<>();
        JSONObject streak = digObject(streakBody, "streak");
        if (streak != null) {
            JSONArray dates = streak.getJSONArray("makeup_dates");
            if (dates != null) {
                for (int i = 0; i < dates.size(); i++) {
                    String value = WbTasks.text(dates.get(i));
                    if (!value.isEmpty()) {
                        try {
                            madeUp.add(LocalDate.parse(value));
                        } catch (Exception ignored) {
                            // 日期格式不认识就跳过
                        }
                    }
                }
            }
        }
        JSONArray cells = (JSONArray) dig(heatmapBody, "cells");
        List<String> candidates = new ArrayList<>();
        if (cells == null) {
            return candidates;
        }
        for (int i = 0; i < cells.size(); i++) {
            JSONObject cell = cells.getJSONObject(i);
            if (cell == null) {
                continue;
            }
            LocalDate day;
            try {
                day = LocalDate.parse(WbTasks.cut(WbTasks.text(cell.get("date")), 10));
            } catch (Exception e) {
                continue;
            }
            Object score = cell.get("score");
            double value = score instanceof Number ? ((Number) score).doubleValue() : -1;
            if (value != 0) {
                continue;
            }
            if (day.isBefore(start) || !day.isBefore(today) || madeUp.contains(day)) {
                continue;
            }
            candidates.add(day.toString());
        }
        candidates.sort(Collections.reverseOrder());
        return candidates;
    }

    // ---------- 礼包 / 补偿 ----------

    /**
     * 礼包（每号一次）+ 活动补偿，本地按活动期防重
     */
    public static void giftCompensation(String token, String uid, WbLog log) {
        claimGift(token, uid, log);
        claimCompensation(token, uid, log);
    }

    private static void claimGift(String token, String uid, WbLog log) {
        JSONObject current;
        try {
            current = benefitStatus(token, uid, "/billing/meter/check-gift-claimed");
        } catch (SecurityException e) {
            log.log("   🎁新手礼包: 企业版账号不支持");
            return;
        } catch (Exception e) {
            log.log("   ⚠️礼包状态查询失败: " + WbTasks.cut(e.toString(), 80));
            return;
        }
        if (!WbTasks.truthy(current.get("active")) || WbTasks.truthy(current.get("claimed"))) {
            return;
        }
        Integer creditNum = WbTasks.asInt(current.get("credit_num"));
        if (creditNum == null || creditNum <= 0) {
            return;
        }
        String deadline = WbTasks.text(current.get("end_time"));
        if (guardGet("gift", uid, deadline) != null) {
            log.log("   🎁新手礼包: 本期已处理，跳过重复领取（本地防重）");
            return;
        }
        WbHttp.Resp resp = WbHttp.postRetry(WbEvents.CBDOMAIN + "/billing/meter/claim-gift",
                WbEvents.apiHeaders(token, uid), "{}", 3, 1, 20);
        JSONObject result = resp.jsonOrEmpty();
        Object actual = result.getJSONObject("data") == null ? null
                : result.getJSONObject("data").get("credit");
        if (resp.ok() && WbTasks.apiCodeOk(result.get("code"))) {
            guardMark("gift", uid, deadline, "processed");
            if (actual != null && WbTasks.asInt(actual) != null && WbTasks.asInt(actual) > 0) {
                log.log("   🎊新手礼包: +" + actual + "积分");
            } else if (result.getJSONObject("data") != null
                    && WbTasks.truthy(result.getJSONObject("data").get("already_claimed"))) {
                log.log("   🎁新手礼包: 已领取");
            } else {
                log.log("   ℹ️新手礼包本期已处理；本次回执未提供实际到账额");
            }
            return;
        }
        String message = WbTasks.text(result.get("msg"));
        if (message.toLowerCase().contains("already") || message.contains("已领取")) {
            guardMark("gift", uid, deadline, "already_claimed");
            log.log("   🎁新手礼包: 已领取");
        } else {
            log.log("   ⚠️新手礼包领取未确认: " + WbTasks.cut(message, 80) + "（下轮重试）");
        }
    }

    private static void claimCompensation(String token, String uid, WbLog log) {
        JSONObject current;
        try {
            current = benefitStatus(token, uid, "/billing/meter/compensation-status");
        } catch (SecurityException e) {
            log.log("   🏢补偿: 企业版账号不支持");
            return;
        } catch (Exception e) {
            log.log("   ⚠️补偿状态查询失败: " + WbTasks.cut(e.toString(), 80));
            return;
        }
        if (!WbTasks.truthy(current.get("active"))) {
            return;
        }
        if (WbTasks.truthy(current.get("claimed"))) {
            log.log("   🎊补偿积分: 已领取");
            return;
        }
        Integer creditNum = WbTasks.asInt(current.get("credit_num"));
        if (creditNum == null || creditNum <= 0) {
            return;
        }
        String deadline = WbTasks.text(current.get("end_time"));
        if (guardGet("compensation", uid, deadline) != null) {
            log.log("   🎊补偿: 本期已处理，跳过重复领取（本地防重）");
            return;
        }
        log.log("   🎊补偿待领取: " + creditNum + "积分"
                + (deadline.isEmpty() ? "" : "（截止" + deadline + "）"));
        WbHttp.Resp resp = WbHttp.postRetry(WbEvents.CBDOMAIN + "/billing/meter/claim-compensation",
                WbEvents.apiHeaders(token, uid), "{}", 3, 1, 20);
        JSONObject result = resp.jsonOrEmpty();
        Object actual = result.getJSONObject("data") == null ? null
                : result.getJSONObject("data").get("credit");
        if (resp.ok() && WbTasks.apiCodeOk(result.get("code"))) {
            guardMark("compensation", uid, deadline, "processed");
            if (actual != null && WbTasks.asInt(actual) != null && WbTasks.asInt(actual) > 0) {
                log.log("   ✅补偿领取成功: +" + actual + "积分");
            } else {
                log.log("   ℹ️补偿本期已处理；本次回执未提供实际到账额");
            }
            return;
        }
        String message = WbTasks.text(result.get("msg"));
        if (message.toLowerCase().contains("already") || message.contains("已领取")) {
            guardMark("compensation", uid, deadline, "already_claimed");
            log.log("   🎊补偿: 已领取");
        } else {
            log.log("   ⚠️补偿领取未确认: " + WbTasks.cut(message, 80) + "（下轮重试）");
        }
    }

    private static JSONObject benefitStatus(String token, String uid, String path) {
        WbHttp.Resp resp = WbHttp.postRetry(WbEvents.CBDOMAIN + path,
                WbEvents.apiHeaders(token, uid), "{}", 3, 1, 20);
        JSONObject payload = resp.jsonOrEmpty();
        if (!resp.ok()) {
            throw new IllegalStateException("HTTP " + resp.status());
        }
        if (WbCheckin.isEnterpriseDenial(resp.status(), payload)) {
            throw new SecurityException("企业版账号不支持该福利");
        }
        if (!WbTasks.apiCodeOk(payload.get("code"))) {
            throw new IllegalStateException(WbTasks.cut(WbTasks.text(payload.get("msg")), 80));
        }
        JSONObject data = payload.getJSONObject("data");
        if (data == null) {
            throw new IllegalStateException("状态回执缺少 data");
        }
        return data;
    }

    // ---------- 徽章 ----------

    public static void badges(String token, String uid, WbLog log) {
        try {
            JSONObject payload = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/badges",
                    WbEvents.apiHeaders(token, uid), 20).jsonOrEmpty();
            JSONObject data = payload.getJSONObject("data");
            if (data == null) {
                return;
            }
            JSONArray badges = data.getJSONArray("badges");
            if (badges == null) {
                badges = data.getJSONArray("list");
            }
            int earned = 0;
            if (badges != null) {
                for (int i = 0; i < badges.size(); i++) {
                    JSONObject badge = badges.getJSONObject(i);
                    if (badge != null && WbTasks.truthy(badge.get("earned"))) {
                        earned++;
                    }
                }
            }
            log.log("   🏅徽章: " + earned + "个");
        } catch (Exception ignored) {
            // 只读信息
        }
    }

    // ---------- 本地防重 ----------

    private static File benefitStateFile() {
        String custom = WbTokenStore.env("WORKBUDDY_BENEFIT_STATE");
        return custom.isEmpty() ? new File(WbTokenStore.stateDir(), BENEFIT_STATE) : new File(custom);
    }

    private static JSONObject benefitState() {
        File file = benefitStateFile();
        if (!file.isFile()) {
            return new JSONObject(true);
        }
        try {
            JSONObject parsed = WbHttp.parse(new String(Files.readAllBytes(file.toPath()),
                    StandardCharsets.UTF_8));
            return parsed == null ? new JSONObject(true) : parsed;
        } catch (Exception e) {
            return new JSONObject(true);
        }
    }

    private static String guardKey(String kind, String uid, String endTime) {
        String raw = kind + "|" + uid + "|" + (endTime == null || endTime.isEmpty() ? "unknown" : endTime);
        return "v1|" + WbEvents.deriveId(raw, "benefit");
    }

    private static Object guardGet(String kind, String uid, String endTime) {
        return benefitState().get(guardKey(kind, uid, endTime));
    }

    private static void guardMark(String kind, String uid, String endTime, String status) {
        JSONObject state = benefitState();
        JSONObject value = new JSONObject(true);
        value.put("status", status);
        value.put("recorded_at", WbTime.timestamp());
        state.put(guardKey(kind, uid, endTime), value);
        try {
            Files.write(benefitStateFile().toPath(), JSON.toJSONString(state).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // 防重状态写不进去只是多花一次请求，不阻断
        }
    }

    // ---------- 小工具 ----------

    private static boolean truthyDefault(Object value) {
        return value == null || WbTasks.truthy(value);
    }

    private static int firstInt(JSONObject object, String... keys) {
        for (String key : keys) {
            Integer value = WbTasks.asInt(object.get(key));
            if (value != null) {
                return value;
            }
        }
        return 0;
    }

    private static long longValue(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 在 data/result/resp/response 信封里递归找字段
     */
    private static Object dig(JSONObject object, String key) {
        if (object == null) {
            return null;
        }
        if (object.containsKey(key) && object.get(key) != null) {
            return object.get(key);
        }
        String[] wrappers = {"data", "result", "resp", "response"};
        for (String wrapper : wrappers) {
            JSONObject nested = object.getJSONObject(wrapper);
            if (nested != null) {
                Object found = dig(nested, key);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static JSONObject digObject(JSONObject object, String key) {
        Object value = dig(object, key);
        return value instanceof JSONObject ? (JSONObject) value : null;
    }

    private static int envInt(String name, int fallback) {
        String raw = WbTokenStore.env(name);
        if (raw.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
