package com.example.backend.service.ai;

import com.example.backend.common.util.ChineseNumberParser;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把老人嘴里的「从哪天起」「吃到哪天」翻成一个日期（#49，2026-09-24）。
 *
 * <p><b>为什么需要它：</b>单药疗程那件工具要的是两个真日期（{@code yyyy-MM-dd}），
 * 而老人说出来的全是口语——「明天」「下周三」「9月26号」。
 * 这一层不落地，追问问出来的那两句话就只能扔掉；而**替他编一个日期**是本项目
 * 反复踩过的坑（编出来的日期会真的改变行为：提醒在错的日子响、药箱里的疗程记录是假的）。
 *
 * <p><b>认不出就返回 {@code null}，绝不猜。</b>上层拿到 null 会再问一遍；
 * 问两遍还认不出就当面说清「这事我没办成」——这两条路都比编一个日子强。
 *
 * <p><b>与 {@link com.example.backend.common.util.ExpiryDateParser} 刻意不共用：</b>
 * 那个的出口是<b>月末</b>（「有效期至 2027 年 5 月」含该月最后一天），
 * 而疗程的日子要<b>精确到那一天</b>——「吃到 5 月」按 5 月 31 号算，等于多给老人
 * 二十多天的药。两件事口径相反，共用一个解析器必然有一头是错的。
 * 与 {@link MedicationPlanDraft#planDateChoice} 也不共用：那个只认今天/明天两步，
 * 是因为它排的是"某一天的日历"；疗程是一段区间，必须能接住更多说法。
 */
public final class CourseDateParser {

    private static final String CN_NUM = "[一二两三四五六七八九十]";
    /** 一个 1~3 位的中文/阿拉伯数字（月份、日、天数都用它） */
    private static final String NUM = "(?:\\d{1,4}|" + CN_NUM + "{1,3})";

    /** 周几：一~日/天，也认阿拉伯数字 1~7 */
    private static final String WEEKDAY = "([一二三四五六日天1-7])";

    /**
     * 「下周三」「下个星期一」「下礼拜五」。
     * <p><b>必须排在「周三」前面判</b>：「下周三」里也含「周三」两个字，
     * 先判后者会算成<b>本周</b>的周三——整整差一个星期，而差的那一周正是他要的。
     */
    private static final Pattern NEXT_WEEK = Pattern.compile(
            "下\\s*(?:一|1)?\\s*(?:个)?\\s*(?:周|星期|礼拜)\\s*" + WEEKDAY);

    /** 「周三」「星期三」「礼拜天」——按本周算（已过就顺延到下周，见 {@link #ofWeekday}） */
    private static final Pattern THIS_WEEK = Pattern.compile(
            "(?:周|星期|礼拜)\\s*" + WEEKDAY);

    /**
     * 「三天后」「再过两天」「隔一天」。
     * <p>
     * 两个分支必须都有、且都带各自的限定词：<b>光有「三天」不算</b>——
     * 「吃三天」是疗程长度（归 {@code DrugBoxSlotParser} 的 durationDays），
     * 不是"从哪天起"。少一个限定词就会把这两件事搅在一起。
     */
    private static final Pattern DAYS_LATER = Pattern.compile(
            "(?:(?:过|再过|隔|隔上|等)\\s*(" + NUM + ")\\s*天|(" + NUM + ")\\s*天(?:以|之)?后)");

    /** 「9月26号」「9月26日」「2026年9月26号」 */
    private static final Pattern MONTH_DAY = Pattern.compile(
            "(?:(\\d{4})\\s*年\\s*)?(" + NUM + ")\\s*月\\s*(" + NUM + ")\\s*[号日]");

    /** 「26号」「26日」——只说日，按本月算 */
    private static final Pattern DAY_OF_MONTH = Pattern.compile("(" + NUM + ")\\s*[号日]");

    /**
     * 「月底」「这个月底」「下个月底」「9月底」。
     * <p>
     * <b>为什么单独开一条</b>：下面 ①~⑥ 六条判据全是"数字/周几/相对日"，
     * 而「月底」一个数字都没有 —— 以前它会被 {@code parseDay} 整个漏掉，
     * 表现是老人说了"吃到这个月底"，系统回一句「吃到哪天为止呀？」，
     * 他明明说了止日，却被当成没说（2026-09-26 真机，少爷让认）。
     */
    private static final Pattern MONTH_END = Pattern.compile(
            "(下\\s*(?:个)?\\s*月|(?:(?:这|这个|本)\\s*)?月|(" + NUM + ")\\s*月)\\s*(底|末)");

    private static final Pattern AFTER_TOMORROW = Pattern.compile("(大后天|后天)");
    private static final Pattern TOMORROW = Pattern.compile("(明天|明日|明儿|第二天|转天)");
    private static final Pattern TODAY = Pattern.compile("(今天|今日|今儿|当天|即日)");

    private CourseDateParser() {
    }

    /**
     * 认这一句里的日期。认不出返回 {@code null}。
     *
     * @param today 今天（由调用方按北京时间给；本类不取 now，与项目时区约定一致）
     */
    public static LocalDate parseDay(String utterance, LocalDate today) {
        if (utterance == null || utterance.isBlank() || today == null) {
            return null;
        }
        String text = utterance.trim();

        // ① 「下周三」：最明确的一种周说法，先判，别被「周三」抢走
        Matcher nextWeek = NEXT_WEEK.matcher(text);
        if (nextWeek.find()) {
            return nextWeekWith(nextWeek.group(1), today);
        }

        // ② 今天/明天/后天/大后天：一句话里说了两个时（「今天不用，明天开始」）取后说的那个
        LocalDate relative = lastSpokenDay(text, today);
        if (relative != null) {
            return relative;
        }

        // ⓪ 「月底 / 月末」：它一个数字都没有，下面几条全都认不出来 ⇒ 单独接一条。
        //    ⚠️ **必须排在 ② 之后**：一句话里同时有「明天」和「月底」时
        //    （「明天开始，吃到这个月底」），那个日子词说的是**开始**那天；
        //    月底抢在前面会把起日填成月底（2026-09-26 单测当场抓到）。
        LocalDate monthEnd = endOfMonth(text, today);
        if (monthEnd != null) {
            return monthEnd;
        }

        // ③ 「三天后」「再过两天」
        Matcher later = DAYS_LATER.matcher(text);
        if (later.find()) {
            Integer days = number(later.group(1) != null ? later.group(1) : later.group(2));
            if (days != null && days > 0 && days <= 366) {
                return today.plusDays(days);
            }
        }

        // ④ 「9月26号」「2026年9月26号」
        Matcher monthDay = MONTH_DAY.matcher(text);
        if (monthDay.find()) {
            LocalDate date = ofMonthDay(monthDay.group(1), monthDay.group(2), monthDay.group(3), today);
            if (date != null) {
                return date;
            }
        }

        // ⑤ 只说日：「26号」按本月算
        Matcher dayOnly = DAY_OF_MONTH.matcher(text);
        if (dayOnly.find()) {
            Integer day = number(dayOnly.group(1));
            if (day != null && day >= 1 && day <= 31) {
                return ofDayOfMonth(day, today);
            }
        }

        // ⑥ 光说「周三」：按本周算，已经过了就顺延到下周
        Matcher thisWeek = THIS_WEEK.matcher(text);
        if (thisWeek.find()) {
            return ofWeekday(thisWeek.group(1), today);
        }

        return null;
    }

    /**
     * 「月底 / 月末」→ 那个月的最后一天；认不出返回 {@code null}。
     *
     * <p>「下个月底」顺延一个月；说死了月份（「9月底」）而那天已过 ⇒ 按明年同月算，
     * 与 {@code parseDay} 里其它几条的惯例一致（老人不会拿一个已经过去的日子当止日）。
     */
    private static LocalDate endOfMonth(String text, LocalDate today) {
        Matcher m = MONTH_END.matcher(text);
        if (!m.find()) {
            return null;
        }
        String head = m.group(1) == null ? "" : m.group(1);
        Integer spoken = number(m.group(2));
        int year = today.getYear();
        int month;
        if (spoken != null && spoken >= 1 && spoken <= 12) {
            month = spoken;
        } else if (head.startsWith("下")) {
            month = today.getMonthValue() + 1;
            if (month > 12) {
                month = 1;
                year += 1;
            }
        } else {
            month = today.getMonthValue();
        }
        LocalDate first = LocalDate.of(year, month, 1);
        LocalDate last = first.withDayOfMonth(first.lengthOfMonth());
        if (last.isBefore(today)) {
            last = last.plusYears(1);
        }
        return last;
    }

    /**
     * 认「吃到哪天」这一句里的日期。认不出返回 {@code null}。
     *
     * <p><b>为什么不直接调 {@link #parseDay}（踩过）</b>：老人一口气说全时是
     * 「<b>从明天</b>起吃两周」——这句里的日期词说的是<b>开始那天</b>，
     * 而 {@code parseDay} 照样能把「明天」解析出来。拿它当止日，疗程就变成
     * 「明天开始、明天结束」：日历上只铺一天，而老人说的是一整个疗程。
     *
     * <p>两条判据，顺序有意义：
     * <ol>
     *   <li><b>句子里有「吃到 / 排到 / 直到」这类标记</b> → 认它<b>后面</b>那截里的日期。
     *       这是最可靠的一条，也接住了「从明天吃到下周三」这种两段都有的句子；</li>
     *   <li><b>没有标记时</b>：句子里若还明说了「从……」（起日），那剩下的日期说法就不是止日，
     *       交给下面的时长那条路（「吃两周」）去算。
     *       落单的一个日期（「9月30号」）才当止日——那正是他回答「吃到哪天」时的说法。</li>
     * </ol>
     */
    public static LocalDate parseEndDay(String utterance, LocalDate today) {
        if (utterance == null || utterance.isBlank() || today == null) {
            return null;
        }
        String text = utterance.trim();
        Matcher marker = END_MARKER.matcher(text);
        if (marker.find()) {
            LocalDate after = parseDay(text.substring(marker.end()), today);
            if (after != null) {
                return after;
            }
        }
        if (START_MARKER.matcher(text).find()) {
            // 这句在说"从哪天起"，剩下的日期说法不是止日（见上）
            return null;
        }
        return parseDay(text, today);
    }

    /** 「吃到 / 排到 / 直到」这类把话说向结束日的标记 */
    private static final Pattern END_MARKER = Pattern.compile("(吃到|吃满|排到|排满|直到|到)");

    /**
     * 这句里的日期说法是<b>明确指向结束日</b>的吗 —— 即命中「吃到 / 排到 / 直到 / 到」这类标记。
     * <p>
     * <b>为什么非要单独问一句</b>：{@link #parseEndDay} 对「吃到下周三」和「明天」都会返回一个日子，
     * 但前者说的是<b>结束</b>、后者说的多半是<b>开始</b>。要分开这两种，只能回头看标记在不在——
     * 在<b>只有一句话、没有上下文</b>的时候，那是唯一的依据。
     * <p>
     * 用途见 {@code DrugCourseDraft#applyEnd}：起止日合成那一问上，只有命中标记（或说了
     * {@link #saysJustThatDay}）才认它为止日，否则那个日子词是在答"开始那天"。
     */
    public static boolean saysEndDay(String utterance) {
        return utterance != null && END_MARKER.matcher(utterance.trim()).find();
    }

    /** 「就 / 只 / 光 / 仅」这类把话收窄的限定词 */
    private static final Pattern ONLY_WORD = Pattern.compile("(就|只|光|仅)");

    /** 「从…到…」这类划出一段范围的词 */
    private static final Pattern RANGE_WORD = Pattern.compile("(从|到|开始|起算)");

    /**
     * 他这句说的是不是「就只有那一天」（「就明天」「只明天」）。
     * <p>
     * <b>判据是两条一起看</b>：有「就 / 只 / 光 / 仅」这类把话收窄的词，<b>并且</b>没有
     * 「从 / 到 / 开始」这类划出一段范围的词。
     * <p>
     * <b>为什么非要加后半条</b>：光看限定词会被「<b>就</b>从明天开始」骗到 —— 那句里的「就」
     * 是语气词（"那就从明天起吧"），说的是从明天开始吃，不是"只吃明天"。范围词一在场，
     * 就说明他在描述一段区间，一律不算"只有那一天"。
     */
    public static boolean saysJustThatDay(String utterance) {
        if (utterance == null || utterance.isBlank()) {
            return false;
        }
        String text = utterance.trim();
        return ONLY_WORD.matcher(text).find() && !RANGE_WORD.matcher(text).find();
    }

    /** 「从……」这类把话说向起始日的标记 */
    private static final Pattern START_MARKER = Pattern.compile("(从|开始|起算)");

    /**
     * 这句是不是「一直吃、没有结束的日子」。
     * <p>
     * 委托 {@link ReminderTimeResolver#saysLongTerm}：同一条说法在三个地方要用
     * （疗程草稿、提醒草稿、药箱），判据只该有一份。
     */
    public static boolean saysForever(String text) {
        return ReminderTimeResolver.saysLongTerm(text);
    }

    /**
     * 念给老人听的日子：<b>具体几月几号 + 相对说法</b>（「9月25号，就是明天」）。
     * <p>
     * 为什么要两个都说：他听「9月25号」不一定对得上今天是几号，
     * 只听「明天」又不知道系统记的是哪一天。两个一起说，他记得住也核得准。
     */
    public static String spoken(LocalDate date, LocalDate today) {
        if (date == null) {
            return "";
        }
        String stem = date.getMonthValue() + "月" + date.getDayOfMonth() + "号";
        if (today == null) {
            return stem;
        }
        // ⚠️ 跨年必须把年份念出来（2026-10-26 加，少爷拍板）。
        // 原来说法只有「10月8号」四个字：老人在 10 月 26 日听到「排到10月8号」，
        // 心里想的是今年、其实排的是**明年**，整整差一年 —— 而他听不出任何异样。
        // 差的只是「明年」两个字，却是"他能不能自己发现填错了"的唯一机会。
        if (date.getYear() != today.getYear()) {
            stem = yearWord(date.getYear(), today.getYear()) + stem;
        }
        long diff = date.toEpochDay() - today.toEpochDay();
        String relative = switch ((int) diff) {
            case 0 -> "就是今天";
            case 1 -> "就是明天";
            case 2 -> "就是后天";
            default -> "";
        };
        return relative.isEmpty() ? stem : stem + "，" + relative;
    }

    /** 跨年时怎么说那一年：只说「明年 / 去年」，再远才报年份（「2029年」）。 */
    private static String yearWord(int year, int todayYear) {
        if (year == todayYear + 1) {
            return "明年";
        }
        if (year == todayYear - 1) {
            return "去年";
        }
        return year + "年";
    }

    // ── 各说法的换算 ──────────────────────────────────────────────────────────

    /** 今天/明天/后天/大后天里<b>最后出现</b>的那个 */
    private static LocalDate lastSpokenDay(String text, LocalDate today) {
        int best = -1;
        int days = 0;
        Matcher m = TODAY.matcher(text);
        if (m.find()) {
            best = m.start();
            days = 0;
        }
        m = TOMORROW.matcher(text);
        if (m.find() && m.start() > best) {
            best = m.start();
            days = 1;
        }
        m = AFTER_TOMORROW.matcher(text);
        if (m.find() && m.start() > best) {
            best = m.start();
            days = "大后天".equals(m.group(1)) ? 3 : 2;
        }
        return best < 0 ? null : today.plusDays(days);
    }

    /** 「下周三」→ 下一个自然周的周三（本周日之后那一周） */
    private static LocalDate nextWeekWith(String weekday, LocalDate today) {
        DayOfWeek target = dayOfWeek(weekday);
        if (target == null) {
            return null;
        }
        LocalDate nextMonday = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        return nextMonday.with(TemporalAdjusters.nextOrSame(target));
    }

    /**
     * 光说「周三」→ 本周内还没到的那一天；今天已经过了就顺延到下周。
     * <p>
     * 为什么顺延而不是拒绝：老人说「周三开始」，而今天已经周四时，
     * 他指的一定是下周三（人不会让一个疗程从昨天开始）。顺延了也不怕猜错——
     * 回念时会把具体日期念给他核对，听出不对他会说不是。
     * <p>
     * {@code nextOrSame} 本身就是这个语义：今天正是周三时给今天，否则给下一个周三。
     */
    private static LocalDate ofWeekday(String weekday, LocalDate today) {
        DayOfWeek target = dayOfWeek(weekday);
        return target == null ? null : today.with(TemporalAdjusters.nextOrSame(target));
    }

    /** 「9月26号」：今年；没写日就是该月 1 号（老人只说月份时，疗程从月初起算） */
    private static LocalDate ofMonthDay(String yearRaw, String monthRaw, String dayRaw, LocalDate today) {
        Integer month = number(monthRaw);
        Integer day = number(dayRaw);
        if (month == null || month < 1 || month > 12 || day == null || day < 1 || day > 31) {
            return null;
        }
        int year = yearRaw == null ? today.getYear() : Integer.parseInt(yearRaw);
        LocalDate date = safeDate(year, month, day);
        if (date == null) {
            return null;
        }
        // 老人没写年份、而这一天今年已经过去了（「从9月1号开始」而今天9月24号）→ 指明年
        if (yearRaw == null && date.isBefore(today)) {
            LocalDate nextYear = safeDate(year + 1, month, day);
            return nextYear == null ? date : nextYear;
        }
        return date;
    }

    /** 「26号」：本月的 26 号；本月已经过了就取下个月 */
    private static LocalDate ofDayOfMonth(int day, LocalDate today) {
        LocalDate date = safeDate(today.getYear(), today.getMonthValue(), day);
        if (date != null && !date.isBefore(today)) {
            return date;
        }
        LocalDate nextMonth = today.plusMonths(1).withDayOfMonth(1);
        return safeDate(nextMonth.getYear(), nextMonth.getMonthValue(), day);
    }

    /** 日期不合法（「2月30号」）时返回 null，不抛异常——老人嘴里什么都可能有 */
    private static LocalDate safeDate(int year, int month, int day) {
        if (year < 2000 || year > 2100) {
            return null;
        }
        try {
            return LocalDate.of(year, month, day);
        } catch (Exception e) {
            return null;
        }
    }

    private static DayOfWeek dayOfWeek(String raw) {
        return switch (raw) {
            case "一", "1" -> DayOfWeek.MONDAY;
            case "二", "2" -> DayOfWeek.TUESDAY;
            case "三", "3" -> DayOfWeek.WEDNESDAY;
            case "四", "4" -> DayOfWeek.THURSDAY;
            case "五", "5" -> DayOfWeek.FRIDAY;
            case "六", "6" -> DayOfWeek.SATURDAY;
            case "日", "天", "7" -> DayOfWeek.SUNDAY;
            default -> null;
        };
    }

    /**
     * 读一个数。中文数字统一走 {@link ChineseNumberParser}——
     * 本项目的约定（「两」在字符串里不是一个「2」，用 indexOf 数会漏，踩过八次）。
     */
    private static Integer number(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.chars().allMatch(Character::isDigit)) {
            int value = Integer.parseInt(trimmed);
            return value <= 3660 ? value : null;
        }
        return ChineseNumberParser.parse(trimmed);
    }
}
