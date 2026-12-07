package dev.user.shop.util;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 统一逻辑时间基准工具类。
 * 多服部署时通过配置固定时区，确保每日限购、分类每日出售限额与每日随机价格在所有子服严格一致，
 * 避免子服系统时区差异导致跨服重置每日限额。
 */
public final class TimeUtil {

    private static volatile ZoneId zoneId = ZoneId.systemDefault();

    private TimeUtil() {}

    /**
     * 配置统一逻辑时区；空字符串或 null 表示使用 JVM 默认时区。
     * @return 解析失败时回退默认时区并返回 false
     */
    public static boolean configureZone(String zoneName) {
        if (zoneName == null || zoneName.isBlank()) {
            zoneId = ZoneId.systemDefault();
            return true;
        }
        try {
            zoneId = ZoneId.of(zoneName.trim());
            return true;
        } catch (Exception e) {
            zoneId = ZoneId.systemDefault();
            return false;
        }
    }

    public static ZoneId getZoneId() {
        return zoneId;
    }

    public static LocalDate today() {
        return LocalDate.now(zoneId);
    }

    public static String todayString() {
        return today().toString();
    }

    public static String daysAgoString(int days) {
        return today().minusDays(days).toString();
    }
}
