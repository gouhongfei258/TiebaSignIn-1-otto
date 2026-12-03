package top.srcrs.workbuddy;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 成长任务：快照、批量接受、领奖与终态统计。
 *
 * <p>这套流程里有三个坑，代码里逐条对齐了上游的结论：</p>
 * <ol>
 *   <li>桌面 / 小程序 / 等级是<b>三套口径</b>，任务行不完全互为超集，必须分别读再合并；</li>
 *   <li>accept 是<b>逐任务</b>返回状态的，顶层 code=0 只代表请求送达；且落账是异步的，
 *       回读要等几秒、读多次，不能把在途任务判成失败；</li>
 *   <li>领奖只看「回执带奖励」或「回读 claimed」，不能拿 reward_credit 配置值冒充到账。</li>
 * </ol>
 *
 * @author srcrs
 */
public final class WbTasks {

    private static final String TASKS_PATH = "/v2/activity/growth/tasks";
    private static final String ACCEPT_PATH = "/v2/activity/growth/tasks/accept";
    private static final double WRITE_GAP = 1.5;
    private static final double ACCEPT_SETTLE_GAP = 1.5;
    private static final double ACCEPT_BATCH_SETTLE = 2.0;
    private static final int ACCEPT_BATCH_TRIES = 3;

    /** 任务代码 → 中文名 */
    private static final Map<String, String> NAMES = new LinkedHashMap<>();

    static {
        NAMES.put("create_canvas", "设计创意模式");
        NAMES.put("playbook_prompt", "探索优秀灵感");
        NAMES.put("RichMeow_Chat", "桌面端对话");
        NAMES.put("Library_read", "体验资料库");
        NAMES.put("Expert_lighthouse", "腾讯轻量云专家");
        NAMES.put("Expert_Philanthropy", "公益专家");
        NAMES.put("Hp_Appearance", "和平精英主题");
        NAMES.put("Buddy_App", "发现应用");
        NAMES.put("Buddy_App_QQ", "企鹅教师助手");
        NAMES.put("Model_chat_GLM5.2", "GLM-5.2模型对话");
        NAMES.put("black_cat", "夜猫子活动");
        NAMES.put("Expert_team_use_3", "召唤3次专家团");
        NAMES.put("first_buddy", "领取Buddy");
        NAMES.put("chat_5", "和AI聊天5次");
        NAMES.put("skill_share", "分享技能给好友");
        NAMES.put("skill_1", "尝鲜热门技能");
        NAMES.put("expert_5", "召唤5次专家");
        NAMES.put("template_5", "使用5个模板");
        NAMES.put("automation_1", "设置自动化任务");
        NAMES.put("workstation_expert", "工作台搭建师");
        NAMES.put("WorkBuddy_Valorant", "无畏契约拼豆专家");
        NAMES.put("expert_use_maidehao", "中国电商运营专家");
        NAMES.put("expert_use_douyinyin", "抖音策略师");
        NAMES.put("expert_use_shangjia_xuanchuan", "商家宣传页与海报设计师");
        NAMES.put("expert_use_bowangwang", "直播电商教练");
        NAMES.put("wb_wechat_oa_subscribe_task", "关注公众号");
        NAMES.put("Sequential_Tasks_1", "小程序对话");
        NAMES.put("Sequential_Tasks_2", "小程序专家对话");
        NAMES.put("Sequential_Tasks_3", "小程序对话5次");
        NAMES.put("Sequential_Tasks_4", "小程序定时任务");
        NAMES.put("Sequential_Tasks_5", "小程序GLM5.2");
        NAMES.put("Sequential_Tasks_6", "小程序对话10次");
        NAMES.put("Sequential_Tasks_7", "PC灵感功能");
        NAMES.put("school_season", "校园日活动");
    }

    /** 只在小程序口径下发的任务 */
    public static final Set<String> MP_TASK_CODES = new HashSet<>(Arrays.asList(
            "Sequential_Tasks_1", "Sequential_Tasks_2", "Sequential_Tasks_3",
            "Sequential_Tasks_4", "Sequential_Tasks_5", "Sequential_Tasks_6", "school_season"));

    /** 桌面端专属任务（领奖走桌面口径） */
    public static final Set<String> DESKTOP_ONLY_TASK_CODES = new HashSet<>(Arrays.asList(
            "expert_use_maidehao", "expert_use_douyinyin", "expert_use_shangjia_xuanchuan",
            "expert_use_bowangwang", "Expert_lighthouse", "WorkBuddy_Valorant"));

    private WbTasks() {
    }

    public static String cn(String code) {
        String name = NAMES.get(code);
        return name == null ? code : name;
    }

    // ---------- 任务行 ----------

    /**
     * 一条成长任务（合并三个口径后的统一视图）
     */
    public static final class Row {

        public final String code;
        public final String status;
        public final Integer current;
        public final Integer target;
        public final boolean locked;
        public final boolean claimed;
        public final String validStart;
        public final String validEnd;
        public final String jumpUrl;
        public final String title;
        public final String source;
        public final JSONObject raw;

        public Row(JSONObject raw, String source) {
            this.raw = raw == null ? new JSONObject() : raw;
            this.source = source == null ? "" : source;
            String codeValue = this.raw.getString("task_code");
            if (codeValue == null || codeValue.trim().isEmpty()) {
                codeValue = this.raw.getString("code");
            }
            this.code = codeValue == null ? "" : codeValue.trim();
            String statusValue = this.raw.getString("accept_status");
            if (statusValue == null || statusValue.trim().isEmpty()) {
                statusValue = this.raw.getString("status");
            }
            this.status = statusValue == null ? "" : statusValue.trim().toLowerCase();
            JSONObject progress = this.raw.getJSONObject("progress");
            if (progress == null) {
                progress = new JSONObject();
            }
            this.current = asInt(progress.get("current"));
            this.target = asInt(progress.get("target"));
            this.locked = truthy(this.raw.get("locked"));
            this.claimed = truthy(this.raw.get("claimed"));
            this.validStart = text(this.raw.get("valid_start"));
            this.validEnd = text(this.raw.get("valid_end"));
            this.jumpUrl = text(this.raw.get("jump_url"));
            String titleValue = text(this.raw.get("title"));
            if (titleValue.isEmpty()) {
                titleValue = text(this.raw.get("task_title"));
            }
            this.title = titleValue;
        }

        public boolean isDone() {
            return "claimed".equals(status) || claimed;
        }

        public boolean isReady() {
            if (locked || isDone()) {
                return false;
            }
            if ("completed".equals(status)) {
                return true;
            }
            if (!"accepted".equals(status) && !"completed".equals(status)) {
                return false;
            }
            int cur = current == null ? 0 : current;
            int tgt = target == null ? 0 : target;
            return tgt > 0 && cur >= tgt;
        }

        public boolean needsAction() {
            return !locked && !isDone() && !isReady();
        }

        public String progressText() {
            return (status.isEmpty() ? "未知" : status) + " "
                    + (current == null ? "-" : current) + "/" + (target == null ? "-" : target);
        }
    }

    /**
     * 三个口径合并后的任务快照
     */
    public static final class Snapshot {

        public final Set<String> have = new LinkedHashSet<>();
        public final Set<String> done = new LinkedHashSet<>();
        public final Set<String> ready = new LinkedHashSet<>();
        public final Set<String> actionable = new LinkedHashSet<>();
        public final Map<String, String> locked = new LinkedHashMap<>();
        public final Map<String, Row> rows = new LinkedHashMap<>();
        public final Map<String, List<Row>> sources = new LinkedHashMap<>();
        public final Map<String, Boolean> sourceOk = new LinkedHashMap<>();
        public final List<String> errors = new ArrayList<>();
        /** 桌面 + 小程序两个必读口径都成功时为 true */
        public boolean complete;
        public boolean desktopOk;

        public Row row(String code) {
            return rows.get(code);
        }

        public List<Row> sourceRows(String key) {
            List<Row> list = sources.get(key);
            return list == null ? new ArrayList<>() : list;
        }
    }

    /**
     * 读取一份任务列表；失败返回 null
     */
    public static List<Row> fetch(String token, String uid, Map<String, String> headers, String path) {
        WbHttp.Resp resp = WbHttp.get(WbEvents.BASE + path,
                headers == null ? WbEvents.apiHeaders(token, uid) : headers, 25);
        if (!resp.ok()) {
            return null;
        }
        JSONObject payload = resp.json();
        if (payload == null) {
            return null;
        }
        if (!apiCodeOk(payload.get("code"))) {
            return null;
        }
        JSONObject data = payload.getJSONObject("data");
        JSONArray tasks = data == null ? null : data.getJSONArray("tasks");
        List<Row> rows = new ArrayList<>();
        if (tasks == null) {
            return rows;
        }
        for (int i = 0; i < tasks.size(); i++) {
            JSONObject item = tasks.getJSONObject(i);
            if (item != null) {
                rows.add(new Row(item, ""));
            }
        }
        return rows;
    }

    /**
     * 构建本轮动作快照：桌面 / 小程序 / 等级三套口径分别读、合并
     */
    public static Snapshot snapshot(String token, String uid, WbLog log) {
        Snapshot snapshot = new Snapshot();
        String[][] sources = {
                {"desktop", "桌面", "/v2/activity/growth/tasks", "1"},
                {"mp", "小程序", "/v2/activity/growth/tasks", "1"},
                {"level", "等级", "/activity/growth/tasks", "0"},
        };
        for (String[] source : sources) {
            String key = source[0];
            String label = source[1];
            boolean required = "1".equals(source[3]);
            Map<String, String> headers = "mp".equals(key)
                    ? WbEvents.mpTaskHeaders() : WbEvents.apiHeaders(token, uid);
            List<Row> rows = fetch(token, uid, headers, source[2]);
            if (rows == null) {
                snapshot.sourceOk.put(key, false);
                snapshot.errors.add(label + ": 读取失败");
                continue;
            }
            snapshot.sourceOk.put(key, true);
            List<Row> labeled = new ArrayList<>();
            for (Row row : rows) {
                if (row.code.isEmpty()) {
                    continue;
                }
                Row item = new Row(row.raw, label);
                labeled.add(item);
                merge(snapshot, item);
            }
            snapshot.sources.put(key, labeled);
        }
        snapshot.desktopOk = Boolean.TRUE.equals(snapshot.sourceOk.get("desktop"));
        snapshot.complete = snapshot.desktopOk && Boolean.TRUE.equals(snapshot.sourceOk.get("mp"));
        if (log != null && !snapshot.errors.isEmpty()) {
            log.log("   ⚠️任务快照部分口径失败: " + String.join("；", snapshot.errors));
        }
        return snapshot;
    }

    private static void merge(Snapshot snapshot, Row row) {
        snapshot.have.add(row.code);
        if (!snapshot.rows.containsKey(row.code)) {
            snapshot.rows.put(row.code, row);
        }
        if (row.isDone()) {
            snapshot.done.add(row.code);
            snapshot.actionable.remove(row.code);
        } else if (row.isReady()) {
            snapshot.ready.add(row.code);
            snapshot.actionable.remove(row.code);
        }
        if (row.locked) {
            snapshot.locked.put(row.code, row.validStart.isEmpty()
                    ? "见任务页" : cut(row.validStart, 10));
        } else if (!snapshot.done.contains(row.code) && !snapshot.ready.contains(row.code)
                && row.needsAction()) {
            snapshot.actionable.add(row.code);
        }
    }

    /**
     * 动作阶段的跳过原因；空串表示应当真正执行
     */
    public static String skipReason(Snapshot snapshot, String code) {
        if (snapshot == null || code == null || code.trim().isEmpty()) {
            return "";
        }
        String key = code.trim();
        if (snapshot.done.contains(key)) {
            return "已完成/已领奖";
        }
        if (snapshot.ready.contains(key)) {
            return "已达标待领奖";
        }
        if (snapshot.actionable.contains(key)) {
            return "";
        }
        if (snapshot.locked.containsKey(key)) {
            String until = snapshot.locked.get(key);
            return "未到上线时间" + ("见任务页".equals(until) || until.isEmpty() ? "" : "（" + until + "）");
        }
        if (snapshot.complete && !snapshot.have.contains(key)) {
            return "该账号未下发此任务";
        }
        return "";
    }

    /**
     * 一组任务代码的合并跳过原因（全部都有原因时才算跳过）
     */
    public static String groupSkipReason(Snapshot snapshot, String... codes) {
        List<String> reasons = new ArrayList<>();
        for (String code : codes) {
            if (!isGrowthCode(code)) {
                continue;
            }
            String reason = skipReason(snapshot, code);
            if (reason.isEmpty()) {
                return "";
            }
            if (!reasons.contains(reason)) {
                reasons.add(reason);
            }
        }
        return String.join("；", reasons);
    }

    public static boolean isGrowthCode(String code) {
        return code != null && (NAMES.containsKey(code) || code.startsWith("expert_use_"));
    }

    /**
     * 快照判定是否需要动作（done/ready 优先，actionable 次之，locked/未下发不动作）
     */
    public static boolean needsAction(Snapshot snapshot, String code) {
        if (snapshot == null) {
            return true;
        }
        if (snapshot.done.contains(code) || snapshot.ready.contains(code)) {
            return false;
        }
        if (snapshot.actionable.contains(code)) {
            return true;
        }
        if (snapshot.locked.containsKey(code)) {
            return false;
        }
        if (snapshot.complete && !snapshot.have.contains(code)) {
            return false;
        }
        Row row = snapshot.row(code);
        return row == null || row.needsAction();
    }

    // ---------- 接受任务 ----------

    /**
     * 前置依赖补救钩子：accept 报 prerequisite not met 时由调用方补跑前置任务
     */
    public interface PrerequisiteFixer {
        boolean fix(String code, WbLog log);
    }

    /**
     * 接受全部未接受任务：批量 accept → 解析逐项结果 → 前置补救 → 未落账逐个重试
     */
    public static void acceptAll(String token, String uid, WbLog log, List<Row> rows,
                                 Set<String> doneCodes, PrerequisiteFixer fixer) {
        if (rows == null) {
            rows = fetch(token, uid, null, TASKS_PATH);
            if (rows == null) {
                log.log("   📋批量接受读取任务失败");
                return;
            }
        }
        Set<String> done = doneCodes == null ? new HashSet<>() : doneCodes;
        List<String> todo = new ArrayList<>();
        for (Row row : rows) {
            if (row.code.isEmpty() || row.locked) {
                continue;
            }
            if (!"not_accepted".equals(row.status) || row.claimed) {
                continue;
            }
            if (!done.contains(row.code) && !todo.contains(row.code)) {
                todo.add(row.code);
            }
        }
        if (todo.isEmpty()) {
            return;
        }
        Map<String, String[]> results = new HashMap<>();
        List<String[]> bad = new ArrayList<>();
        JSONArray codes = new JSONArray();
        codes.addAll(todo);
        JSONObject body = new JSONObject(true);
        body.put("task_codes", codes);
        WbHttp.Resp resp = WbHttp.post(WbEvents.BASE + ACCEPT_PATH,
                WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20);
        JSONObject payload = resp.json();
        if (payload == null) {
            log.log("   📋批量接受异常: 响应不是 JSON（HTTP " + resp.status() + "）");
            return;
        }
        JSONObject data = payload.getJSONObject("data");
        JSONArray items = data == null ? null : data.getJSONArray("results");
        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                JSONObject item = items.getJSONObject(i);
                if (item == null || item.getString("task_code") == null) {
                    continue;
                }
                results.put(item.getString("task_code"),
                        new String[]{text(item.get("status")), text(item.get("message"))});
            }
        }
        int settled = 0;
        int noResponse = 0;
        for (String code : todo) {
            String[] result = results.get(code);
            if (result == null) {
                noResponse++;
                continue;
            }
            if (acceptSettled(result[0], result[1])) {
                settled++;
            } else {
                bad.add(new String[]{code, result[0], result[1]});
            }
        }
        log.log("   📋批量接受 " + todo.size() + " 项 → 已结算 " + settled + " / 待回读 "
                + (bad.size() + noResponse) + (noResponse > 0 ? "（" + noResponse + " 项无返回）" : ""));
        for (int i = 0; i < bad.size() && i < 6; i++) {
            log.log("      … " + bad.get(i)[0] + " 待回读: " + bad.get(i)[1] + " " + cut(bad.get(i)[2], 70));
        }
        if (bad.size() > 6) {
            log.log("      ...另 " + (bad.size() - 6) + " 项");
        }

        // 前置依赖补救：message 形如 "prerequisite not met: first_buddy (...)"
        Map<String, List<String>> prerequisites = new LinkedHashMap<>();
        for (String[] item : bad) {
            String message = item[2];
            int idx = message.indexOf("prerequisite not met:");
            if (idx < 0) {
                continue;
            }
            String rest = message.substring(idx + "prerequisite not met:".length()).trim();
            String prereq = rest.split("[\\s(\\[\\]]")[0].trim();
            if (prereq.isEmpty()) {
                continue;
            }
            List<String> list = prerequisites.get(prereq);
            if (list == null) {
                list = new ArrayList<>();
                prerequisites.put(prereq, list);
            }
            list.add(item[0]);
        }
        for (Map.Entry<String, List<String>> entry : prerequisites.entrySet()) {
            List<String> waiting = entry.getValue();
            log.log("   🧩 " + waiting.size() + " 项待前置「" + entry.getKey() + "」满足: "
                    + String.join(",", waiting.subList(0, Math.min(6, waiting.size()))));
            boolean fixed = fixer != null && fixer.fix(entry.getKey(), log);
            if (!fixed) {
                log.log("      ⚠️ 前置「" + entry.getKey() + "」脚本无法自动完成，本次保持未登记");
            }
        }

        // 回读验证 + 逐个重试（上游存在 200+OK 但未落账的形态）
        WbHttp.sleep(ACCEPT_BATCH_SETTLE);
        Set<String> settledStates = new HashSet<>(Arrays.asList(
                "accepted", "already_accepted", "completed", "claimed"));
        List<String> pending = new ArrayList<>(todo);
        for (int round = 0; round < ACCEPT_BATCH_TRIES; round++) {
            Map<String, String> states = statusMap(token, uid, null);
            pending = new ArrayList<>();
            for (String code : todo) {
                if (!settledStates.contains(states.get(code))) {
                    pending.add(code);
                }
            }
            if (pending.isEmpty() || round + 1 >= ACCEPT_BATCH_TRIES) {
                break;
            }
            WbHttp.sleep(ACCEPT_BATCH_SETTLE);
        }
        if (pending.isEmpty()) {
            log.log("   ✅ 全部登记生效（" + todo.size() + " 项）");
            return;
        }
        log.log("   🔁 " + pending.size() + " 项未落账，逐个重试...");
        List<String> still = new ArrayList<>();
        for (String code : pending) {
            if (!acceptWithVerify(token, uid, code, log)) {
                still.add(code);
            }
            WbHttp.sleep(1);
        }
        if (still.isEmpty()) {
            log.log("   ✅ 重试后全部登记生效");
        } else {
            log.log("   ⚠️ 仍无法登记 " + still.size() + " 项: "
                    + String.join(",", still.subList(0, Math.min(10, still.size()))));
        }
    }

    /**
     * 逐个 accept 并回读验证（已登记返回 already_accepted 也算成功）
     */
    public static boolean acceptWithVerify(String token, String uid, String code, WbLog log) {
        Set<String> settled = new HashSet<>(Arrays.asList("accepted", "completed", "claimed"));
        String lastResult = "无回执";
        for (int attempt = 1; attempt <= 2; attempt++) {
            JSONArray codes = new JSONArray();
            codes.add(code);
            JSONObject body = new JSONObject(true);
            body.put("task_codes", codes);
            WbHttp.Resp resp = WbHttp.post(WbEvents.BASE + ACCEPT_PATH,
                    WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20);
            JSONObject payload = resp.json();
            if (payload == null) {
                lastResult = "响应解析异常（HTTP " + resp.status() + "）";
            } else {
                JSONObject data = payload.getJSONObject("data");
                JSONArray items = data == null ? null : data.getJSONArray("results");
                String status = items != null && !items.isEmpty()
                        ? text(items.getJSONObject(0).get("status")) : text(payload.get("msg"));
                Row row = find(token, uid, code, null);
                String state = row == null ? "" : row.status;
                if (resp.ok() && !settled.contains(state)) {
                    WbHttp.sleep(ACCEPT_SETTLE_GAP);
                    Row again = find(token, uid, code, null);
                    state = again == null ? state : again.status;
                }
                if (resp.ok() && settled.contains(state)) {
                    return true;
                }
                lastResult = "accept " + (status.isEmpty() ? "无返回" : status) + " 回读=" + state;
            }
            if (attempt < 2) {
                WbHttp.sleep(WRITE_GAP);
            }
        }
        log.log("      ✗ " + code + ": " + lastResult);
        return false;
    }

    private static boolean acceptSettled(String status, String message) {
        String state = status == null ? "" : status.trim().toLowerCase();
        if ("accepted".equals(state) || "already_accepted".equals(state)
                || "completed".equals(state) || "already_completed".equals(state)
                || "claimed".equals(state)) {
            return true;
        }
        String text = message == null ? "" : message.toLowerCase();
        return text.contains("already accepted") || text.contains("already completed")
                || text.contains("已接受") || text.contains("已完成");
    }

    // ---------- 查询 ----------

    /**
     * 按 task_code 查一行（headers 为空用桌面口径）
     */
    public static Row find(String token, String uid, String code, Map<String, String> headers) {
        List<Row> rows = fetch(token, uid, headers, TASKS_PATH);
        if (rows == null) {
            return null;
        }
        for (Row row : rows) {
            if (code.equals(row.code)) {
                return row;
            }
        }
        return null;
    }

    /**
     * task_code → accept_status 的映射（用于批量回读）
     */
    public static Map<String, String> statusMap(String token, String uid, Map<String, String> headers) {
        Map<String, String> states = new HashMap<>();
        List<Row> rows = fetch(token, uid, headers, TASKS_PATH);
        if (rows == null) {
            return states;
        }
        for (Row row : rows) {
            if (!row.code.isEmpty()) {
                states.put(row.code, row.status);
            }
        }
        return states;
    }

    // ---------- 领奖 ----------

    /**
     * 单账号的领奖回执簿（对应上游挂在 session 上的两个属性）
     */
    public static final class ClaimBook {

        public final Map<String, JSONObject> receipts = new LinkedHashMap<>();
        public final Set<String> unconfirmed = new LinkedHashSet<>();

        public boolean confirmed(String code) {
            JSONObject receipt = receipts.get(code);
            if (receipt == null) {
                return false;
            }
            if (receipt.getBooleanValue("readback_claimed")) {
                return true;
            }
            return claimResponseOk(200, wrapReceipt(receipt))[0];
        }

        private JSONObject wrapReceipt(JSONObject receipt) {
            JSONObject payload = new JSONObject(true);
            payload.put("code", 0);
            payload.put("data", receipt);
            return payload;
        }
    }

    /**
     * 领奖：chat 域 400 时自动降级 web 域
     */
    public static boolean claim(String token, String uid, WbLog log, String code, boolean mp, ClaimBook book) {
        Map<String, String> headers = mp ? WbEvents.mpTaskHeaders() : WbEvents.apiHeaders(token, uid);
        headers.put("Content-Type", "application/json");
        String url = WbEvents.BASE + "/activity/growth/tasks/" + code + "/claim";
        WbHttp.Resp resp = WbHttp.post(url, headers, "{}", 20);
        if (resp.status() == 400 && !mp) {
            Map<String, String> webHeaders = WbEvents.apiHeaders(token, uid);
            webHeaders.put("x-client-platform", "web");
            resp = WbHttp.post(url, webHeaders, "{}", 20);
        }
        JSONObject payload = resp.jsonOrEmpty();
        boolean ok = claimResponseOk(resp.status(), payload)[0];
        JSONObject data = payload.getJSONObject("data");
        if (data == null) {
            data = new JSONObject();
        }
        String message = text(payload.get("msg")).toLowerCase();
        if (data.getBooleanValue("already_claimed") || message.contains("already")
                || message.contains("已领取") || message.contains("已领过")) {
            JSONObject receipt = new JSONObject(true);
            receipt.put("already_claimed", true);
            book.receipts.put(code, receipt);
            book.unconfirmed.remove(code);
            log.log("   🎁领奖[" + code + "]: 已领过");
            return true;
        }
        if (ok) {
            book.receipts.put(code, new JSONObject(data));
            book.unconfirmed.remove(code);
            Object credit = data.get("credit") != null ? data.get("credit") : data.get("reward_credit");
            Object energy = data.get("energy") != null ? data.get("energy") : data.get("reward_energy");
            if (credit == null && energy == null) {
                log.log("   🎁领奖[" + code + "]: 回执确认已领取");
            } else {
                log.log("   🎁领奖[" + code + "]: +" + credit + "积分 +" + energy + "能量");
            }
            return true;
        }
        if (resp.ok()) {
            WbHttp.sleep(1);
            if (readback(token, uid, code, mp) != null) {
                JSONObject receipt = new JSONObject(true);
                receipt.put("readback_claimed", true);
                book.receipts.put(code, receipt);
                book.unconfirmed.remove(code);
                log.log("   🎁领奖[" + code + "]: 回读确认已领取（回执未提供到账额）");
                return true;
            }
            book.unconfirmed.add(code);
            log.log("   🎁领奖[" + code + "]: 回执未确认到账，本轮不再重复空 claim");
            return false;
        }
        log.log("   领奖[" + code + "]: 失败 HTTP " + resp.status() + " " + cut(message, 60));
        return false;
    }

    /**
     * 领奖后回读：只认 claimed / claimed=true / 实际奖励字段
     */
    public static Row readback(String token, String uid, String code, boolean mp) {
        List<Map<String, String>> sources = new ArrayList<>();
        sources.add(mp ? WbEvents.mpTaskHeaders() : null);
        if (!mp) {
            sources.add(WbEvents.mpTaskHeaders());
        }
        for (Map<String, String> headers : sources) {
            List<Row> rows = fetch(token, uid, headers, TASKS_PATH);
            if (rows == null) {
                continue;
            }
            for (Row row : rows) {
                if (!code.equals(row.code)) {
                    continue;
                }
                if ("claimed".equals(row.status) || row.claimed
                        || hasActualReward(row.raw)) {
                    return row;
                }
            }
        }
        return null;
    }

    private static boolean hasActualReward(JSONObject task) {
        String[] keys = {"actual_credit", "credited_credit", "granted_credit",
                "actual_energy", "credited_energy", "granted_energy"};
        for (String key : keys) {
            if (hasRewardValue(task.get(key))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 领取回执是否足以证明到账：必须带实际奖励，或 claimed / 幂等已领
     */
    public static boolean[] claimResponseOk(int status, JSONObject payload) {
        boolean httpOk = status >= 200 && status < 300;
        JSONObject data = payload == null ? null : payload.getJSONObject("data");
        if (data == null) {
            data = new JSONObject();
        }
        String message = payload == null ? "" : text(payload.get("msg")).toLowerCase();
        boolean hasReward = false;
        String[] keys = {"credit", "energy", "reward_credit", "reward_energy", "reward", "rewards"};
        for (String key : keys) {
            if (hasRewardValue(data.get(key))) {
                hasReward = true;
                break;
            }
        }
        Object claimed = data.get("claimed");
        boolean claimedOk = truthy(claimed);
        boolean success = httpOk && apiCodeOk(payload == null ? null : payload.get("code"))
                && (hasReward || claimedOk);
        boolean already = httpOk && (truthy(data.get("already_claimed"))
                || message.contains("already") || message.contains("已领取") || message.contains("已领过"));
        return new boolean[]{success || already};
    }

    /**
     * 奖励字段是否算「有值」：数字>0、非空集合、可解析成正数的字符串
     */
    private static boolean hasRewardValue(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() > 0;
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof java.util.Collection) {
            return !((java.util.Collection<?>) value).isEmpty();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty() || "{}".equals(text) || "[]".equals(text)
                || "null".equals(text) || "None".equals(text) || "false".equalsIgnoreCase(text)) {
            return false;
        }
        try {
            return Double.parseDouble(text) > 0;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    /**
     * 按进度补领全部已达标任务（桌面 + 小程序分别扫，同一任务优先小程序口径）
     */
    public static void claimReady(String token, String uid, WbLog log, ClaimBook book) {
        Map<String, Row> merged = new LinkedHashMap<>();
        Map<String, Boolean> mergedMp = new LinkedHashMap<>();
        Set<String> doneCodes = new LinkedHashSet<>();

        collectClaimable(token, uid, null, false, merged, mergedMp, doneCodes, book);
        collectClaimable(token, uid, WbEvents.mpTaskHeaders(), true, merged, mergedMp, doneCodes, book);

        int claimed = 0;
        for (Map.Entry<String, Row> entry : merged.entrySet()) {
            String code = entry.getKey();
            Row row = entry.getValue();
            if (doneCodes.contains(code) || !claimable(row)) {
                continue;
            }
            if (book.confirmed(code)) {
                log.log("   🎁领奖[" + code + "]: 已有确认回执，跳过重复 POST");
                continue;
            }
            if (book.unconfirmed.contains(code)) {
                log.log("   🎁领奖[" + code + "]: 本轮已尝试但未确认到账，跳过重复空 claim");
                continue;
            }
            boolean useMp = Boolean.TRUE.equals(mergedMp.get(code)) || MP_TASK_CODES.contains(code);
            if (DESKTOP_ONLY_TASK_CODES.contains(code) && !Boolean.TRUE.equals(mergedMp.get(code))) {
                useMp = false;
            }
            boolean ok;
            try {
                ok = claim(token, uid, log, code, useMp, book);
            } catch (Exception e) {
                ok = false;
                log.log("   ⚠️领奖[" + code + "]异常: " + cut(e.toString(), 60));
            }
            boolean confirmed = book.confirmed(code);
            if (!confirmed && !book.receipts.containsKey(code)) {
                if (readback(token, uid, code, useMp) != null) {
                    JSONObject receipt = new JSONObject(true);
                    receipt.put("readback_claimed", true);
                    book.receipts.put(code, receipt);
                    confirmed = true;
                }
            }
            if (confirmed) {
                book.unconfirmed.remove(code);
                claimed++;
            } else {
                book.unconfirmed.add(code);
                log.log("   🎁领奖[" + code + "]: 未确认到账，本轮不计完成且不再重复空 claim");
            }
            WbHttp.sleep(1);
        }
        if (claimed == 0) {
            log.log("   无达标未领奖励");
        } else {
            log.log("   🎁 达标补领完成: " + claimed + " 项");
        }
    }

    private static void collectClaimable(String token, String uid, Map<String, String> headers, boolean mp,
                                         Map<String, Row> merged, Map<String, Boolean> mergedMp,
                                         Set<String> doneCodes, ClaimBook book) {
        List<Row> rows = fetch(token, uid, headers, TASKS_PATH);
        if (rows == null) {
            return;
        }
        for (Row row : rows) {
            if (row.code.isEmpty()) {
                continue;
            }
            if (row.isDone()) {
                doneCodes.add(row.code);
                book.unconfirmed.remove(row.code);
                continue;
            }
            boolean canClaim = claimable(row);
            Row old = merged.get(row.code);
            if (old == null) {
                merged.put(row.code, row);
                mergedMp.put(row.code, mp);
            } else if (canClaim && !claimable(old)) {
                merged.put(row.code, row);
                mergedMp.put(row.code, mp);
            } else if (canClaim && claimable(old) && mp && !Boolean.TRUE.equals(mergedMp.get(row.code))) {
                merged.put(row.code, row);
                mergedMp.put(row.code, true);
            }
        }
    }

    private static boolean claimable(Row row) {
        if (row.locked || row.isDone()) {
            return false;
        }
        if ("completed".equals(row.status)) {
            return true;
        }
        if (!"accepted".equals(row.status)) {
            return false;
        }
        int cur = row.current == null ? 0 : row.current;
        int tgt = row.target == null ? 0 : row.target;
        return tgt > 0 && cur >= tgt;
    }

    // ---------- 终态统计 ----------

    /**
     * 终态计分：只认明确 claimed 或本轮已确认回执的任务
     */
    public static int[] summarize(List<Row> rows, ClaimBook book) {
        int done = 0;
        List<String> rest = new ArrayList<>();
        for (Row row : rows) {
            if (row.code.isEmpty()) {
                continue;
            }
            if (row.isDone() || (book != null && book.confirmed(row.code))) {
                done++;
            } else {
                rest.add(row.code);
            }
        }
        return new int[]{done, rest.size()};
    }

    public static List<String> unfinished(List<Row> rows, ClaimBook book) {
        List<String> rest = new ArrayList<>();
        for (Row row : rows) {
            if (row.code.isEmpty()) {
                continue;
            }
            if (!row.isDone() && (book == null || !book.confirmed(row.code))) {
                rest.add(row.code);
            }
        }
        return rest;
    }

    /**
     * 7 天内到期提醒（只消费终态任务行，locked 与活动域任务不混入）
     */
    public static List<String> expiryReminders(List<Row> rows, ClaimBook book, WbLog log) {
        Map<String, List<Row>> grouped = new LinkedHashMap<>();
        for (Row row : rows) {
            if (row.code.isEmpty()) {
                continue;
            }
            List<Row> list = grouped.get(row.code);
            if (list == null) {
                list = new ArrayList<>();
                grouped.put(row.code, list);
            }
            list.add(row);
        }
        LocalDate today = WbTime.today();
        List<String> soon = new ArrayList<>();
        for (Map.Entry<String, List<Row>> entry : grouped.entrySet()) {
            boolean anyDone = false;
            for (Row row : entry.getValue()) {
                if (row.isDone()) {
                    anyDone = true;
                    break;
                }
            }
            if (anyDone || (book != null && book.confirmed(entry.getKey()))) {
                continue;
            }
            LocalDate expiry = null;
            String expiryText = "";
            for (Row row : entry.getValue()) {
                if (row.locked || row.validEnd.isEmpty()) {
                    continue;
                }
                try {
                    LocalDate date = LocalDate.parse(cut(row.validEnd, 10),
                            DateTimeFormatter.ISO_LOCAL_DATE);
                    if (expiry == null || date.isBefore(expiry)) {
                        expiry = date;
                        expiryText = cut(row.validEnd, 10);
                    }
                } catch (Exception ignored) {
                    // 日期格式不认识就跳过这条
                }
            }
            if (expiry == null) {
                continue;
            }
            long left = ChronoUnit.DAYS.between(today, expiry);
            if (left < 0) {
                soon.add(entry.getKey() + " " + expiryText + "（已过期）");
            } else if (left <= 7) {
                soon.add(entry.getKey() + " " + expiryText + "（" + left + " 天后到期）");
            }
        }
        if (!soon.isEmpty() && log != null) {
            log.log("   ⏰ 任务有效期提醒（未完成/未领奖）:");
            for (int i = 0; i < soon.size() && i < 6; i++) {
                log.log("      · " + soon.get(i));
            }
        }
        return soon;
    }

    // ---------- 小工具 ----------

    public static boolean apiCodeOk(Object code) {
        if (code == null) {
            return true;
        }
        if (code instanceof Number) {
            int value = ((Number) code).intValue();
            return value == 0 || value == 200;
        }
        String text = String.valueOf(code).trim();
        return "0".equals(text) || "200".equals(text);
    }

    public static Integer asInt(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        try {
            return (int) Double.parseDouble(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        String text = String.valueOf(value).trim();
        return "true".equalsIgnoreCase(text) || "1".equals(text);
    }

    public static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    public static String cut(String value, int length) {
        if (value == null) {
            return "";
        }
        return value.length() <= length ? value : value.substring(0, length);
    }
}
