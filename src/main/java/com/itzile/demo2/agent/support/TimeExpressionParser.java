package com.itzile.demo2.agent.support;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自然语言时间 → 具体日期 + 时段的**兜底转换**。
 *
 * <p>★ 为什么必须有这个类：
 * 大模型给出的 {@code time} 参数几乎不可能是规范日期，用户会说"明天上午"、"下周三"。
 * 直接拿去查库必然查不到，然后模型很可能**为了完成任务而编造一个日期** ——
 * 这就是"参数幻觉"的来源。所以转换必须在我们自己的代码里做，做不了就反问用户。
 *
 * <p>★ 设计原则：**宁可反问，不可猜测**。
 * 解析不出来一律返回 {@code null}，由上层返回"请说明具体日期"的话术，
 * 绝不默认成"今天"或"最近的某一天"——那会在用户不知情的情况下替他约错时间。
 */
public final class TimeExpressionParser {

    /** 时段：不限 */
    public static final int PERIOD_ANY = 0;
    public static final int PERIOD_MORNING = 1;
    public static final int PERIOD_AFTERNOON = 2;
    public static final int PERIOD_EVENING = 3;

    /** 号源最多提前放 30 天，超出范围直接判为无效输入 */
    private static final int MAX_AHEAD_DAYS = 30;

    private static final Pattern ISO_DATE = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})");
    private static final Pattern MONTH_DAY = Pattern.compile("(\\d{1,2})月(\\d{1,2})[日号]?");
    private static final Pattern WEEKDAY = Pattern.compile("(?:周|星期|礼拜)([一二三四五六日天])");

    private static final DateTimeFormatter ISO_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private TimeExpressionParser() {
    }

    /**
     * @param raw   模型给的时间表达式
     * @param today 今天（显式传入，便于单测固定日期）
     * @return 解析结果；无法解析或超出允许范围时返回 {@code null}
     */
    public static Parsed parse(String raw, LocalDate today) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim().replaceAll("\\s+", "");
        if (s.isEmpty()) {
            return null;
        }

        int period = parsePeriod(s);
        LocalDate date = parseDate(s, today);
        if (date == null) {
            return null;
        }
        // 边界：不能约过去，也不能约太远（号源还没放出来）
        if (date.isBefore(today) || date.isAfter(today.plusDays(MAX_AHEAD_DAYS))) {
            return null;
        }
        return new Parsed(date, period);
    }

    private static int parsePeriod(String s) {
        if (s.contains("上午") || s.contains("早上") || s.contains("早晨")) {
            return PERIOD_MORNING;
        }
        if (s.contains("下午") || s.contains("中午")) {
            return PERIOD_AFTERNOON;
        }
        if (s.contains("晚上") || s.contains("夜间") || s.contains("傍晚")) {
            return PERIOD_EVENING;
        }
        return PERIOD_ANY;
    }

    private static LocalDate parseDate(String s, LocalDate today) {
        if (s.contains("今天") || s.contains("今日")) {
            return today;
        }
        if (s.contains("明天") || s.contains("明日")) {
            return today.plusDays(1);
        }
        if (s.contains("后天")) {
            return today.plusDays(2);
        }

        Matcher iso = ISO_DATE.matcher(s);
        if (iso.find()) {
            try {
                return LocalDate.of(Integer.parseInt(iso.group(1)),
                        Integer.parseInt(iso.group(2)),
                        Integer.parseInt(iso.group(3)));
            } catch (RuntimeException e) {
                return null;
            }
        }

        Matcher md = MONTH_DAY.matcher(s);
        if (md.find()) {
            try {
                LocalDate d = LocalDate.of(today.getYear(),
                        Integer.parseInt(md.group(1)),
                        Integer.parseInt(md.group(2)));
                // 只写"5月1日"时默认今年；若已过去则视为明年
                return d.isBefore(today) ? d.plusYears(1) : d;
            } catch (RuntimeException e) {
                return null;
            }
        }

        Matcher wk = WEEKDAY.matcher(s);
        if (wk.find()) {
            int target = weekdayValue(wk.group(1).charAt(0));
            if (target == 0) {
                return null;
            }
            LocalDate monday = today.minusDays(today.getDayOfWeek().getValue() - 1L);
            if (s.contains("下周") || s.contains("下星期") || s.contains("下礼拜")) {
                return monday.plusWeeks(1).plusDays(target - 1L);
            }
            if (s.contains("本周") || s.contains("这周") || s.contains("本星期")) {
                return monday.plusDays(target - 1L);
            }
            // 只说"周三"：取最近的那个周三（含今天）
            int delta = (target - today.getDayOfWeek().getValue() + 7) % 7;
            return today.plusDays(delta);
        }
        return null;
    }

    private static int weekdayValue(char c) {
        return switch (c) {
            case '一' -> 1;
            case '二' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '日', '天' -> 7;
            default -> 0;
        };
    }

    /** 时段的中文描述，用于回话 */
    public static String periodText(int period) {
        return switch (period) {
            case PERIOD_MORNING -> "上午";
            case PERIOD_AFTERNOON -> "下午";
            case PERIOD_EVENING -> "夜间";
            default -> "";
        };
    }

    public static DayOfWeek dayOfWeek(LocalDate date) {
        return date.getDayOfWeek();
    }

    public static String format(LocalDate date) {
        return date.format(ISO_FORMATTER);
    }

    /**
     * 解析结果。
     *
     * @param date   具体就诊日期
     * @param period 1 上午 2 下午 3 夜间 0 不限
     */
    public record Parsed(LocalDate date, int period) {
    }
}
