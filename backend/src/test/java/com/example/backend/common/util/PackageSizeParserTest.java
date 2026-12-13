package com.example.backend.common.util;

import com.example.backend.common.util.PackageSizeParser.PackageSize;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 「一盒装量」解析单测。
 * <p>
 * 样本取的都是库里真实的规格形态。这个解析结果会<b>念给老人听</b>
 * （「一盒是 9 袋，您买了几盒？」），念错了他就按错的数回答，
 * 而这个数会一路变成「还能吃几天」的判断依据——所以「拿不准」必须是 {@code null}。
 * <p>
 * 两种形态（2026-09-21 补第二种，见 {@code PackageSizeParser} 类说明）：
 * 星号型 {@code 10g*9袋}、整瓶型 {@code 100ml}。前者取星号后那个数，
 * 后者「一整瓶就是装量」。
 */
class PackageSizeParserTest {

    @Test
    void 星号后面的数就是一盒装量() {
        PackageSize size = PackageSizeParser.parse("10g*9袋");

        assertEquals(0, new BigDecimal("9").compareTo(size.count()));
        assertEquals("袋", size.unit());
    }

    @Test
    void 小数剂量不影响装量() {
        PackageSize size = PackageSizeParser.parse("0.5g*24粒");

        assertEquals("24粒", size.describe(), "describe 要能直接念给老人听");
        assertEquals(0, new BigDecimal("24").compareTo(size.count()));
    }

    @Test
    void 整数量写法也认() {
        assertEquals("12片", PackageSizeParser.parse("复方*12片").describe());
        assertEquals("30片", PackageSizeParser.parse("100mg*30片").describe());
    }

    @Test
    void 单位后面的尾巴不会被当成单位() {
        // 「0.25g*20片/盒」——放任匹配会把「片/盒」整段当单位，念出来不成立
        assertEquals("20片", PackageSizeParser.parse("0.25g*20片/盒").describe());
    }

    @Test
    void 一整瓶的规格_按每瓶装量算_不再返回null() {
        // 2026-09-21 改口径（少爷提的「说可以说一盒、又说查不到」）：
        // 原口径是「一整瓶没有可数的件数 → 返回 null」，代价是库里的糖浆/软膏（100ml、30ml、15g）
        // 这一批永远解析不出装量，追问只能问「您一共买了多少毫升」——老人手上只有瓶，答不上来。
        // 现在整瓶型也解析出「一瓶多少」，追问改成「一瓶是100毫升，您买了几瓶？」（他只需答瓶数），
        // 总量再按 瓶数 × 100 换算成毫升（见 AiToolServiceImpl#resolveTotalQuantity）
        PackageSize size = PackageSizeParser.parse("100ml");

        assertEquals("100毫升", size.describe(), "念给老人听的时候不能念出 mL 这种写法");
        assertEquals("瓶", size.containerWord(), "糖浆要问「几瓶」，问「几盒」他答不顺");

        // 冒号后面是「含多少主药」，与装量无关
        assertEquals("100毫升", PackageSizeParser.parse("100ml:2g").describe());
        assertEquals("20克", PackageSizeParser.parse("20g").describe());
        assertEquals("支", PackageSizeParser.parse("20g").containerWord(), "软膏要问「几支」");
    }

    @Test
    void 拿不准的仍然必须空着_绝不猜() {
        // 这一组是真护栏：装量会被念给老人、还会一路变成「还能吃几天」的除数，
        // 猜错的代价是把一盒药判成吃完了 / 把还有半年的药判成过期
        assertNull(PackageSizeParser.parse(null));
        assertNull(PackageSizeParser.parse("   "));
        assertNull(PackageSizeParser.parse("每片重0.7克（薄膜衣片）"), "那是片重，不是一盒装量");
        assertNull(PackageSizeParser.parse("60g+60g"), "两瓶装：一整盒到底是多少得问老人，猜哪个都是编");
    }

    @Test
    void 装量为零不是有效装量() {
        assertNull(PackageSizeParser.parse("10g*0袋"));
    }

    @Test
    void 念出来的数不带多余的零() {
        assertEquals("9袋", PackageSizeParser.parse("10g*9.0袋").describe());
    }
}
