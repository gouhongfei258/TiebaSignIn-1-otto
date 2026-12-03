package top.srcrs.workbuddy;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 北京时间工具。
 *
 * <p>GitHub Actions 的 runner 跑在 UTC，直接用 {@code LocalDate.now()} 会把日期算错一天，
 * 签到补签、任务到期、夜猫子窗口都会跟着错，所以这里统一固定 UTC+8。</p>
 *
 * @author srcrs
 */
public final class WbTime {

    public static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    private WbTime() {
    }

    public static LocalDateTime now() {
        return LocalDateTime.now(BEIJING);
    }

    public static LocalDate today() {
        return LocalDate.now(BEIJING);
    }

    public static int hour() {
        return now().getHour();
    }

    /**
     * 夜猫子活动窗口：23:00 - 次日 08:00（CST）
     */
    public static boolean withinNightWindow() {
        int hour = hour();
        return hour >= 23 || hour < 8;
    }

    public static String timestamp() {
        return now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
    }
}
