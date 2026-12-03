package top.srcrs.workbuddy;

/**
 * 一个 WorkBuddy 账号：备注 + 访问令牌 + 刷新令牌
 *
 * @author srcrs
 */
public final class WbAccount {

    /** 账号备注（手机号或别名），仅用于日志与令牌池键名 */
    public final String note;
    /** 访问令牌（AT） */
    public final String accessToken;
    /** 刷新令牌（RT），可空 */
    public final String refreshToken;

    public WbAccount(String note, String accessToken, String refreshToken) {
        this.note = note == null ? "" : note.trim();
        this.accessToken = accessToken == null ? "" : accessToken.trim();
        this.refreshToken = refreshToken == null ? "" : refreshToken.trim();
    }

    public boolean hasToken() {
        return !accessToken.isEmpty();
    }

    public String uid() {
        return WbJwt.uid(accessToken);
    }

    public String nickname() {
        return WbJwt.nickname(accessToken);
    }

    /**
     * 日志里显示用的账号名：手机号脱敏
     */
    public String display() {
        String name = note;
        if (name.isEmpty()) {
            name = WbJwt.user(accessToken);
        }
        if (name.isEmpty()) {
            String uid = uid();
            name = uid.length() > 8 ? uid.substring(0, 8) + "…" : uid;
        }
        return WbTokenStore.maskPhone(name);
    }

    public WbAccount withTokens(String newAccessToken, String newRefreshToken) {
        return new WbAccount(note, newAccessToken, newRefreshToken);
    }
}
