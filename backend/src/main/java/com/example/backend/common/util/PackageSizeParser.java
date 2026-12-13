package com.example.backend.common.util;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从药品「规格」里抽出一盒装量（{@code "10g*9袋"} → 9 袋、{@code "0.5g*24粒"} → 24 粒）。
 * <p>
 * <b>为什么需要它：</b>加药箱现在只必填「药名 + 总量」，而老人往往答不出总量
 * （他买的是「一盒」，盒子早拆了，数不出几袋）。但「一盒多少」这件事
 * <b>药品库的规格字段里本来就写着</b>——不用去问老人，也不用联网查药网。
 * 有了它，问法可以从「您买了多少袋呀」（老人要数）变成
 * 「一盒是 9 袋，您买了几盒？」（老人只需答盒数）。
 * <p>
 * <b>拿不到就返回 {@code null}，绝不猜。</b>
 * <p>
 * <b>两种规格形态（2026-09-21 补第二种）：</b>
 * <ol>
 *   <li><b>星号型</b>{@code <剂量>*<数量><单位>}（{@code 10g*9袋} / {@code 0.5g*24粒}）——
 *       星号后面那个数就是一盒多少，直接取。</li>
 *   <li><b>整瓶型</b>整串就是 {@code <数量><容量单位>}（{@code 100ml} / {@code 300ml} /
 *       {@code 20g} / {@code 5ml:15mg}）——这类是<b>液体与软膏</b>，一整瓶/一整支本身就是装量，
 *       那个数就是装量。冒号后面是「含多少主药」，与装量无关，忽略。</li>
 * </ol>
 * <p>
 * <b>为什么必须补第二种（少爷 2026-09-21 提的「说可以说一盒、又说查不到」）：</b>
 * 只认星号时，库里 96 条药有 <b>20 条</b>永远解析不出装量，而它们几乎全是液体/外用制剂
 * （{@code 100ml} / {@code 30ml} / {@code 15g} …）——这类恰恰是「一整瓶就是装量」、
 * 本来就换算得出来的。于是「一盒多少」这件事对五分之一 的药永远答不出来，
 * 而提问那边还在拿「比如『一盒』」举例，变成了先承诺、后办不到。
 */
public final class PackageSizeParser {

    /**
     * 一盒（或一整瓶/一整支）装量。
     *
     * @param count 装量（如 9）
     * @param unit  单位（如「袋」）——它同时就是该用的量词，「9 袋」比「9 件」像人话
     */
    public record PackageSize(BigDecimal count, String unit) {

        /** 「9 袋」这种能直接念给老人听的写法（去掉 {@code 9.00} 这种多余的小数零） */
        public String describe() {
            return count.stripTrailingZeros().toPlainString() + unit;
        }

        /**
         * 问「一共买了多少」时该用的容器量词。
         * <p>
         * 为什么不能一律说「盒」：对 {@code 100ml} 的糖浆问「您买了几盒」还勉强，
         * 对一整支的软膏（{@code 20g}）问「几盒」就别扭了——老人手上拿着的是<b>一支</b>，
         * 照他的东西问，他才答得顺。
         * <p>
         * 判据只看单位：容量类（毫升/升）是瓶，重量类（克）是支，可数的件数（片/粒/袋…）才是盒。
         */
        public String containerWord() {
            return switch (unit) {
                case "毫升", "升" -> "瓶";
                case "克" -> "支";
                default -> "盒";
            };
        }
    }

    /**
     * 每毫升/每克…这类可用于「一整瓶就是装量」判定的容量单位。
     * <p>
     * <b>刻意不含 {@code mg} / 毫克</b>：规格整串只写 {@code 0.25mg} 时，
     * 那个数是<b>一片药的剂量</b>（如地高辛片），不是一整盒有多少——
     * 当成装量会把「一盒 = 0.25」算进库存，直接毁掉「还能吃几天」。
     * <p>
     * <b>也不含「片/粒/袋」</b>：那几个只在星号型里出现（{@code 0.5g*24粒}）；
     * 整串只写 {@code 24} 而没有单位根本不是规格。
     */
    private static final String CONTAINER_UNIT = "(ml|毫升|g|克|L|升|mL|ML)";

    /**
     * 星号 + 数量 + 单位。
     * <p>
     * 单位走<b>白名单</b>而不是「任意非数字字符」：规格串里可能跟着别的后缀
     * （{@code "0.25g*20片/盒"}），放任匹配会把「片/盒」整段当成单位，念出来不成立。
     * 白名单里也不含「次/顿」——那是频率不是装量。
     */
    private static final Pattern PACKAGE = Pattern.compile(
            "[*×]\\s*(\\d+(?:\\.\\d+)?)\\s*"
                    + "(片|粒|袋|支|颗|丸|滴|喷|勺|包|瓶|盒|板|贴|条|块|枚|毫升|ml)");

    /**
     * 整瓶型：整串就是「数量 + 容量单位」，后面可跟 {@code :<含量>}。
     * <p>
     * <b>必须整串匹配（{@link Matcher#matches()}）而不是找子串</b>，这是这一条最关键的判据：
     * <ul>
     *   <li>{@code "每片重0.7克（薄膜衣片）"} —— 那是<b>片重</b>不是装量。
     *       整串匹配时它对不上（前面有「每片重」、后面有括号），自然落空；</li>
     *   <li>{@code "60g+60g"}（云南白药气雾剂，两瓶装）—— 整串对不上，也是落空。
     *       刻意不取第一个 60：一整盒到底是 60 还是 120 得问老人才知道，猜哪个都是编；</li>
     *   <li>{@code "100ml:2g"} —— 冒号后是「含 2g 主药」，装量仍是 100ml。</li>
     * </ul>
     */
    private static final Pattern CONTAINER = Pattern.compile(
            "\\s*(\\d+(?:\\.\\d+)?)\\s*" + CONTAINER_UNIT + "\\s*(?::.*)?");

    private PackageSizeParser() {
    }

    /**
     * 解析一盒装量。
     *
     * @return 解析不出返回 {@code null}（不是 0，也不是 1）
     */
    public static PackageSize parse(String specification) {
        if (specification == null || specification.isBlank()) {
            return null;
        }

        // ① 星号型优先：它是片剂/颗粒剂最常见的写法，且星号本身就是「一盒多少」的分隔符，
        //    判据比整瓶型强（整瓶型是「整串就是一个容量」的推断）。
        Matcher packed = PACKAGE.matcher(specification);
        if (packed.find()) {
            BigDecimal count = new BigDecimal(packed.group(1));
            // 「*0袋」不是有效装量
            return count.signum() > 0 ? new PackageSize(count, packed.group(2)) : null;
        }

        // ② 整瓶型
        Matcher container = CONTAINER.matcher(specification);
        if (container.matches()) {
            BigDecimal count = new BigDecimal(container.group(1));
            if (count.signum() <= 0) {
                return null;
            }
            return new PackageSize(count, normalizeUnit(container.group(2)));
        }

        return null;
    }

    /**
     * 把拉丁写法归一成念得出来的中文单位。
     * <p>
     * 为什么必须归一：这个单位会被<b>念给老人听</b>（「一瓶是 100mL」里那个 mL 一念就破功），
     * 也会随总量一起进备注。而规格串里 {@code ml} 远比「毫升」常见，不归一等于每次都在念英文。
     */
    private static String normalizeUnit(String raw) {
        return switch (raw) {
            case "ml", "mL", "ML" -> "毫升";
            case "g" -> "克";
            case "L" -> "升";
            default -> raw;
        };
    }
}
