package top.srcrs.workbuddy;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 令牌池：从环境变量自举、按需自动续期、并把轮换后的新令牌落盘。
 *
 * <p>与上游脚本一致的三条规则：</p>
 * <ul>
 *   <li>环境变量只负责「首次注入」，之后以本地令牌池为准，避免轮换后的 RT 被旧变量覆盖；</li>
 *   <li>距上次刷新超过 10 天，或 AT 将在 7 天内过期时自动续期（离线会话 30 天失效）；</li>
 *   <li>每次刷新都会换发新 RT，必须立刻写回，否则下次只能拿更旧的那份重新自举。</li>
 * </ul>
 *
 * @author srcrs
 */
public final class WbTokenStore {

    private static final String REFRESH_URL = "https://copilot.tencent.com/v2/plugin/auth/token/refresh";
    private static final String REFRESH_DOMAIN = "www.workbuddy.cn";
    private static final String STORE_NAME = "wb_refresh_tokens.json";
    private static final long REFRESH_INTERVAL_SECONDS = 10L * 86400;
    private static final long EXPIRE_MARGIN_SECONDS = 7L * 86400;

    private final File storeFile;

    public WbTokenStore(File stateDir) {
        this.storeFile = new File(stateDir, STORE_NAME);
    }

    /**
     * 状态目录：WORKBUDDY_STATE_DIR 优先，未设置时用工作目录下的 wb_state
     */
    public static File stateDir() {
        String custom = env("WORKBUDDY_STATE_DIR");
        File dir = custom.isEmpty() ? new File("wb_state") : new File(custom);
        if (!dir.exists() && !dir.mkdirs()) {
            // 目录建不出来时退化为当前目录，至少不阻断运行
            dir = new File(".");
        }
        return dir;
    }

    public File file() {
        return storeFile;
    }

    /**
     * 读取令牌池；文件不存在或格式错误返回 null
     */
    public JSONObject load() {
        if (!storeFile.isFile()) {
            return null;
        }
        try {
            String text = new String(Files.readAllBytes(storeFile.toPath()), StandardCharsets.UTF_8);
            Object parsed = JSON.parse(text);
            return parsed instanceof JSONObject ? (JSONObject) parsed : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void save(JSONObject store) {
        try {
            File parent = storeFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            File temp = new File(parent, STORE_NAME + ".tmp");
            Files.write(temp.toPath(), JSON.toJSONString(store).getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(temp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            // 落盘失败不阻断本轮，下一轮会从环境变量重新自举
        }
    }

    /**
     * 环境变量自举：令牌池不存在时，用 WORKBUDDY_REFRESH_TOKEN 生成
     */
    public void bootstrap(WbLog log) {
        JSONObject existing = load();
        if (existing != null && !existing.isEmpty()) {
            return;
        }
        JSONObject store = new JSONObject(true);
        for (String[] item : parseEnvTokens(env("WORKBUDDY_REFRESH_TOKEN"))) {
            String user = item[0];
            String at = item[1];
            String rt = item[2];
            if (rt.isEmpty() && at.isEmpty()) {
                continue;
            }
            String key = !user.isEmpty() ? user : (!at.isEmpty() ? WbJwt.user(at) : "acct-" + (store.size() + 1));
            if (key.isEmpty()) {
                key = "acct-" + (store.size() + 1);
            }
            store.put(key, entry(rt, at, null));
        }
        if (!store.isEmpty()) {
            save(store);
            log.log("📝 已自动生成 " + STORE_NAME + "（" + store.size() + " 个账号）");
        }
    }

    /**
     * 返回可运行的账号列表：先合并环境变量、再按需续期
     */
    public List<WbAccount> accounts(WbLog log) {
        bootstrap(log);
        JSONObject store = load();
        if (store == null) {
            store = new JSONObject(true);
        }
        mergeEnvTokens(store, log);
        autoRefresh(store, log);

        List<WbAccount> accounts = new ArrayList<>();
        for (Map.Entry<String, Object> entry : store.entrySet()) {
            if (!(entry.getValue() instanceof JSONObject)) {
                continue;
            }
            JSONObject value = (JSONObject) entry.getValue();
            accounts.add(new WbAccount(entry.getKey(),
                    value.getString("access_token"), value.getString("refresh_token")));
        }
        if (accounts.isEmpty()) {
            // 令牌池为空时的兜底：直接吃环境变量里给的 AT
            for (String[] item : parseEnvTokens(env("WORKBUDDY_REFRESH_TOKEN"))) {
                if (!item[1].isEmpty() || !item[2].isEmpty()) {
                    accounts.add(new WbAccount(item[0], item[1], item[2]));
                }
            }
        }
        return accounts;
    }

    /**
     * 把环境变量里新增的账号并入令牌池（按 JWT 身份去重，不覆盖已轮换的令牌）
     */
    private void mergeEnvTokens(JSONObject store, WbLog log) {
        String raw = env("WORKBUDDY_REFRESH_TOKEN");
        if (raw.isEmpty()) {
            return;
        }
        JSONObject identityIndex = new JSONObject(true);
        for (Map.Entry<String, Object> entry : store.entrySet()) {
            if (!(entry.getValue() instanceof JSONObject)) {
                continue;
            }
            JSONObject value = (JSONObject) entry.getValue();
            String identity = identity(entry.getKey(), value.getString("access_token"),
                    value.getString("refresh_token"));
            if (!identity.isEmpty() && !identityIndex.containsKey(identity)) {
                identityIndex.put(identity, entry.getKey());
            }
        }
        int added = 0;
        for (String[] item : parseEnvTokens(raw)) {
            String user = item[0];
            String at = item[1];
            String rt = item[2];
            if (rt.isEmpty() && at.isEmpty()) {
                continue;
            }
            String identity = identity(user, at, rt);
            if (identity.isEmpty() || identityIndex.containsKey(identity)) {
                continue;
            }
            String key = !user.isEmpty() ? user : (!at.isEmpty() ? WbJwt.user(at) : "env-" + (store.size() + 1));
            if (key.isEmpty()) {
                key = "env-" + (store.size() + 1);
            }
            if (store.containsKey(key)) {
                String base = key;
                int suffix = 2;
                while (store.containsKey(key)) {
                    key = base + "-" + suffix;
                    suffix++;
                }
            }
            store.put(key, entry(rt, at, null));
            identityIndex.put(identity, key);
            added++;
        }
        if (added > 0) {
            save(store);
            log.log("📝 从 WORKBUDDY_REFRESH_TOKEN 新增 " + added + " 个账号的刷新令牌");
        }
    }

    /**
     * 按「10 天未刷新 / AT 7 天内过期 / 只有 RT」判定并执行续期；
     * 设了 WORKBUDDY_SKIP_REFRESH 就整段跳过——续期会让服务端轮换 RT，
     * 而 CI 里的新 RT 无处保存，只会让 Secret 里那份提前作废
     */
    private void autoRefresh(JSONObject store, WbLog log) {
        if (skipRefresh()) {
            log.log("⏭️ 已跳过令牌续期（WORKBUDDY_SKIP_REFRESH 已开启）：续期会轮换 RT，"
                    + "Actions 里拿到的新 RT 无处保存，反而会让 Secret 里的那份提前失效");
            return;
        }
        long now = System.currentTimeMillis() / 1000L;
        List<String> due = new ArrayList<>();
        for (Map.Entry<String, Object> entry : store.entrySet()) {
            if (!(entry.getValue() instanceof JSONObject)) {
                continue;
            }
            JSONObject value = (JSONObject) entry.getValue();
            String at = value.getString("access_token");
            if (at == null || at.isEmpty()) {
                due.add(entry.getKey());
                continue;
            }
            long exp = WbJwt.exp(at);
            long lastRefresh = parseTime(value.getString("updated"));
            boolean stale = lastRefresh > 0 && now - lastRefresh > REFRESH_INTERVAL_SECONDS;
            boolean expiring = exp > 0 && exp - now < EXPIRE_MARGIN_SECONDS;
            if (stale || expiring || lastRefresh <= 0) {
                due.add(entry.getKey());
            }
        }
        if (due.isEmpty()) {
            return;
        }
        log.log("🔑 检查到 " + due.size() + " 个账号需要续期...");
        int badRefreshToken = 0;
        for (String key : due) {
            JSONObject value = (JSONObject) store.get(key);
            if (value == null) {
                continue;
            }
            String rt = value.getString("refresh_token");
            String at = value.getString("access_token");
            if (rt == null || rt.isEmpty()) {
                log.log("   ℹ️ " + maskPhone(key) + " 只有 AT 没有 RT，无法续期（AT 到期后请重新获取一行完整凭据）");
                continue;
            }
            for (String tip : sanity(rt, at)) {
                log.log("   🩺 " + maskPhone(key) + " 凭据体检: " + tip);
            }
            RefreshResult result = refreshOne(rt, at);
            if (result.accessToken != null) {
                JSONObject updated = entry(result.refreshToken, result.accessToken, nowText());
                store.put(key, updated);
                save(store);
                log.log("   🔄 " + maskPhone(key) + " token 已自动续期（新有效期 90 天）");
            } else {
                log.log("   ⚠️ " + maskPhone(key) + " 续期失败: " + result.error);
                if (result.error.contains("token format error") || result.error.contains("12153")) {
                    badRefreshToken++;
                }
            }
            WbHttp.sleep(1);
        }
        if (badRefreshToken > 0) {
            log.log("   💡 RT 被服务端判为非法格式（token format error / 12153），常见原因：");
            log.log("      1) 变量格式不是 手机号:AT:RT（顺序写反、带了引号/空格/换行也算）");
            log.log("      2) 粘成了别的应用的 token（例如 CodeBuddy CLI 的那一份）");
            log.log("      3) 该 RT 已被其他工具轮换过——最稳的是重新登录拿最新一行");
        }
    }

    /**
     * 续期单个 RT；失败时 accessToken 为 null，error 为原因
     */
    public RefreshResult refreshOne(String refreshToken, String accessToken) {
        String at = accessToken == null ? "" : accessToken.trim();
        java.util.Map<String, String> headers = WbHttp.headers(
                "X-Refresh-Token", refreshToken,
                "X-Auth-Refresh-Source", "plugin",
                "Content-Type", "application/json",
                "X-Request-ID", WbEvents.newMessageId(),
                "X-Domain", REFRESH_DOMAIN);
        if (!at.isEmpty()) {
            headers.put("Authorization", "Bearer " + at);
            String uid = WbJwt.uid(at);
            if (!uid.isEmpty()) {
                headers.put("X-User-Id", uid);
            }
        }
        WbHttp.Resp resp = WbHttp.post(REFRESH_URL, headers, "{}", 20);
        JSONObject payload = resp.jsonOrEmpty();
        JSONObject data = payload.getJSONObject("data");
        Integer code = payload.getInteger("code");
        if (code != null && code == 0 && data != null) {
            String newAt = data.getString("accessToken");
            if (newAt != null && !newAt.isEmpty()) {
                String newRt = data.getString("refreshToken");
                return new RefreshResult(newAt, newRt == null || newRt.isEmpty() ? refreshToken : newRt, "");
            }
        }
        String message = payload.getString("msg");
        return new RefreshResult(null, null, message == null ? ("HTTP " + resp.status()) : message);
    }

    /**
     * 凭据体检：把结构问题翻译成能直接照做的排障提示（不联网）
     */
    private List<String> sanity(String rt, String at) {
        List<String> tips = new ArrayList<>();
        String[][] pairs = {{"RT", rt}, {"AT", at}};
        for (String[] pair : pairs) {
            String name = pair[0];
            String token = pair[1] == null ? "" : pair[1].trim();
            if (token.isEmpty()) {
                continue;
            }
            if (token.contains("$wbEncrypted") || token.contains("\"envelope\"")) {
                tips.add(name + " 是客户端 AtRestEncryption 加密信封（不是明文 JWT），无法直接使用");
                continue;
            }
            if (!token.startsWith("eyJ") || token.split("\\.").length != 3) {
                tips.add(name + " 不是 eyJ 开头的三段式 JWT（长度 " + token.length()
                        + "）——被截断、带了引号/空格，或粘错了字段");
                continue;
            }
            String typ = text(WbJwt.claims(token).getString("typ"));
            if ("RT".equals(name) && !typ.isEmpty() && !"Offline".equals(typ)) {
                tips.add("RT 的 typ=" + typ + "（应为 Offline）——很可能把 AT 粘到了 RT 位置，"
                        + "正确顺序是 手机号:AT:RT");
            }
            if ("AT".equals(name) && !typ.isEmpty() && !"Bearer".equals(typ)) {
                tips.add("AT 的 typ=" + typ + "（应为 Bearer）——AT/RT 可能写反了");
            }
        }
        return tips;
    }

    /**
     * 解析环境变量：支持换行或 @ 分隔，每项返回 {手机号, AT, RT}
     */
    public static List<String[]> parseEnvTokens(String raw) {
        List<String[]> items = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return items;
        }
        String normalized = raw.replace("@", "\n");
        for (String line : normalized.split("\\r?\\n")) {
            String value = strip(line);
            if (value.isEmpty()) {
                continue;
            }
            if (value.contains("$wbEncrypted") || value.contains("\"envelope\"")) {
                continue;
            }
            String[] parts = value.split(":", 3);
            if (parts.length == 3) {
                items.add(new String[]{parts[0].trim(), parts[1].trim(), parts[2].trim()});
            } else if (parts.length == 2) {
                String first = parts[0].trim();
                String second = parts[1].trim();
                if (first.startsWith("eyJ")) {
                    items.add(new String[]{WbJwt.user(first), first, second});
                } else {
                    items.add(new String[]{first, "", second});
                }
            } else {
                String kind = WbJwt.kind(value);
                if ("RT".equals(kind)) {
                    items.add(new String[]{"", "", value});
                } else if ("AT".equals(kind) || value.startsWith("eyJ")) {
                    items.add(new String[]{WbJwt.user(value), value, ""});
                }
            }
        }
        return items;
    }

    private JSONObject entry(String refreshToken, String accessToken, String updated) {
        JSONObject value = new JSONObject(true);
        value.put("refresh_token", refreshToken == null ? "" : refreshToken);
        value.put("access_token", accessToken == null ? "" : accessToken);
        if (updated != null) {
            value.put("updated", updated);
        }
        return value;
    }

    private String identity(String user, String at, String rt) {
        for (String token : new String[]{at, rt}) {
            if (token != null && !token.isEmpty()) {
                String sub = WbJwt.uid(token);
                if (!sub.isEmpty()) {
                    return "sub:" + sub;
                }
            }
        }
        for (String token : new String[]{at, rt}) {
            if (token != null && !token.isEmpty()) {
                String name = WbJwt.user(token);
                if (!name.isEmpty()) {
                    return "user:" + name;
                }
            }
        }
        return user == null || user.trim().isEmpty() ? "" : "user:" + user.trim();
    }

    private static long parseTime(String value) {
        if (value == null || value.trim().isEmpty()) {
            return 0L;
        }
        try {
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA);
            Date date = format.parse(value.trim());
            return date.getTime() / 1000L;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static String nowText() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date());
    }

    /**
     * 手机号脱敏：11 位数字保留前 2 后 2，其余原样返回
     */
    public static String maskPhone(String value) {
        String text = value == null ? "" : value.trim();
        if (text.length() == 11 && text.matches("\\d{11}")) {
            return text.substring(0, 2) + "*******" + text.substring(9);
        }
        return text;
    }

    private static String strip(String value) {
        String text = value == null ? "" : value.trim();
        while (text.startsWith("\"") || text.startsWith("'")) {
            text = text.substring(1).trim();
        }
        while (text.endsWith("\"") || text.endsWith("'")) {
            text = text.substring(0, text.length() - 1).trim();
        }
        return text;
    }

    /**
     * 是否跳过自动续期：CI 里没有持久化位置，续期只会把 Secret 里那份 RT 刷废
     */
    private static boolean skipRefresh() {
        String raw = env("WORKBUDDY_SKIP_REFRESH").toLowerCase();
        return "1".equals(raw) || "true".equals(raw) || "yes".equals(raw) || "on".equals(raw);
    }

    public static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) {
            value = System.getProperty(name);
        }
        return value == null ? "" : value.trim();
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * 续期结果
     */
    public static final class RefreshResult {

        public final String accessToken;
        public final String refreshToken;
        public final String error;

        RefreshResult(String accessToken, String refreshToken, String error) {
            this.accessToken = accessToken;
            this.refreshToken = refreshToken;
            this.error = error == null ? "" : error;
        }
    }
}
