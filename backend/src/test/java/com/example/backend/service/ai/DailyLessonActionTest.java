package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「今日养生」那几个按钮（2026-09-26 加；同日课文改成分段念后补了「不听了」）。
 * <p>
 * 钉住三件事：
 * <ol>
 *   <li>工具参数用 {@code enum} 锁死，模型编不出第四个动作 —— 前端认不出的动作等于白说一句；</li>
 *   <li>认不出的动作返回空（照 {@link AppModule#byId} 的规矩），由上层如实说「我没听清」；</li>
 *   <li>这几个动作<b>都不在确认集合里</b>：念一篇课文、换一篇课文、停下不念，
 *       都不改他的数据，再问一句「您确定吗」纯属磨人。</li>
 * </ol>
 */
class DailyLessonActionTest {

    @Test
    void 只有播报换一篇不听了三个动作() {
        assertEquals(3, DailyLessonAction.ids().size());
        assertTrue(DailyLessonAction.ids().contains("speak"));
        assertTrue(DailyLessonAction.ids().contains("refresh"));
        assertTrue(DailyLessonAction.ids().contains("stop"));
    }

    @Test
    void 认不出的动作返回空而不是硬办() {
        assertTrue(DailyLessonAction.byId("speak").isPresent());
        assertFalse(DailyLessonAction.byId("read_aloud").isPresent());
        assertFalse(DailyLessonAction.byId(null).isPresent());
        assertFalse(DailyLessonAction.byId("  ").isPresent());
    }

    @Test
    void 参数用enum锁死且必填() {
        Map<String, Object> parameters = DailyLessonAction.parameters();
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) parameters.get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> action = (Map<String, Object>) props.get("action");
        assertEquals("string", action.get("type"));
        assertEquals(DailyLessonAction.ids(), action.get("enum"));
        assertEquals(java.util.List.of("action"), parameters.get("required"));
    }

    @Test
    void 念课文换课文停下都不用心二次确认() {
        // 它们不改任何数据，问一句「您确定吗」只会让老人多一次开口
        assertFalse(WriteActionPolicy.requiresConfirmation(DailyLessonAction.TOOL_NAME, Map.of("action", "speak")));
        assertFalse(WriteActionPolicy.requiresConfirmation(DailyLessonAction.TOOL_NAME, Map.of("action", "refresh")));
        assertFalse(WriteActionPolicy.requiresConfirmation(DailyLessonAction.TOOL_NAME, Map.of("action", "stop")));
    }

    @Test
    void 命中后念给他的话里带着按钮名() {
        Optional<DailyLessonAction> speak = DailyLessonAction.byId("speak");
        assertTrue(speak.isPresent());
        assertTrue(speak.get().reply().contains("念"));
        assertEquals("播报", speak.get().label());

        // 「不听了」那一声得让他知道真停了 —— 只说"好"他会等下一段，而下一段不会来了
        Optional<DailyLessonAction> stop = DailyLessonAction.byId("stop");
        assertTrue(stop.isPresent());
        assertTrue(stop.get().reply().contains("不念"));
    }
}
