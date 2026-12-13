package com.example.backend.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「我能不能吃」这类问句的判据单测。
 * <p>
 * 这条判据一旦认错，代价是不对称的：
 * <ul>
 *   <li><b>少认</b>（该认的没认）→ 这句仍旧落到模型手里，被当成"念一遍课文"之类的指令
 *       （少爷实测过），而且档案带不进去；</li>
 *   <li><b>多认</b>（不该认的认了）→ 一句本该办事的话被当问题答了，老人要办的事没人办。</li>
 * </ul>
 * 所以两边都要有反例钉住：正例不能少，反例（尤其"帮我加个药"这种请求办事的话）也不能吞。
 */
class ConsumabilityQuestionTest {

    // ── 正例：真在问「我能不能吃/喝/一起用」 ────────────────────────────────

    @Test
    @DisplayName("少爷实测那句：课里说的鸡蛋我能不能吃")
    void 课文里的东西能不能吃() {
        assertTrue(ConsumabilityQuestion.looksLike("今日一课里说的鸡蛋，我能不能吃啊"));
        assertTrue(ConsumabilityQuestion.looksLike("今日养生里说的鸡蛋，我能不能吃"));
    }

    @Test
    void 直接问某种东西能不能吃() {
        assertTrue(ConsumabilityQuestion.looksLike("芒果我能不能吃"));
        assertTrue(ConsumabilityQuestion.looksLike("这个能不能吃"));
        assertTrue(ConsumabilityQuestion.looksLike("降脂药能不能吃"));
    }

    @Test
    void 问能不能喝() {
        assertTrue(ConsumabilityQuestion.looksLike("牛奶我能不能喝"));
        assertTrue(ConsumabilityQuestion.looksLike("这个能不能服用"));
    }

    @Test
    void 问两种药能不能一起吃() {
        assertTrue(ConsumabilityQuestion.looksLike("阿司匹林和阿莫西林能不能一起吃"));
        assertTrue(ConsumabilityQuestion.looksLike("阿司匹林能不能和阿莫西林一起吃"));
        assertTrue(ConsumabilityQuestion.looksLike("这个能不能和降压药一起用"));
    }

    @Test
    void 短问法能吃吗() {
        assertTrue(ConsumabilityQuestion.looksLike("这个能吃吗"));
        assertTrue(ConsumabilityQuestion.looksLike("这个能喝吗"));
        assertTrue(ConsumabilityQuestion.looksLike("阿莫西林可以吃么"));
    }

    @Test
    void 带空格的碎词也认得() {
        assertTrue(ConsumabilityQuestion.looksLike("能不能 吃 这个"));
    }

    // ── 反例：不是问"能不能吃"，别吞掉老人要办的事 ──────────────────────────

    @Test
    @DisplayName("反例·陈述句：我不能吃辣，不是提问")
    void 陈述句不认() {
        assertFalse(ConsumabilityQuestion.looksLike("我不能吃辣"));
        assertFalse(ConsumabilityQuestion.looksLike("这个药我吃了"));
    }

    @Test
    @DisplayName("反例·请求办事：帮我加药 / 开药箱 / 停药，一个字都不能吞")
    void 请求办事不认() {
        assertFalse(ConsumabilityQuestion.looksLike("能不能帮我加个药"));
        assertFalse(ConsumabilityQuestion.looksLike("能不能帮我看看药箱"));
        assertFalse(ConsumabilityQuestion.looksLike("帮我记一下我今天吃了药"));
        assertFalse(ConsumabilityQuestion.looksLike("这个能不能停掉"));
        assertFalse(ConsumabilityQuestion.looksLike("能不能帮我带我去识别药品那页"));
        // 「用」单独出现不算（那是求人帮忙用功能，不是问能不能吃）：
        // 「能不能帮我用一下」后面接功能名，不该被当成"能不能用某药"
        assertFalse(ConsumabilityQuestion.looksLike("能不能帮我用一下这个功能"));
    }

    @Test
    void 跟服药无关的提问不认() {
        assertFalse(ConsumabilityQuestion.looksLike("这个药一天吃几次"));
        assertFalse(ConsumabilityQuestion.looksLike("今天天气怎么样"));
        assertFalse(ConsumabilityQuestion.looksLike(""));
        assertFalse(ConsumabilityQuestion.looksLike(null));
    }

    @Test
    @DisplayName("反例·加药的请求太长：窗口挡住它，不会被当成提问")
    void 窗口外的不认() {
        // 「能不能把阿司匹林加到我的药箱里吃」——中间隔了 12 个字，
        // 远超过 8 字窗口。这类是"请求办事"，绝不能吞。
        assertFalse(ConsumabilityQuestion.looksLike("能不能把阿司匹林加到我的药箱里吃"));
    }
}
