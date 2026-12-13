package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 老人端功能页面白名单单测。
 * <p>
 * 这是「AI 能把老人带到哪一页」的唯一真源，出错的样子很具体：
 * <b>跳到一个前端不认识的 id，老人看到的就是一片白屏</b>——而他正是不认字、
 * 只能靠听的那位用户，白屏对他没有任何自救手段。所以这里钉死两件事：
 * <ol>
 *   <li>id 必须和前端 {@code App.js} 的 {@code activeTab} 逐字一致；</li>
 *   <li>每个模块「讲得出用途」且「指路话术与高亮目标配套」，不许只有一个。</li>
 * </ol>
 */
class AppModuleTest {

    /**
     * 前端能渲染的那几个页签，抄自 {@code App.js} 的 {@code nav-tabs} 与
     * {@code activeTab === '...'} 那一串判断。
     * <p>
     * <b>改了 {@code App.js} 的页签就要同步改这里。</b>之所以抄一份死名单而不是
     * 让测试去读前端文件：后端单测跑在容器里、拿不到前端源码；而这正是要防的——
     * 两边各改各的，谁也不知道什么时候岔开了。
     */
    private static final List<String> FRONTEND_TABS = List.of(
            "home", "upload", "explanation", "conflict", "calendar", "health", "drugs", "emergency");

    @Test
    void 每个模块的id_必须和前端页签一字不差() {
        assertEquals(FRONTEND_TABS, AppModule.ids(),
                "模块 id 与前端 activeTab 对不上了。改了一边就必须改另一边，"
                        + "否则老人会被带到一个前端认不出的页面——白屏。");
    }

    @Test
    void 不可识别的模块id_返回空而不是退回某个默认页() {
        assertTrue(AppModule.byId("medicineBox").isEmpty());
        assertTrue(AppModule.byId("upload ").isPresent(), "首尾空格要去掉再用");
        assertTrue(AppModule.byId(null).isEmpty());
        assertTrue(AppModule.byId("").isEmpty());
        assertTrue(AppModule.byId("   ").isEmpty());
    }

    /**
     * 白名单里不能混进「识别结果」页。
     * <p>
     * 那个页面要先把照片传上去、识别出结果才有内容，直接跳过去是空的。
     * 它只能由「识别药品」页自然走过去，不能当入口。
     */
    @Test
    void 白名单里不含识别结果页() {
        assertTrue(AppModule.byId("recognition").isEmpty(),
                "识别结果页要带着识别结果才进得去，不能当跳转入口");
    }

    @Test
    void 确认话术_先把用途讲了再问要不要过去() {
        String question = AppModule.confirmQuestion("drugs");

        assertTrue(question.contains(AppModule.byId("drugs").orElseThrow().purpose()),
                "用途必须出现在问句里：老人答「不用了」时，他至少要知道这页是干什么的");
        assertTrue(question.contains("要我带您过去"));
    }

    @Test
    void 确认话术_模块认不出时_给一句人话而不是null() {
        String question = AppModule.confirmQuestion("medicineBox");

        assertFalse(question.contains("null"), "念出「null」老人只会以为系统坏了");
        assertFalse(question.isBlank());
    }

    /**
     * 有高亮目标就必须有对应的念法，反之也一样——两者不能只有一个。
     * <p>
     * 只有高亮没话术：他看不见那圈光就不知道按哪儿（语音正是他的主要通道）；
     * 只有话术没高亮：说的「那个按钮」他一个字也认不出来，等于没指。
     */
    @Test
    void 高亮目标与指路话术_必须成对出现() {
        for (AppModule module : AppModule.values()) {
            boolean hasSpot = module.spot() != null && !module.spot().isBlank();
            boolean hasHint = module.spotHint() != null && !module.spotHint().isBlank();
            assertEquals(hasSpot, hasHint,
                    module.label() + " 的高亮目标与指路话术必须成对出现");
        }
    }

    @Test
    void 跳页话术_有目标时把按哪里一起念出来() {
        String reply = AppModule.replyFor(AppModule.byId("upload").orElseThrow());

        assertTrue(reply.contains("识别药品"), "要念清楚到了哪一页");
        assertTrue(reply.contains(AppModule.byId("upload").orElseThrow().spotHint()),
                "对不认字的老人，光翻页不算帮上——必须说出按哪儿");
    }

    @Test
    void 跳页话术_没有明确目标时_不编一个按钮出来() {
        AppModule calendar = AppModule.byId("calendar").orElseThrow();
        String reply = AppModule.replyFor(calendar);

        assertTrue(reply.contains("用药日历"));
        assertFalse(reply.contains("按钮"), "这页没有唯一入口，就别指一个不存在的按钮");
    }

    @Test
    void 模块清单_每一页都写清了用途_且不含空白项() {
        String all = AppModule.describeAll();

        for (AppModule module : AppModule.values()) {
            assertNotNull(module.label());
            assertFalse(module.label().isBlank());
            assertFalse(module.purpose().isBlank(), module.label() + " 没写用途");
            assertTrue(all.contains(module.label()), "清单里漏了 " + module.label());
            assertTrue(all.contains(module.purpose()), "清单里漏了 " + module.label() + " 的用途");
        }
    }

    /**
     * 讲用途时只能照这份清单说，所以清单里不能出现「本系统可以……」这类
     * 模型自由发挥的空间——它得是可枚举的 8 条，不多不少。
     */
    @Test
    void 模块清单条数_等于模块数_没有多余的自由发挥() {
        long lines = AppModule.describeAll().lines()
                .filter(line -> line.startsWith("- "))
                .count();

        assertEquals(AppModule.values().length, lines);
    }

    @Test
    void 页面名认不出时_给一句兜底的话_不会是null() {
        assertEquals("那个功能", AppModule.labelOf("medicineBox"));
        assertEquals("识别药品", AppModule.labelOf("upload"));
        assertFalse(AppModule.labelOf(null).isBlank());
    }

    @Test
    void 工具名是open_module() {
        assertEquals("open_module", AppModule.TOOL_NAME);
        assertTrue(Arrays.stream(AppModule.values()).map(AppModule::id).noneMatch(AppModule.TOOL_NAME::equals));
    }

    @Test
    void 每个模块都能按id找回来() {
        for (AppModule module : AppModule.values()) {
            Optional<AppModule> found = AppModule.byId(module.id());
            assertTrue(found.isPresent(), module.id() + " 找不回来");
            assertEquals(module, found.get());
        }
    }
}
