package top.srcrs.task;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.srcrs.core.SignTask;
import top.srcrs.domain.SignResult;
import top.srcrs.workbuddy.WbAccount;
import top.srcrs.workbuddy.WbChat;
import top.srcrs.workbuddy.WbCheckin;
import top.srcrs.workbuddy.WbEvents;
import top.srcrs.workbuddy.WbHttp;
import top.srcrs.workbuddy.WbIntl;
import top.srcrs.workbuddy.WbLog;
import top.srcrs.workbuddy.WbMini;
import top.srcrs.workbuddy.WbPlay;
import top.srcrs.workbuddy.WbTasks;
import top.srcrs.workbuddy.WbTime;
import top.srcrs.workbuddy.WbTokenStore;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * WorkBuddy 签到与成长任务（国内版 + 国际版）。
 *
 * <p>国内版跑完整条链路：Token 续期 → 积分/用量/成长查询 → 任务快照 →
 * 接受任务 → 签到与每日活跃 → 云端任务 / 小程序链式任务 → 互动玩法 → 按进度补领 → 回读核对。
 * 国际版跑每日活跃链（探测 → 领取 → 活跃上报 / 保活 / 网页会话），等级任务只读核对。</p>
 *
 * <p>结果只写日志，不做任何外部推送——需要推送时由 {@code Run} 的汇总统一处理。</p>
 *
 * @author srcrs
 */
public class WorkBuddyTask implements SignTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(WorkBuddyTask.class);
    private static final String NAME = "WorkBuddy";
    /** 实际任务之间的统一间隔，避免连续写动作触发上游软限流 */
    private static final double REPORT_GAP = 1.05;

    private final Set<String> taskOnly;
    private final Set<String> taskSkip;
    private final WbLog log = LOGGER::info;

    public WorkBuddyTask() {
        this.taskOnly = parseFilter(WbTokenStore.env("WORKBUDDY_TASKS"));
        this.taskSkip = parseFilter(WbTokenStore.env("WORKBUDDY_SKIP_TASKS"));
    }

    /**
     * 是否配置了 WorkBuddy 凭据（国内或国际任意一个）
     */
    public static boolean configured() {
        return !WbTokenStore.env("WORKBUDDY_REFRESH_TOKEN").isEmpty() || WbIntl.configured();
    }

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public SignResult run() {
        long start = System.currentTimeMillis();
        List<String> report = new ArrayList<>();
        int okAccounts = 0;
        int totalAccounts = 0;

        if (!WbTokenStore.env("WORKBUDDY_REFRESH_TOKEN").isEmpty()) {
            log.log("🌱 ── WorkBuddy 国内版 ──");
            List<WbAccount> accounts = new WbTokenStore(WbTokenStore.stateDir()).accounts(log);
            if (accounts.isEmpty()) {
                log.log("❌ 未找到可用账号：请配置 WORKBUDDY_REFRESH_TOKEN（每行一个 手机号:AT:RT）");
            }
            for (int i = 0; i < accounts.size(); i++) {
                totalAccounts++;
                WbAccount account = accounts.get(i);
                WbLog accountLog = WbLog.prefixed(log, "[账号" + (i + 1) + "] ");
                AccountSummary summary = runAccount(account, i + 1, accountLog);
                report.add(summary.toReportLine());
                if (summary.failed) {
                    log.log("   ❌ 本账号异常已跳过（不影响其他账号）: " + summary.failure);
                } else {
                    okAccounts++;
                }
                WbHttp.sleep(2);
            }
        }

        if (WbIntl.configured()) {
            log.log("🤖 ── WorkBuddy 国际版 ──");
            List<WbIntl.Account> intlAccounts = WbIntl.parseAccounts();
            if (intlAccounts.isEmpty()) {
                log.log("❌ WORKBUDDY_INTL_TOKENS 里没有可用账号");
            }
            for (WbIntl.Account account : intlAccounts) {
                totalAccounts++;
                WbLog accountLog = WbLog.prefixed(log, "[国际版 " + account.note + "] ");
                try {
                    WbIntl.Result result = WbIntl.run(account, accountLog);
                    report.add(result.line);
                    if (result.ok) {
                        okAccounts++;
                    } else {
                        log.log("   ❌ 国际版账号未拿到任何回执（多为 AT 失效），请检查凭据");
                    }
                } catch (Exception e) {
                    log.log("   ❌ 国际版账号异常: " + e);
                    report.add("账号 " + account.note + "：❌ " + e);
                }
                WbHttp.sleep(2);
            }
        }

        String summary = buildReport(report, okAccounts, totalAccounts,
                (System.currentTimeMillis() - start) / 1000);
        log.log(summary);

        if (totalAccounts == 0) {
            return SignResult.fail(NAME, "未配置任何 WorkBuddy 凭据");
        }
        if (okAccounts == 0) {
            return SignResult.fail(NAME, "全部 " + totalAccounts + " 个账号执行失败，详见日志");
        }
        String brief = "共 " + totalAccounts + " 个账号，正常 " + okAccounts
                + "，失败 " + (totalAccounts - okAccounts);
        return okAccounts == totalAccounts
                ? SignResult.success(NAME, brief) : SignResult.fail(NAME, brief);
    }

    // ---------- 单账号全流程 ----------

    /**
     * 单账号执行结果
     */
    private static final class AccountSummary {

        String note = "";
        String creditsText = "";
        String usageText = "";
        String level = "?";
        String checkinStreak = "?";
        String activeStreak = "?";
        String energy = "?";
        Double creditsBefore;
        Double creditsAfter;
        int done;
        int total;
        List<String> rest = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        boolean failed;
        String failure = "";

        String toReportLine() {
            StringBuilder builder = new StringBuilder();
            builder.append("👤 账号 ").append(WbTokenStore.maskPhone(note)).append('\n');
            if (creditsBefore != null && creditsAfter != null) {
                double delta = creditsAfter - creditsBefore;
                builder.append("   💰 积分: ").append(WbCheckin.clean(creditsBefore)).append(" → ")
                        .append(WbCheckin.clean(creditsAfter)).append("（本轮 ")
                        .append(delta > 0 ? "+" : "").append(WbCheckin.clean(delta)).append("）\n");
            } else {
                builder.append("   💰 ").append(creditsText.isEmpty() ? "暂无数据" : creditsText).append('\n');
            }
            if (!usageText.isEmpty()) {
                builder.append("   📊 ").append(usageText).append('\n');
            }
            builder.append("   🌱 等级").append(level).append(" | 签到连签").append(checkinStreak)
                    .append("天 | 活跃连签").append(activeStreak).append("天 | 能量").append(energy).append('\n');
            if (total > 0) {
                builder.append("   ✅ 成长任务完成 ").append(done).append('/').append(total);
                if (rest.isEmpty()) {
                    builder.append("（已全部完成）");
                } else {
                    List<String> names = new ArrayList<>();
                    for (String code : rest) {
                        names.add(WbTasks.cn(code));
                    }
                    builder.append("，待完成: ").append(String.join("、", names));
                }
                builder.append('\n');
            }
            for (String note : notes) {
                builder.append("   · ").append(note).append('\n');
            }
            if (failed) {
                builder.append("   ❌ 本账号已跳过：").append(failure).append('\n');
            }
            return builder.toString().trim();
        }
    }

    private AccountSummary runAccount(WbAccount account, int index, WbLog log) {
        AccountSummary summary = new AccountSummary();
        summary.note = account.note.isEmpty() ? account.display() : account.note;
        log.log("");
        log.log("╭─ 👤 账号" + index + "  " + account.display());
        if (!account.hasToken()) {
            log.log("  ❌ AT 为空（续期失败、续期被跳过或凭据缺失），跳过此账号");
            summary.failed = true;
            summary.failure = "凭据缺失";
            return summary;
        }
        String token = account.accessToken;
        String uid = account.uid();
        String nick = account.nickname();

        // 先探成长域：企业版账号在这里就能识别，避免把上游 403 误报成「凭据失效」
        WbHttp.Resp probe = WbHttp.get(WbEvents.BASE + "/v2/activity/growth/profile",
                WbEvents.apiHeaders(token, uid), 25);
        JSONObject probePayload = probe.jsonOrEmpty();
        if (isUnapprovedChannel(probe.status(), probe.text())) {
            log.log("  🚫 渠道指纹拦截（HTTP " + probe.status() + " / 11-128）：本轮停止，不刷新、不重试");
            summary.failed = true;
            summary.failure = "渠道拦截（11-128）";
            return summary;
        }
        if (isAccountRestricted(probePayload)) {
            log.log("  🚫 账号受限（HTTP " + probe.status() + " / 11140）：本轮停止，不刷新、不重试");
            summary.failed = true;
            summary.failure = "账号受限（11140）";
            return summary;
        }
        if (probe.status() == 401 || probe.status() == 403 || probePayload.isEmpty()) {
            if (WbCheckin.isEnterpriseDenial(probe.status(), probePayload)) {
                log.log("  🏢 企业版账号：无个人成长体系，已跳过签到与全部成长/互动任务");
                summary.notes.add("企业版账号（无个人成长体系）");
                return summary;
            }
            log.log("  ❌ 凭据失效（HTTP " + probe.status() + "）：AT/RT 已过期或被轮换");
            log.log("     请重新登录桌面端或重新获取一行「手机号:AT:RT」后更新变量，本账号本次跳过");
            summary.failed = true;
            summary.failure = "凭据失效";
            return summary;
        }

        // ---- 查询 ----
        WbCheckin.Credits credits = WbCheckin.credits(token, uid);
        summary.creditsText = credits.text;
        summary.creditsBefore = credits.totalRemain;
        summary.usageText = WbCheckin.usage(token, uid);
        JSONObject profile = probePayload.getJSONObject("data");
        summary.level = profile == null ? "?" : WbTasks.text(profile.get("level"));
        summary.energy = WbTasks.text(WbCheckin.energy(token, uid));
        JSONObject streak = WbCheckin.streak(token, uid);
        JSONObject streakData = streak.getJSONObject("streak");
        summary.activeStreak = streakData == null ? "?" : WbTasks.text(streakData.get("days"));
        JSONObject checkinData = WbCheckin.statusData(token, uid);
        summary.checkinStreak = WbTasks.text(checkinData.get("streak_days"));
        if (summary.checkinStreak.isEmpty()) {
            summary.checkinStreak = "?";
        }
        log.log("💰 积分: " + credits.text);
        log.log("📊 用量: " + summary.usageText);
        log.log("🌱 成长: 等级" + summary.level + " 签到连签" + summary.checkinStreak
                + "天 活跃连签" + summary.activeStreak + "天 能量" + summary.energy);

        // ---- 任务快照 ----
        log.log("  📋 ── 任务阶段快照 ──");
        WbTasks.Snapshot snapshot = WbTasks.snapshot(token, uid, log);
        WbTasks.ClaimBook book = new WbTasks.ClaimBook();
        Set<String> doneCodes = new LinkedHashSet<>(snapshot.done);

        // 桌面任务先做：新账号要先有真实桌面会话，否则后续 accept 会被回滚、遥测不计数
        runDesktopTasks(token, uid, nick, log, snapshot);

        // 前置：无 Buddy 实例时其余任务 accept 会被拒绝（prerequisite not met: first_buddy）
        WbTasks.Row firstRow = snapshot.row("first_buddy");
        if (firstRow != null) {
            if (firstRow.isDone()) {
                log.log("   🐱首只Buddy: 已 " + firstRow.progressText());
            } else {
                WbPlay.ensureFirstBuddy(token, uid, nick, log);
            }
        } else {
            WbPlay.ensureFirstBuddy(token, uid, nick, log);
        }

        List<WbTasks.Row> acceptRows = snapshot.desktopOk ? snapshot.sourceRows("desktop") : null;
        WbTasks.acceptAll(token, uid, log, acceptRows, doneCodes,
                (code, fixLog) -> {
                    if ("first_buddy".equals(code)) {
                        return WbPlay.ensureFirstBuddy(token, uid, nick, fixLog);
                    }
                    return false;
                });

        // ---- 云端任务 ----
        log.log("  ☁️ ── 云端任务 ──");
        boolean[] checkedIn = {false};
        runCloud("每日签到", new String[]{"checkin"}, snapshot,
                () -> WbCheckin.sign(token, uid, nick, log, checkedIn));
        runCloud("GLM-5.2/和AI聊天5次", new String[]{"Model_chat_GLM5.2", "chat_5"}, snapshot,
                () -> {
                    chatN(token, uid, nick, "Model_chat_GLM5.2", 1,
                            new String[]{"你好，请介绍一下你自己"}, log);
                    chatN(token, uid, nick, "chat_5", 5,
                            new String[]{"你好", "今天天气怎么样？", "1+1等于几？",
                                    "Python是什么？", "推荐一本好书"}, log);
                });
        runCloud("夜猫子", new String[]{"black_cat"}, snapshot,
                () -> blackCat(token, uid, nick, log));
        runCloud("和平精英主题", new String[]{"Hp_Appearance"}, snapshot,
                () -> theme(token, uid, nick, log));
        runCloud("体验资料库", new String[]{"Library_read"}, snapshot,
                () -> library(token, uid, nick, log));
        runCloud("发现应用/企鹅教师助手", new String[]{"Buddy_App", "Buddy_App_QQ"}, snapshot,
                () -> buddyApps(token, uid, nick, log));

        // ---- 小程序链式任务 ----
        log.log("  📱 ── 小程序链式任务 ──");
        runCloud("小程序对话", new String[]{"Sequential_Tasks_1"}, snapshot,
                () -> WbMini.sequential1(token, uid, nick, log, book));
        runCloud("小程序专家对话", new String[]{"Sequential_Tasks_2"}, snapshot,
                () -> WbMini.sequential2(token, uid, nick, log, book));
        runCloud("小程序对话5次", new String[]{"Sequential_Tasks_3"}, snapshot,
                () -> WbMini.sequential3(token, uid, nick, log, book));
        runCloud("小程序定时任务", new String[]{"Sequential_Tasks_4"}, snapshot,
                () -> WbMini.sequential4(token, uid, nick, log, book));
        runCloud("小程序GLM5.2", new String[]{"Sequential_Tasks_5"}, snapshot,
                () -> WbMini.sequential5(token, uid, nick, log, book));
        runCloud("小程序对话10次", new String[]{"Sequential_Tasks_6"}, snapshot,
                () -> WbMini.sequential6(token, uid, nick, log, book));
        runCloud("PC灵感功能", new String[]{"Sequential_Tasks_7"}, snapshot,
                () -> WbMini.sequential7(token, uid, nick, log, book));

        // 盲盒/旅行/抽奖都消耗能量：先把已达标奖励结算掉，否则今天发的能量要等下一轮才可见
        WbTasks.claimReady(token, uid, log, book);

        // ---- 互动玩法 ----
        log.log("  🎮 ── 互动玩法 ──");
        runCloud("徽章", new String[]{"badges"}, snapshot, () -> WbPlay.badges(token, uid, log));
        runCloud("Buddy 信息", new String[]{"buddy_info"}, snapshot,
                () -> WbPlay.buddyInfo(token, uid, log));
        if (want("travel") || want("blindbox")) {
            WbPlay.travelBlindboxCycle(token, uid, log, want("travel"), want("blindbox"));
            WbHttp.sleep(REPORT_GAP);
        } else {
            log.log("   ⏭️ 旅行/盲盒: 按配置跳过");
        }
        Integer streakDays = WbTasks.asInt(streakData == null ? null : streakData.get("days"));
        if (want("makeup")) {
            Integer afterMakeup = WbPlay.makeup(token, uid, log);
            if (afterMakeup != null) {
                streakDays = afterMakeup;
            }
            WbHttp.sleep(REPORT_GAP);
        }
        if (want("redeem")) {
            WbPlay.redeem(token, uid, log, streakDays);
            WbHttp.sleep(REPORT_GAP);
        }
        runCloud("抽奖", new String[]{"lottery"}, snapshot, () -> WbPlay.lottery(token, uid, log));
        runCloud("礼包/补偿", new String[]{"gift"}, snapshot,
                () -> WbPlay.giftCompensation(token, uid, log));

        // ---- 终态：补领 + 计分 ----
        log.log("  🎁 ── 领奖 ──");
        WbTasks.claimReady(token, uid, log, book);
        Double after = WbCheckin.credits(token, uid).totalRemain;
        summary.creditsAfter = after;

        List<WbTasks.Row> finalRows = WbTasks.fetch(token, uid, null, "/v2/activity/growth/tasks");
        if (finalRows == null) {
            finalRows = new ArrayList<>();
        }
        WbTasks.expiryReminders(finalRows, book, log);
        summary.done = WbTasks.summarize(finalRows, book)[0];
        summary.total = finalRows.size();
        summary.rest = WbTasks.unfinished(finalRows, book);
        if (!checkedIn[0]) {
            summary.notes.add("签到未确认到账（详见上方签到日志）");
        }
        log.log("🏁 " + WbTokenStore.maskPhone(summary.note) + ": 成长任务完成 "
                + summary.done + "/" + summary.total + "，等级" + summary.level
                + "，剩余: " + (summary.rest.isEmpty() ? "无" : cnList(summary.rest)));
        return summary;
    }

    private String cnList(List<String> codes) {
        List<String> names = new ArrayList<>();
        for (String code : codes) {
            names.add(WbTasks.cn(code));
        }
        return String.join("、", names);
    }

    // ---------- 子任务 ----------

    /**
     * 执行一个云端子任务：按配置与快照判断是否跳过
     */
    private void runCloud(String label, String[] codes, WbTasks.Snapshot snapshot, Runnable action) {
        if (!want(codes)) {
            log.log("   ⏭️ " + label + ": 按配置跳过");
            return;
        }
        String reason = WbTasks.groupSkipReason(snapshot, codes);
        if (!reason.isEmpty()) {
            log.log("   ⏭️ " + label + ": 快照跳过（" + reason + "）");
            return;
        }
        try {
            action.run();
        } catch (Exception e) {
            log.log("   ⚠️ " + label + " 异常: " + WbTasks.cut(e.toString(), 80));
        }
        WbHttp.sleep(REPORT_GAP);
    }

    /**
     * 桌面端任务：Windows 走真实桌面换血（本移植版不启用），其余环境走指纹上报
     */
    private void runDesktopTasks(String token, String uid, String nick, WbLog log,
                                 WbTasks.Snapshot snapshot) {
        WbTasks.Row richRow = desktopRow(token, uid, snapshot, "RichMeow_Chat");
        WbTasks.Row skillRow = desktopRow(token, uid, snapshot, "skill_1");
        boolean needChat = needsAction(richRow, snapshot, "RichMeow_Chat");
        boolean needSkill = needsAction(skillRow, snapshot, "skill_1");
        if (richRow == null && skillRow == null) {
            log.log("  🖥️ 桌面任务: 未下发 RichMeow_Chat / skill_1，跳过");
            return;
        }
        if (!needChat && !needSkill) {
            log.log("  🖥️ 桌面任务: 无需执行（已结算、锁定或未下发），跳过");
            return;
        }
        if (!want("desktop", "RichMeow_Chat", "skill_1")) {
            log.log("  🖥️ 桌面任务: 按配置跳过（desktop）");
            return;
        }
        log.log("  🖥️ ── 桌面任务（指纹上报） ──");
        if (needChat) {
            String conversationId = WbEvents.newConversationId();
            String requestId = WbEvents.newMessageId();
            String messageId = WbEvents.newMessageId();
            int status = WbEvents.reportDesktop(token, uid, nick,
                    WbEvents.desktopChatSequence(conversationId, requestId, messageId,
                            "fast-model", "fast-model"));
            log.log("   桌面对话(指纹): " + (status >= 200 && status < 300
                    ? "✅ 6连事件已上报" : "失败 HTTP " + status));
            WbHttp.sleep(1.5);
        }
        if (needSkill) {
            // 技能任务：真实对话拿服务端消息 id，再补 skill_info（判据要 JOIN 真实会话）
            WbChat.ChatResult chat = WbChat.chat(token, uid, "skill",
                    "你好，帮我写一份简短的日报，回答OK即可");
            String conversationId = chat.conversationId.isEmpty()
                    ? WbEvents.newConversationId() : chat.conversationId;
            String messageId = chat.messageId.isEmpty()
                    ? WbEvents.newMessageId() : chat.messageId;
            JSONArray events = WbEvents.desktopChatSequence(conversationId, messageId, messageId,
                    "fast-model", "fast-model");
            for (int i = 0; i < events.size(); i++) {
                JSONObject event = events.getJSONObject(i);
                if ("chat_message_response".equals(event.getString("eventCode"))) {
                    // 模型发起工具调用（技能加载）语义
                    event.put("finishReason", "tool_calls");
                }
            }
            JSONObject skillInfo = new JSONObject(true);
            skillInfo.put("eventCode", "skill_info");
            skillInfo.put("id", "algorithmic-trading");
            skillInfo.put("skillId", "skill_2097350077599879168");
            skillInfo.put("skillVersion", "1.0.0");
            skillInfo.put("toolStatus", "success");
            skillInfo.put("fileCount", 56);
            skillInfo.put("source", "workbuddy-desktop");
            skillInfo.put("conversationId", conversationId);
            skillInfo.put("requestId", messageId);
            skillInfo.put("messageId", messageId);
            skillInfo.put("traceId", messageId);
            skillInfo.put("requestModelId", "fast-model");
            skillInfo.put("requestModelName", "fast-model");
            events.add(skillInfo);
            int status = WbEvents.reportDesktop(token, uid, nick, events);
            log.log("   尝鲜热门技能(指纹): " + (status >= 200 && status < 300
                    ? "✅ 真实对话 + skill_info 已上报" : "失败 HTTP " + status));
            WbHttp.sleep(1.5);
        }
        for (String code : new String[]{"RichMeow_Chat", "skill_1"}) {
            boolean needed = "RichMeow_Chat".equals(code) ? needChat : needSkill;
            if (!needed) {
                continue;
            }
            WbTasks.Row row = WbTasks.find(token, uid, code, null);
            log.log("   " + code + ": " + (row == null ? "未下发" : row.progressText()));
            if (row != null && "completed".equals(row.status)) {
                WbTasks.claim(token, uid, log, code, false, new WbTasks.ClaimBook());
            }
        }
    }

    /**
     * 取桌面口径的任务行：快照里有就用快照，快照缺这一口径时补查一次
     */
    private WbTasks.Row desktopRow(String token, String uid, WbTasks.Snapshot snapshot, String code) {
        WbTasks.Row row = snapshot.row(code);
        if (row != null) {
            return row;
        }
        if (snapshot.desktopOk) {
            return null;
        }
        return WbTasks.find(token, uid, code, null);
    }

    /**
     * 是否还需要动作：已结算 / 已达标 / 未解锁 / 未下发都不动
     */
    private boolean needsAction(WbTasks.Row row, WbTasks.Snapshot snapshot, String code) {
        if (row == null) {
            return false;
        }
        if (row.locked || row.isDone() || row.isReady()) {
            return false;
        }
        return WbTasks.needsAction(snapshot, code);
    }

    /**
     * 通用聊天任务：chat_5 / Model_chat_GLM5.2（真实对话 + 遥测事件）
     */
    private void chatN(String token, String uid, String nick, String code, int times,
                       String[] prompts, WbLog log) {
        for (int i = 0; i < times; i++) {
            WbTasks.Row row = WbTasks.find(token, uid, code, null);
            if (row == null) {
                // 任务未下发（已下线/未开放）：继续发真实对话只会白扣积分
                log.log("   " + code + ": 当前任务列表未下发（可能已下线），跳过");
                return;
            }
            int current = row.current == null ? 0 : row.current;
            int target = row.target == null || row.target <= 0 ? times : row.target;
            if ("completed".equals(row.status) || "claimed".equals(row.status) || current >= target) {
                break;
            }
            String prompt = prompts[i % prompts.length];
            WbChat.ChatResult chat = WbChat.chat(token, uid, code, prompt);
            if (chat.ok()) {
                WbEvents.report(token, uid, nick,
                        WbEvents.chatRequestEvents(uid, nick, chat.conversationId, prompt, chat.text, "craft"));
            }
            WbHttp.sleep(4);
        }
        WbTasks.Row row = WbTasks.find(token, uid, code, null);
        log.log("   " + code + ": " + (row == null ? "未下发" : row.progressText()));
    }

    /**
     * 夜猫子：官方规则「每日 1 次 × 累计 3 天」，有响应即停，不空跑
     */
    private void blackCat(String token, String uid, String nick, WbLog log) {
        WbTasks.Row row = WbTasks.find(token, uid, "black_cat", null);
        if (row == null) {
            log.log("   夜猫子: 当前任务列表未下发 black_cat（可能已下线），跳过");
            return;
        }
        if (row.isDone()) {
            log.log("   夜猫子: 已 " + row.progressText());
            return;
        }
        if (!WbTime.withinNightWindow()) {
            log.log("   夜猫子: 仅23:00-08:00计数（CST），当前北京时间" + WbTime.hour() + "点，跳过");
            return;
        }
        String[] prompts = {"今天天气怎么样？", "1+1等于几？", "讲个笑话"};
        for (int attempt = 0; attempt < 3; attempt++) {
            WbChat.ChatResult chat = WbChat.chat(token, uid, "night", prompts[attempt % prompts.length]);
            if (chat.ok()) {
                WbEvents.report(token, uid, nick, WbEvents.chatRequestEvents(uid, nick,
                        chat.conversationId, "聊天", chat.text, "night"));
                log.log("   夜猫子: 第" + (attempt + 1) + "次对话 ✅（回复" + chat.text.length()
                        + "字）——当日计数完成");
                break;
            }
            log.log("   夜猫子: 第" + (attempt + 1) + "次对话 ❌（无回复，"
                    + (attempt < 2 ? "将重试" : "已达重试上限") + "）");
            WbHttp.sleep(5);
        }
        WbTasks.Row fresh = WbTasks.find(token, uid, "black_cat", null);
        log.log("   夜猫子: " + (fresh == null ? "未下发" : fresh.progressText())
                + "（每日1次×累计3天）");
    }

    /**
     * 和平精英主题：主题目录取真 resource_key + meta，set 后补 skin_apply 事件
     */
    private void theme(String token, String uid, String nick, WbLog log) {
        WbTasks.Row row = WbTasks.find(token, uid, "Hp_Appearance", null);
        if (row == null) {
            log.log("   和平精英主题: 不在任务列表，跳过");
            return;
        }
        if (row.isDone()) {
            log.log("   和平精英主题: 已 " + row.status);
            return;
        }
        String key = "theme-tkmw7j";
        String vipLevel = "free";
        String series = "craft";
        try {
            JSONObject body = new JSONObject(true);
            body.put("platform", "client");
            body.put("kind", "theme");
            body.put("version", WbEvents.DESKTOP_VERSION);
            body.put("lang", "zh-CN");
            JSONObject payload = WbHttp.post(WbEvents.BASE
                            + "/v2/operation-platform/appearance/resources",
                    WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20).jsonOrEmpty();
            JSONObject data = payload.getJSONObject("data");
            JSONArray resources = data == null ? null : data.getJSONArray("resources");
            if (resources != null) {
                for (int i = 0; i < resources.size(); i++) {
                    JSONObject item = resources.getJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    String name = WbTasks.text(item.get("name"));
                    String id = WbTasks.text(item.get("id"));
                    if (name.contains("和平精英") || id.toLowerCase().contains("pubg")) {
                        key = id.isEmpty() ? key : id;
                        vipLevel = WbTasks.text(item.get("vip_level"));
                        series = WbTasks.text(item.get("series"));
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
            // 拉不到目录就用内置的 resource_key
        }
        JSONObject body = new JSONObject(true);
        body.put("kind", "theme");
        body.put("resource_key", key);
        JSONObject result = WbHttp.post(WbEvents.BASE + "/portal/user-asset/appearance/set",
                WbEvents.apiHeaders(token, uid), JSON.toJSONString(body), 20).jsonOrEmpty();
        Integer code = result.getInteger("code");
        if (code != null && code == 0) {
            WbHttp.sleep(2);
            JSONArray events = new JSONArray();
            JSONObject event = new JSONObject(true);
            event.put("eventCode", "appearance_skin_apply");
            event.put("action", "apply");
            event.put("source", "settings_close");
            event.put("id", key);
            event.put("vipLevel", vipLevel.isEmpty() ? "free" : vipLevel);
            event.put("series", series.isEmpty() ? "craft" : series);
            event.put("type", "personal");
            events.add(event);
            WbEvents.report(token, uid, nick, events);
            WbHttp.sleep(6);
        }
        WbTasks.Row fresh = WbTasks.find(token, uid, "Hp_Appearance", null);
        log.log("   和平精英主题: " + (fresh == null ? "未下发" : fresh.progressText()));
    }

    /**
     * 体验资料库：web 域点击事件上报后回读
     */
    private void library(String token, String uid, String nick, WbLog log) {
        WbTasks.Row row = WbTasks.find(token, uid, "Library_read", null);
        if (row == null) {
            log.log("   体验资料库: 不在任务列表，跳过");
            return;
        }
        if (row.isDone()) {
            log.log("   体验资料库: 已 " + row.status);
            return;
        }
        WbHttp.Resp resp = WbEvents.reportWeb(token, uid, nick, "web_element_click",
                "https://www.workbuddy.cn/space/d/o0KWYeynteVv06UnAZqIFm",
                "library_doc_intro_click", "WorkBuddy资料库介绍");
        JSONObject payload = resp.jsonOrEmpty();
        if (!resp.ok() || !WbTasks.apiCodeOk(payload.get("code"))) {
            log.log("   体验资料库: 上报失败 HTTP " + resp.status() + " code=" + payload.get("code"));
            return;
        }
        WbHttp.sleep(6);
        WbTasks.Row fresh = WbTasks.find(token, uid, "Library_read", null);
        log.log("   体验资料库: " + (fresh == null ? "未下发" : fresh.progressText()));
        if (fresh != null && "completed".equals(fresh.status)) {
            WbTasks.claim(token, uid, log, "Library_read", false, new WbTasks.ClaimBook());
        }
    }

    /**
     * 发现应用 / 企鹅教师助手：桌面 buddy 五连事件
     */
    private void buddyApps(String token, String uid, String nick, WbLog log) {
        for (String code : new String[]{"Buddy_App", "Buddy_App_QQ"}) {
            WbTasks.Row row = WbTasks.find(token, uid, code, null);
            if (row == null) {
                log.log("   " + code + ": 当前任务列表未下发（可能已下线），跳过");
                continue;
            }
            if (row.isDone()) {
                continue;
            }
            String buddyId = code.contains("QQ") ? "cb_y5Dy46tPQGGWtueMxXbe" : "buddy-app-default";
            String buddyName = code.contains("QQ") ? "企鹅教师助手" : "发现应用";
            int status = WbEvents.reportDesktop(token, uid, nick,
                    WbEvents.desktopBuddySequence(buddyId, buddyName));
            if (status < 200 || status >= 300) {
                log.log("   " + code + ": buddyapp 五连上报失败 HTTP " + status);
                continue;
            }
            WbHttp.sleep(4);
            WbTasks.Row fresh = WbTasks.find(token, uid, code, null);
            log.log("   " + code + ": buddyapp 五连已受理，回读 "
                    + (fresh == null ? "未下发" : fresh.progressText()));
            if (fresh != null && "completed".equals(fresh.status)) {
                WbTasks.claim(token, uid, log, code, false, new WbTasks.ClaimBook());
            }
        }
    }

    // ---------- 汇总 ----------

    private String buildReport(List<String> report, int ok, int total, long seconds) {
        StringBuilder builder = new StringBuilder();
        builder.append("========== WorkBuddy 运行报告 ==========\n");
        if (report.isEmpty()) {
            builder.append("（没有可汇报的账号）\n");
        }
        for (String line : report) {
            builder.append(line).append('\n');
        }
        builder.append("--------------------------------------\n");
        builder.append("共 ").append(total).append(" 个账号，正常 ").append(ok)
                .append("，失败 ").append(total - ok).append("；耗时 ").append(seconds).append(" 秒\n");
        builder.append("🕐 ").append(WbTime.timestamp());
        return builder.toString();
    }

    // ---------- 配置 ----------

    /**
     * 子任务开关：WORKBUDDY_TASKS（白名单）/ WORKBUDDY_SKIP_TASKS（黑名单）
     */
    private boolean want(String... codes) {
        if (taskOnly.isEmpty() && taskSkip.isEmpty()) {
            return true;
        }
        Set<String> names = new LinkedHashSet<>();
        for (String code : codes) {
            if (code != null) {
                names.add(code.trim().toLowerCase());
            }
        }
        for (String name : names) {
            if (taskSkip.contains(name)) {
                return false;
            }
        }
        if (taskOnly.isEmpty()) {
            return true;
        }
        for (String name : names) {
            if (taskOnly.contains(name)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> parseFilter(String raw) {
        Set<String> values = new LinkedHashSet<>();
        if (raw == null || raw.trim().isEmpty()) {
            return values;
        }
        for (String item : raw.split("[,，、\\s]+")) {
            if (!item.trim().isEmpty()) {
                values.add(item.trim().toLowerCase());
            }
        }
        return values;
    }

    // ---------- 错误分类 ----------

    private boolean isUnapprovedChannel(int status, String body) {
        String blob = body == null ? "" : body.toLowerCase();
        return blob.contains("11-128") || blob.contains("unapproved channel")
                || blob.contains("illegal api invocation") || blob.contains("渠道限制");
    }

    private boolean isAccountRestricted(JSONObject payload) {
        if (payload == null) {
            return false;
        }
        Integer code = payload.getInteger("code");
        if (code == null || code != 11140) {
            return false;
        }
        StringBuilder message = new StringBuilder();
        for (String key : new String[]{"msg", "message", "displayMsg", "displayTips"}) {
            message.append(WbTasks.text(payload.get(key))).append(' ');
        }
        String text = message.toString().toLowerCase();
        if (text.trim().isEmpty()) {
            return false;
        }
        for (String marker : new String[]{"rate-limiting", "rate limiting", "rate limit",
                "too many requests", "usage limit", "请求过于频繁", "限流"}) {
            if (text.contains(marker)) {
                return false;
            }
        }
        for (String marker : new String[]{"request illegal", "account restricted",
                "account is restricted", "account has been restricted", "restricted account",
                "account illegal", "unusual activity", "账号受限", "账号被限制",
                "账号存在异常行为", "账号异常", "账号非法", "账户受限", "账户被限制",
                "账户存在异常行为", "账户异常", "账户非法", "已被限制使用"}) {
            if (text.contains(marker)) {
                return true;
            }
        }
        return false;
    }
}
