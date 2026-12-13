package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「老人按下麦克风那一刻屏幕上摆着什么」单测。
 *
 * <p>覆盖两件事：<b>前端 JSON 怎么被读进来</b>（脏字段、半成品一律当没有），
 * 和<b>一句话该指到哪一盒药</b>（先序号、次详情页那一盒，定不下来就交回去）。
 */
class ScreenContextTest {

    // ── 读前端 JSON ─────────────────────────────────────────────────────────

    @Test
    void 请求体里没有context_等于什么也没看着() {
        ScreenContext context = ScreenContext.from(null);

        assertEquals(ScreenContext.EMPTY, context);
        assertFalse(context.hasDrugName());
        assertFalse(context.hasItems());
    }

    @Test
    void 药名前后有空格_去掉再用() {
        ScreenContext context = ScreenContext.from(Map.of("drugName", "  999感冒灵颗粒  "));

        assertEquals("999感冒灵颗粒", context.drugName());
        assertTrue(context.hasDrugName());
    }

    /**
     * 药名是空串时当<b>没有</b>，不要顶上一个空名字。
     * <p>
     * 顶上去的后果是把正常那条追问堵死：本来该问「这药叫什么名字」，
     * 却拿着一个空名字往下走，老人那边只会感觉"它不问了，可也没办成事"。
     */
    @Test
    void 药名是空串_当没有() {
        ScreenContext context = ScreenContext.from(Map.of("drugName", "   "));

        assertFalse(context.hasDrugName());
        assertEquals(Optional.empty(), context.drugNameFor("帮我把这个加入药箱"));
    }

    @Test
    void 到点窗的行_按前端的顺序读进来() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("items", List.of(
                Map.of("kind", "plan", "label", "08:00 阿司匹林肠溶片", "drugNames", List.of("阿司匹林肠溶片")),
                // 前端一行只有一盒药时可能直接给字符串，不该因此丢掉这一行
                Map.of("kind", "alert", "label", "板蓝根颗粒 已经过期", "drugNames", "板蓝根颗粒")));

        ScreenContext context = ScreenContext.from(raw);

        assertTrue(context.hasItems());
        assertEquals(2, context.items().size());
        assertEquals(List.of("板蓝根颗粒"), context.items().get(1).drugNames());
    }

    @Test
    void 没有label的行_跳过不编占位名() {
        List<Object> items = new ArrayList<>();
        items.add(Map.of("kind", "plan", "drugNames", List.of("阿司匹林肠溶片")));
        items.add(Map.of("kind", "plan", "label", "08:00 板蓝根颗粒", "drugNames", List.of("板蓝根颗粒")));
        items.add("这一项根本不是对象");
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("items", items);

        ScreenContext context = ScreenContext.from(raw);

        assertEquals(1, context.items().size());
        assertEquals("08:00 板蓝根颗粒", context.items().get(0).label());
    }

    @Test
    void items不是数组_当没有() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("items", "阿司匹林片");

        assertFalse(ScreenContext.from(raw).hasItems());
    }

    // ── 这句话在指哪一盒 ───────────────────────────────────────────────────

    @Test
    void 详情页那一盒_话里没有药名时用它() {
        ScreenContext context = new ScreenContext(null, "999感冒灵颗粒", List.of());

        assertEquals(Optional.of("999感冒灵颗粒"), context.drugNameFor("帮我把这个加入药箱"));
    }

    @Test
    void 到点窗里报序号_指到那一行那盒药() {
        ScreenContext context = new ScreenContext(null, null, List.of(
                new ScreenContext.ScreenItem("plan", "08:00 阿司匹林肠溶片", List.of("阿司匹林肠溶片")),
                new ScreenContext.ScreenItem("plan", "20:00 板蓝根颗粒", List.of("板蓝根颗粒"))));

        assertEquals(Optional.of("板蓝根颗粒"), context.drugNameFor("药2我扔了"));
    }

    /**
     * 序号指到的那一行并着好几盒药（过期药在窗里合并成一行）→ 不猜。
     * <p>
     * 替他挑一盒就是替他决定扔哪一盒，而这几盒的处理方式可能完全不同。
     */
    @Test
    void 序号指到的那行并了好几盒_不猜() {
        ScreenContext context = new ScreenContext(null, null, List.of(
                new ScreenContext.ScreenItem("alert", "阿司匹林片、板蓝根颗粒 已经过期",
                        List.of("阿司匹林片", "板蓝根颗粒"))));

        assertEquals(Optional.empty(), context.drugNameFor("第一个我扔了"));
    }

    /**
     * 序号指到的是定时提醒那类行（「喝水」「量血压」）→ 不猜。
     * <p>
     * 那一行本来就不是药的事，拿它上面的名字去补药名，等于把「喝水」当成一盒药。
     */
    @Test
    void 序号指到的是非药品行_不猜() {
        ScreenContext context = new ScreenContext(null, null, List.of(
                new ScreenContext.ScreenItem("reminder", "16:00 喝水", List.of())));

        assertEquals(Optional.empty(), context.drugNameFor("第一个我办完了"));
    }

    @Test
    void 序号越界_不猜() {
        ScreenContext context = new ScreenContext(null, null, List.of(
                new ScreenContext.ScreenItem("plan", "08:00 阿司匹林肠溶片", List.of("阿司匹林肠溶片"))));

        assertEquals(Optional.empty(), context.drugNameFor("第三个我扔了"));
    }

    @Test
    void 详情页与到点窗不会同时开着_但真同时给了_序号优先() {
        ScreenContext context = new ScreenContext(null, "999感冒灵颗粒", List.of(
                new ScreenContext.ScreenItem("plan", "08:00 阿司匹林肠溶片", List.of("阿司匹林肠溶片"))));

        // 「第一个」说的是窗里那一行，不是详情页那一盒
        assertEquals(Optional.of("阿司匹林肠溶片"), context.drugNameFor("第一个吃完了"));
    }

    // ── 附给模型的那段只读事实 ──────────────────────────────────────────────

    @Test
    void 没有清单_不往对话里塞空段落() {
        assertEquals("", new ScreenContext(null, "999感冒灵颗粒", List.of()).describeItems());
    }

    @Test
    void 有清单_编号与药名都写清楚() {
        ScreenContext context = new ScreenContext(null, null, List.of(
                new ScreenContext.ScreenItem("plan", "08:00 阿司匹林肠溶片", List.of("阿司匹林肠溶片")),
                new ScreenContext.ScreenItem("reminder", "16:00 喝水", List.of())));

        String described = context.describeItems();

        assertTrue(described.contains("1. 08:00 阿司匹林肠溶片"), "实际: " + described);
        assertTrue(described.contains("[药名：阿司匹林肠溶片]"), "实际: " + described);
        assertTrue(described.contains("2. 16:00 喝水"), "实际: " + described);
        // 「喝水」不是药的事，不给药名，免得模型拿它去查药箱
        assertFalse(described.contains("喝水 [药名"), "实际: " + described);
    }

    // ── 老人此刻在哪一页 ────────────────────────────────────────────────────

    @Test
    void 请求体带tab_能认出老人在哪一页() {
        ScreenContext context = ScreenContext.from(Map.of("tab", "upload"));

        assertTrue(context.hasTab());
        assertEquals("识别药品", context.tabLabel());
    }

    /**
     * 老版本请求不带 tab：<b>当不知道，不要默认成首页</b>。
     * <p>
     * 默认成首页会凭空造出一个事实——老人明明在用药日历上问「这个怎么用」，
     * 模型却以为他在首页，然后认认真真讲解首页。宁可不说是哪一页。
     */
    @Test
    void 没有tab_当不知道_不要默认成首页() {
        ScreenContext context = ScreenContext.from(Map.of("drugName", "999感冒灵颗粒"));

        assertFalse(context.hasTab());
        assertEquals("", context.describeScreen());
    }

    @Test
    void tab认不出_也不瞎猜一个模块() {
        ScreenContext context = ScreenContext.from(Map.of("tab", "medicineBox"));

        assertTrue(context.hasTab());
        // 兜底话术存在（不许念出 null），但不往对话里塞一条假的"他在某页"
        assertFalse(context.tabLabel().isBlank());
        assertEquals("", context.describeScreen());
    }

    @Test
    void 附给模型的完整事实_页面与清单两段都在() {
        ScreenContext context = ScreenContext.from(Map.of(
                "tab", "calendar",
                "items", List.of(Map.of(
                        "kind", "plan",
                        "label", "08:00 阿司匹林肠溶片",
                        "drugNames", List.of("阿司匹林肠溶片")))));

        String described = context.describeScreen();

        assertTrue(described.contains("「用药日历」页面"), "实际: " + described);
        assertTrue(described.contains("1. 08:00 阿司匹林肠溶片"), "实际: " + described);
    }

    @Test
    void 只知道在哪一页_清单那一段就不出现() {
        String described = ScreenContext.from(Map.of("tab", "drugs")).describeScreen();

        assertTrue(described.contains("「药箱管理」页面"), "实际: " + described);
        assertFalse(described.contains("摆着这些"), "没有清单就别塞一段空清单: " + described);
    }
}
