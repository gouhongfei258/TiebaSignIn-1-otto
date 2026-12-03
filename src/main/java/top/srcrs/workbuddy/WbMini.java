package top.srcrs.workbuddy;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 小程序链式成长任务（Sequential_Tasks_1~7）。
 *
 * <p>链式任务的规则是「完成一环后次日零点解锁下一环」，所以每天只能推进一环，
 * 未解锁时服务端 accept 会回 {@code task locked until YYYY-MM-DD}，这里翻译成人话。</p>
 *
 * <p>对话类判据必须按真人节奏上报：上游对 Sequential 系列有反作弊校验，
 * 数秒级连发会先计入进度、随后被整体回滚（claim 返回 400）。实测 45s 间隔逐条上报才存活，
 * 因此每条前等 {@code WORKBUDDY_MP_GAP}（默认 45s）+ 0~10s 抖动。</p>
 *
 * @author srcrs
 */
public final class WbMini {

    private static final int TARGET_WAIT_ROUNDS = 30;
    private static final double TARGET_WAIT_SECONDS = 2.5;
    private static final String EXPERT_CATEGORY = "16-BackToSchool";
    private static final Pattern LOCKED_PATTERN = Pattern.compile("locked until (\\d{4}-\\d{2}-\\d{2})");

    private WbMini() {
    }

    /**
     * 每次生成一批判据事件
     */
    public interface EventsFn {
        JSONArray build(int index);
    }

    public static void sequential1(String token, String uid, String nick, WbLog log, WbTasks.ClaimBook book) {
        doTask(token, uid, nick, "Sequential_Tasks_1", "小程序对话任务", 1, true,
                index -> {
                    JSONArray events = new JSONArray();
                    events.add(WbEvents.mpChatEvent(WbEvents.newConversationId(), null));
                    return events;
                }, log, book);
    }

    public static void sequential2(String token, String uid, String nick, WbLog log, WbTasks.ClaimBook book) {
        doTask(token, uid, nick, "Sequential_Tasks_2", "小程序专家对话", 1, false,
                index -> {
                    String[] expert = pickExpert(token, uid);
                    JSONArray events = new JSONArray();
                    events.add(WbEvents.mpMiniExpertEvent(uid, expert[0], expert[1]));
                    return events;
                }, log, book);
    }

    public static void sequential3(String token, String uid, String nick, WbLog log, WbTasks.ClaimBook book) {
        doTask(token, uid, nick, "Sequential_Tasks_3", "小程序对话×5", 5, true,
                index -> {
                    JSONArray events = new JSONArray();
                    events.add(WbEvents.mpChatEvent(WbEvents.newConversationId(), null));
                    return events;
                }, log, book);
    }

    public static void sequential4(String token, String uid, String nick, WbLog log, WbTasks.ClaimBook book) {
        doTask(token, uid, nick, "Sequential_Tasks_4", "小程序定时任务", 1, false,
                index -> {
                    JSONObject event = new JSONObject(true);
                    event.put("eventCode", "automated_task_create_suc");
                    event.put("mode", "CLOUD");
                    event.put("name", "每日读书提醒");
                    event.put("source", "manually");
                    event.put("skills", "");
                    event.put("skillCount", 0);
                    event.put("scheduleType", "daily");
                    JSONArray events = new JSONArray();
                    events.add(event);
                    return events;
                }, log, book);
    }

    public static void sequential5(String token, String uid, String nick, WbLog log, WbTasks.ClaimBook book) {
        doTask(token, uid, nick, "Sequential_Tasks_5", "小程序GLM5.2", 1, true,
                index -> {
                    JSONArray events = new JSONArray();
                    events.add(WbEvents.mpModelChatEvent(WbEvents.newConversationId(), "glm-5.2", "GLM-5.2"));
                    return events;
                }, log, book);
    }

    public static void sequential6(String token, String uid, String nick, WbLog log, WbTasks.ClaimBook book) {
        doTask(token, uid, nick, "Sequential_Tasks_6", "小程序对话×10", 10, true,
                index -> {
                    JSONArray events = new JSONArray();
                    events.add(WbEvents.mpChatEvent(WbEvents.newConversationId(), null));
                    return events;
                }, log, book);
    }

    /**
     * Sequential_Tasks_7：PC 限定灵感任务（桌面列表 → accept → 桌面事件 → 领奖）
     */
    public static void sequential7(String token, String uid, String nick, WbLog log, WbTasks.ClaimBook book) {
        String code = "Sequential_Tasks_7";
        WbTasks.Row row = WbTasks.find(token, uid, code, null);
        if (row == null) {
            log.log("   PC灵感功能: 桌面任务列表未下发，跳过");
            return;
        }
        if (row.locked) {
            log.log("   PC灵感功能: 未到上线时间（解锁 "
                    + (row.validStart.isEmpty() ? "见任务页" : WbTasks.cut(row.validStart, 10)) + "），跳过");
            return;
        }
        if ("claimed".equals(row.status)) {
            log.log("   PC灵感功能: 已领取，跳过");
            return;
        }
        int current = row.current == null ? 0 : row.current;
        int target = row.target == null || row.target <= 0 ? 1 : row.target;
        if (current >= target) {
            WbTasks.claim(token, uid, log, code, false, book);
            return;
        }
        if ((row.status.isEmpty() || "not_accepted".equals(row.status))
                && !WbTasks.acceptWithVerify(token, uid, code, log)) {
            log.log("   PC灵感功能: 接受任务失败，跳过");
            return;
        }
        JSONArray events = WbEvents.desktopPlaybookEvents("01-ProductDesign", "产品设计");
        int status = WbEvents.reportDesktop(token, uid, nick, events);
        if (status < 200 || status >= 300) {
            log.log("   PC灵感功能: 桌面事件上报失败 HTTP " + status);
            return;
        }
        WbHttp.sleep(4);
        WbTasks.Row fresh = WbTasks.find(token, uid, code, null);
        String state = fresh == null ? "" : fresh.status;
        if (!"completed".equals(state) && !"claimed".equals(state)) {
            log.log("   PC灵感功能: 已上报但进度未点亮 " + (fresh == null ? "-" : fresh.progressText())
                    + "，不领奖");
            return;
        }
        if ("completed".equals(state)) {
            WbTasks.claim(token, uid, log, code, false, book);
        }
        log.log("   PC灵感功能: " + (fresh == null ? state : fresh.progressText()));
    }

    /**
     * 小程序任务通用流程：mp 查询 → accept → 判据上报 → 回读 → claim
     */
    public static void doTask(String token, String uid, String nick, String code, String label,
                              int fallbackTarget, boolean pace, EventsFn eventsFn,
                              WbLog log, WbTasks.ClaimBook book) {
        WbTasks.Row row = WbTasks.find(token, uid, code, WbEvents.mpTaskHeaders());
        if (row == null) {
            log.log("   " + label + ": mp 口径未下发该任务，跳过");
            return;
        }
        if (row.locked) {
            log.log("   " + label + ": 未到上线时间（解锁 "
                    + (row.validStart.isEmpty() ? "见任务页" : WbTasks.cut(row.validStart, 10)) + "），跳过");
            return;
        }
        String status = row.status;
        if ("completed".equals(status) || "claimed".equals(status)) {
            if ("completed".equals(status)) {
                WbTasks.claim(token, uid, log, code, true, book);
            } else {
                log.log("   " + label + ": 已领取，跳过");
            }
            return;
        }
        if ("not_accepted".equals(status)) {
            String[] result = mpAccept(token, uid, code);
            if (!"accepted".equals(result[0])) {
                log.log("      ✗ accept " + code + ": "
                        + (result[0].isEmpty() ? "无返回" : result[0]) + " " + WbTasks.cut(result[1], 50));
                if (!lockedHint(log, label, result[1])) {
                    log.log("   " + label + ": accept 失败，跳过");
                }
                return;
            }
            WbHttp.sleep(1.5);
            // accept 前 progress 为空、target 下发 0，必须回读真实进度再算缺口
            WbTasks.Row fresh = WbTasks.find(token, uid, code, WbEvents.mpTaskHeaders());
            if (fresh != null) {
                row = fresh;
                status = fresh.status;
            }
            if ("completed".equals(status) || "claimed".equals(status)) {
                if ("completed".equals(status)) {
                    WbTasks.claim(token, uid, log, code, true, book);
                } else {
                    log.log("   " + label + ": 已领取，跳过");
                }
                return;
            }
        }
        int current = row.current == null ? 0 : row.current;
        int target = row.target == null ? 0 : row.target;
        if (target <= 0) {
            WbTasks.Row waited = waitTarget(token, uid, code, label, log);
            if (waited == null) {
                return;
            }
            row = waited;
            status = waited.status;
            if ("completed".equals(status) || "claimed".equals(status)) {
                if ("completed".equals(status)) {
                    WbTasks.claim(token, uid, log, code, true, book);
                } else {
                    log.log("   " + label + ": 已领取，跳过");
                }
                return;
            }
            current = waited.current == null ? 0 : waited.current;
            target = waited.target == null ? 0 : waited.target;
        }
        if (target <= 0) {
            log.log("   " + label + ": target 无效，跳过");
            return;
        }
        int need = Math.max(1, target - current);
        int sent = 0;
        Random random = new Random();
        for (int i = 0; i < need; i++) {
            if (pace && mpGap() > 0) {
                double jitter = random.nextDouble() * Math.min(10.0, mpGap() * 0.25);
                WbHttp.sleep(mpGap() + jitter);
            }
            JSONArray events = eventsFn.build(i);
            WbEvents.mpReport(token, uid, nick, events);
            sent += events.size();
            if (i < need - 1 && !pace) {
                WbHttp.sleep(1.5);
            }
        }
        log.log("   " + label + ": 判据已上报（" + need + " 次 / " + sent + " 个事件，目标 " + target + "）");
        WbHttp.sleep(2.5);
        WbTasks.Row fresh = WbTasks.find(token, uid, code, WbEvents.mpTaskHeaders());
        if (fresh == null) {
            log.log("   " + label + ": 回读失败，留待下一轮");
            return;
        }
        if ("completed".equals(fresh.status) || "claimed".equals(fresh.status)) {
            log.log("   " + label + ": ✅ 已完成 " + fresh.progressText());
            if ("completed".equals(fresh.status)) {
                WbTasks.claim(token, uid, log, code, true, book);
            }
        } else {
            log.log("   " + label + ": " + fresh.progressText() + "（服务端暂未关联）");
        }
    }

    /**
     * 小程序口径 accept，返回 {status, message}
     */
    private static String[] mpAccept(String token, String uid, String code) {
        JSONArray codes = new JSONArray();
        codes.add(code);
        JSONObject body = new JSONObject(true);
        body.put("task_codes", codes);
        WbHttp.Resp resp = WbHttp.post(WbEvents.BASE + "/v2/activity/growth/tasks/accept",
                WbEvents.mpTaskHeaders(), JSON.toJSONString(body), 20);
        JSONObject payload = resp.jsonOrEmpty();
        JSONObject data = payload.getJSONObject("data");
        JSONArray results = data == null ? null : data.getJSONArray("results");
        if (results != null && !results.isEmpty()) {
            JSONObject item = results.getJSONObject(0);
            return new String[]{WbTasks.text(item.get("status")), WbTasks.text(item.get("message"))};
        }
        return new String[]{WbTasks.text(payload.get("msg")), ""};
    }

    /**
     * 链式任务未解锁时输出可读提示（含解锁日期）
     */
    private static boolean lockedHint(WbLog log, String label, String message) {
        Matcher matcher = LOCKED_PATTERN.matcher(message == null ? "" : message);
        if (!matcher.find()) {
            return false;
        }
        log.log("   " + label + ": 今日未解锁（链式任务每日零点解锁下一环，"
                + matcher.group(1) + " 零点自动解锁，下次运行自动推进）");
        return true;
    }

    /**
     * accept 后 target 仍未下发时有界回读，禁止按 1 冒领
     */
    private static WbTasks.Row waitTarget(String token, String uid, String code, String label, WbLog log) {
        for (int i = 0; i < TARGET_WAIT_ROUNDS; i++) {
            WbHttp.sleep(TARGET_WAIT_SECONDS);
            WbTasks.Row row = WbTasks.find(token, uid, code, WbEvents.mpTaskHeaders());
            if (row == null) {
                continue;
            }
            if ("completed".equals(row.status) || "claimed".equals(row.status)) {
                return row;
            }
            if (row.target != null && row.target > 0) {
                return row;
            }
        }
        log.log("   " + label + ": target 仍未下发，留待下一轮，不按 1 冒领");
        return null;
    }

    /**
     * 取一个真实专家 id/name（mp 专家类任务的判据要带真实身份）
     */
    private static String[] pickExpert(String token, String uid) {
        try {
            JSONObject body = new JSONObject(true);
            body.put("edition_mode", "all,domestic");
            body.put("page", 1);
            body.put("page_size", 20);
            body.put("sort_by", "use_count");
            body.put("sort_order", "desc");
            JSONArray categories = new JSONArray();
            categories.add(EXPERT_CATEGORY);
            body.put("categories", categories);
            body.put("expert_type", "agent");
            WbHttp.Resp resp = WbHttp.postRetry(WbEvents.CBDOMAIN
                            + "/v2/operation-platform/market/expert/list",
                    WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 3, 1, 25);
            JSONObject data = resp.jsonOrEmpty().getJSONObject("data");
            JSONArray experts = data == null ? null : data.getJSONArray("experts");
            if (experts != null) {
                for (int i = 0; i < experts.size(); i++) {
                    JSONObject expert = experts.getJSONObject(i);
                    if (expert == null) {
                        continue;
                    }
                    String id = expert.getString("expert_id");
                    if (id == null || id.isEmpty()) {
                        continue;
                    }
                    Object display = expert.get("display_name_zh");
                    String name = display instanceof JSONObject
                            ? WbTasks.text(((JSONObject) display).get("zh")) : WbTasks.text(display);
                    return new String[]{id, name.isEmpty() ? id : name};
                }
            }
        } catch (Exception ignored) {
            // 落到内置兜底
        }
        return new String[]{"WorkspaceBuilder", "工作台搭建师"};
    }

    private static double mpGap() {
        String raw = WbTokenStore.env("WORKBUDDY_MP_GAP");
        if (raw.isEmpty()) {
            return 45.0;
        }
        try {
            return Math.max(0, Double.parseDouble(raw));
        } catch (NumberFormatException e) {
            return 45.0;
        }
    }
}
