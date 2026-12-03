package top.srcrs.workbuddy;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 本地解析 JWT payload（不验签），只用于取账号身份与有效期。
 *
 * <p>上游脚本用同一份逻辑做三件事：判断 AT/RT 类型（typ=Bearer/Offline）、
 * 取账号 uid（sub）、取昵称/手机号（nickname / preferred_username）。</p>
 *
 * @author srcrs
 */
public final class WbJwt {

    private WbJwt() {
    }

    /**
     * 解出 payload；不是三段式 JWT 或解析失败返回空对象
     */
    public static JSONObject claims(String token) {
        if (token == null) {
            return new JSONObject();
        }
        String value = token.trim();
        String[] segments = value.split("\\.");
        if (segments.length != 3) {
            return new JSONObject();
        }
        try {
            byte[] raw = Base64.getUrlDecoder().decode(pad(segments[1]));
            Object parsed = JSON.parse(new String(raw, StandardCharsets.UTF_8));
            return parsed instanceof JSONObject ? (JSONObject) parsed : new JSONObject();
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * 账号 uid（sub）；取不到返回空串
     */
    public static String uid(String token) {
        return text(claims(token).getString("sub"));
    }

    /**
     * 昵称（nickname）；取不到返回「用户」
     */
    public static String nickname(String token) {
        String value = text(claims(token).getString("nickname"));
        return value.isEmpty() ? "用户" : value;
    }

    /**
     * 手机号（preferred_username）
     */
    public static String user(String token) {
        return text(claims(token).getString("preferred_username"));
    }

    /**
     * 令牌类型：AT（typ=Bearer）/ RT（typ=Offline）/ 空串（未知）
     */
    public static String kind(String token) {
        String typ = text(claims(token).getString("typ"));
        if ("Bearer".equals(typ)) {
            return "AT";
        }
        if ("Offline".equals(typ)) {
            return "RT";
        }
        return "";
    }

    /**
     * 过期时间（秒级时间戳）；取不到返回 0
     */
    public static long exp(String token) {
        Object value = claims(token).get("exp");
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        try {
            return Long.parseLong(text(String.valueOf(value)));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String pad(String segment) {
        int remainder = segment.length() % 4;
        if (remainder == 0) {
            return segment;
        }
        StringBuilder builder = new StringBuilder(segment);
        for (int i = remainder; i < 4; i++) {
            builder.append('=');
        }
        return builder.toString();
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }
}
