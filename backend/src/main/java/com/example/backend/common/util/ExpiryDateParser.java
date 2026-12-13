package com.example.backend.common.util;

import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把老人嘴里的「有效期到什么时候」翻成一个日期。
 * <p>
 * <b>为什么需要它：</b>2026-09-21 起「有效期」进了加药箱的追问清单（少爷要求
 * 「凡是要填的字段都得主动问，答不出也要问」）。老人答出来的是口语——「明年三月」
 * 「2027年5月」「还有半年」——而 {@code user_medicine_box.expiry_date} 要的是
 * {@code yyyy-MM-dd}。这一步不落地，问出来的那句话就只能扔掉。
 * <p>
 * <b>三条刻意定下的口径：</b>
 * <ol>
 *   <li><b>只到月，且取月末。</b>老人说得出的是「哪年哪月」（没人会说"5月18号"）。
 *       药品说明书的「有效期至 2027 年 05 月」在语义上含该月最后一天，
 *       所以 {@code 2027年5月} → {@code 2027-05-31}。取月初会把还能吃半个月的药
 *       提前判成过期，反而误导他扔掉；取月末与包装上的写法一致。</li>
 *   <li><b>只说月份时按"今年"算，不自动滚到明年。</b>老人已经知道药过期了才来加它，
 *       这时他嘴里的「5月」就是<b>已经过去的那个 5 月</b>。若自动滚成明年 5 月，
 *       一盒过期药就被记成了大半年后才过期的药——那是把危险藏起来。
 *       所以「5月」永远指今年的 5 月，哪怕它已经过去。</li>
 *   <li><b>听不懂就返回 {@code null}，绝不猜。</b>本类只认得出下面那几种写法；
 *       认不出时那一栏就空着（空着只是没有临期提醒），绝不补一个"大概"——
 *       编出来的有效期会真的改变行为（每日排计划时会把过期药排除出去）。</li>
 *   <li><b>相对说法按他说的方向走。</b>「下个月」就是下个月月末（不是本月），
 *       与第 2 条的「裸月份按今年算」不冲突：那句是他没给方向，这句是他给了方向。</li>
 * </ol>
 */
public final class ExpiryDateParser {

    /** 年份：只认 20xx，避免把「一天两次」里的数字或「20230」这类噪声当年份 */
    private static final Pattern YEAR = Pattern.compile("(20\\d{2})\\s*[-/年.]\\s*(\\d{1,2})?\\s*月?");

    /**
     * 中文数字的字符集，{@code 两} <b>必须在里面</b>。
     * <p>
     * 这是本项目踩过八次的老坑（见 {@link ChineseNumberParser} 的说明）：
     * 「两」在字符串里是另一个字，不在「一二三四五…」这条线上。
     * 漏了它，「还有两个月」就会整个解析不出来（老人说出这个词的概率比「二」还高），
     * 而返回 null 的表现是有效期一栏空着——他不会知道为什么。
     */
    private static final String CN_DIGIT = "[一二两三四五六七八九十]";

    /** 相对年：「今年/明年/后年/大后年」，后面可跟月份 */
    private static final Pattern RELATIVE_YEAR = Pattern.compile(
            "(今年|明年|后年|大后年)\\s*(\\d{1,2}|" + CN_DIGIT + "{1,3})?\\s*月?");

    /**
     * 「还有/再过/剩下 N 个月」——老人说不出年月时最可能说的一句。
     * <p>
     * <b>前缀是必须的，不能省。</b>省掉之后它会把「5月」也吃进来（当成"从现在起 5 个月"），
     * 而「5月」是<b>今年的 5 月</b>，两者差了半年——正好是过期与没过期的分界。
     * 所以要么带「还有/再过/剩下/不到」，要么带「个」字，二者必居其一。
     */
    private static final Pattern MONTHS_LATER = Pattern.compile(
            "(?:还有|再过|剩下|不到)\\s*(\\d{1,3}|" + CN_DIGIT + "{1,3})\\s*(?:个)?月");

    /** 「还有半年」——中文里半年的说法太常用，不能指望数字解析器认「半」。
     *  同样必须带前缀：「吃半年」是疗程不是有效期（见下面 MONTHS_LATER 的说明）。 */
    private static final Pattern HALF_YEAR = Pattern.compile("(?:还有|再过|剩下|不到)\\s*半\\s*年");

    /** 「还有 N 年」「还剩 N 年」 */
    private static final Pattern YEARS_LATER = Pattern.compile(
            "(?:还有|再过|剩下|不到)\\s*(\\d{1,3}|" + CN_DIGIT + "{1,3})\\s*年(?!\\s*\\d)");

    /** 「年底」「年尾」这类口语锚点 */
    private static final Pattern YEAR_END = Pattern.compile("年底|年末|年终|年尾");
    private static final Pattern MONTH_END = Pattern.compile("月底|月末");

    /**
     * 「下个月」「下一个月」「下月」——老人说个大概时最常用的一句。
     * <p>
     * <b>必须排在「月底」前面判</b>：「下个月底」里也含「月底」两个字，
     * 先判月底会算成<b>本月</b>的月末，整整差一个月——而差的那一个月正是他关心的。
     * <p>
     * 为什么要专门加它（2026-09-22，少爷 #2 回归实测）：老人说「有效期改到下个月」时，
     * 规则层接走了这句话、却从这句里抽不出任何要改的值，于是退化成反问「您要改哪一项」——
     * 他刚说过的「有效期」白说了。原本这条靠模型自己算日期糊过去，
     * 那既不可靠（模型不会算日期是本项目的老问题），也不该由它承担。
     */
    private static final Pattern NEXT_MONTH = Pattern.compile("下\\s*(?:一)?\\s*个?\\s*月");

    /** 裸月份：必须带「月」字，否则「三片」也会被当成三月 */
    private static final Pattern BARE_MONTH =
            Pattern.compile("(\\d{1,2}|" + CN_DIGIT + "{1,3})\\s*月");

    /** 月份上限校验用；超过 12 的一律不认（「13月」是听错了） */
    private static final int MAX_MONTH = 12;

    private ExpiryDateParser() {
    }

    /**
     * 解析有效期。
     *
     * @param utterance 老人这一句原话（只要里面含日期表达即可，不要求是纯日期）
     * @param today     今天（由调用方按北京时间给，别在这里取 now——见本类说明与项目时区约定）
     * @return 截止到该月末的日期；认不出返回 {@code null}
     */
    public static LocalDate parse(String utterance, LocalDate today) {
        if (utterance == null || utterance.isBlank() || today == null) {
            return null;
        }
        String text = utterance.trim();

        // ① 「2027年5月」「2027-05」：最明确，先认它
        Matcher year = YEAR.matcher(text);
        if (year.find()) {
            int y = Integer.parseInt(year.group(1));
            Integer m = smallNumber(year.group(2));
            return endOf(y, m);
        }

        // ② 「明年三月」：相对年，可带月
        Matcher relative = RELATIVE_YEAR.matcher(text);
        if (relative.find()) {
            int y = switch (relative.group(1)) {
                case "明年" -> today.getYear() + 1;
                case "后年" -> today.getYear() + 2;
                case "大后年" -> today.getYear() + 3;
                default -> today.getYear();
            };
            Integer m = smallNumber(relative.group(2));
            // 「明年」后面那个数字可能是「明年1月」的月份，也可能是「明年一年」的闲字；
            // 只有落在 1-12 才当月份，否则按「只有年份」处理
            return endOf(y, m);
        }

        // ③ 「下个月」——先于「年底/月底」判，否则「下个月底」会被当成本月的月底
        if (NEXT_MONTH.matcher(text).find()) {
            return today.plusMonths(1).with(TemporalAdjusters.lastDayOfMonth());
        }

        // ④ 「年底」/「月底」
        if (YEAR_END.matcher(text).find()) {
            return endOf(today.getYear(), null);
        }
        if (MONTH_END.matcher(text).find()) {
            return today.with(TemporalAdjusters.lastDayOfMonth());
        }

        // ⑤ 「还有半年」
        if (HALF_YEAR.matcher(text).find()) {
            return today.plusMonths(6).with(TemporalAdjusters.lastDayOfMonth());
        }

        // ⑥ 「还有三个月」「再过2个月」——先说月，避免被下面「N 年」那个模式抢走
        Matcher months = MONTHS_LATER.matcher(text);
        if (months.find()) {
            Integer n = smallNumber(months.group(1));
            if (n != null && n > 0 && n <= 120) {
                return today.plusMonths(n).with(TemporalAdjusters.lastDayOfMonth());
            }
        }

        // ⑦ 「还有一年」「两年（有前缀时）」
        Matcher years = YEARS_LATER.matcher(text);
        if (years.find()) {
            Integer n = smallNumber(years.group(1));
            if (n != null && n > 0 && n <= 20) {
                return today.plusYears(n).with(TemporalAdjusters.lastDayOfMonth());
            }
        }

        // ⑧ 只说月份：「5月」→ 今年的 5 月末（哪怕已经过去，见类说明第 2 条）
        //
        // 为什么放在最后：它最容易误伤——「一天两次」「三片」里也有数字加量词，
        // 所以只在前面几条更明确的写法都没命中时才用它，且必须带「月」字、月份必须合法。
        Matcher bare = BARE_MONTH.matcher(text);
        if (bare.find()) {
            Integer m = smallNumber(bare.group(1));
            if (m != null && m >= 1 && m <= MAX_MONTH) {
                return endOf(today.getYear(), m);
            }
        }

        return null;
    }

    /** 年 + 可选月的月末；月为空或越界时按「这一年年底」处理 */
    private static LocalDate endOf(int year, Integer month) {
        if (year < 2000 || year > 2100) {
            return null;
        }
        if (month == null || month < 1 || month > MAX_MONTH) {
            return LocalDate.of(year, MAX_MONTH, 1).with(TemporalAdjusters.lastDayOfMonth());
        }
        return LocalDate.of(year, month, 1).with(TemporalAdjusters.lastDayOfMonth());
    }

    /**
     * 把一位/两位/中文数字读成整数；读不出或超出合理范围返回 {@code null}。
     * <p>
     * 上限刻意收在 99：「明年365月」这种明显是听错，认了就是替老人编一个日期。
     */
    private static Integer smallNumber(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.chars().allMatch(Character::isDigit)) {
            int value = Integer.parseInt(trimmed);
            return value <= 99 ? value : null;
        }
        // 中文数字统一交给 ChineseNumberParser：本项目的约定（「两」不能用 indexOf 数）
        Integer parsed = ChineseNumberParser.parse(trimmed);
        return parsed != null && parsed <= 99 ? parsed : null;
    }
}
