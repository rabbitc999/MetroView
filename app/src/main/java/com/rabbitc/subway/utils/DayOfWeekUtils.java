package com.rabbitc.subway.utils;

import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * 星期匹配工具：把规则里的 {@code days} 与当前星期比较。
 *
 * <p>地铁数据里星期有两种历史写法——MetroLang 早期输出用 3 字母小写（{@code "mon"}），
 * 深圳那批数据用英文全名（{@code "Monday"}）。这里统一取前 3 个字母比较，两种写法都能命中。
 * 早期实现直接用 {@code List.contains("Monday")}，对 {@code "mon"} 永远为假，
 * 导致拥挤度、行车间隔规则静默失效（永远按默认值 1.0 / 120 秒计算）。</p>
 */
public final class DayOfWeekUtils {

    /**
     * 创建 DayOfWeekUtils 实例，初始化内部状态。
     */
    private DayOfWeekUtils() {
    }

    /** 今天（按设备日历）的 {@link Calendar#DAY_OF_WEEK} 值。 */
    public static int today() {
        return Calendar.getInstance().get(Calendar.DAY_OF_WEEK);
    }

    /** {@link Calendar#DAY_OF_WEEK} 值转 3 字母小写缩写。 */
    public static String abbr(int calendarDayOfWeek) {
        switch (calendarDayOfWeek) {
            case Calendar.MONDAY: return "mon";
            case Calendar.TUESDAY: return "tue";
            case Calendar.WEDNESDAY: return "wed";
            case Calendar.THURSDAY: return "thu";
            case Calendar.FRIDAY: return "fri";
            case Calendar.SATURDAY: return "sat";
            case Calendar.SUNDAY: return "sun";
            default: return "";
        }
    }

    /**
     * 规则声明的星期是否包含指定日子。{@code days} 为空视为「每天适用」。
     *
     * @param days            规则里的星期列表，元素可为 "mon" / "Monday" / "MON"
     * @param calendarDayOfWeek {@link Calendar#DAY_OF_WEEK} 值
     */
    public static boolean matches(List<String> days, int calendarDayOfWeek) {
        if (days == null || days.isEmpty()) return true;
        String target = abbr(calendarDayOfWeek);
        if (target.isEmpty()) return false;
        for (String day : days) {
            if (day == null) continue;
            String normalized = day.trim().toLowerCase(Locale.ROOT);
            if (normalized.length() >= 3 && normalized.startsWith(target)) return true;
        }
        return false;
    }
}
