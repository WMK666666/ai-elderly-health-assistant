package com.example.backend.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 「还没说完的事」暂存：待老人确认的动作，或者待老人补齐的槽位。
 * <p>
 * 场景：老人说「1 小时后提醒我吃降压药」→ 系统算出一个时间，但不敢直接落库
 * （可能听错了时间）→ 先把「动作」暂停在这里，念一句「您是让我下午 5 点提醒您吃降压药吗？」
 * → 老人说「对」才真正执行。
 * <p>
 * <b>两种状态共用一份暂存，但含义完全不同：</b>
 * <ul>
 *   <li>{@link State#CONFIRM} —— <b>东西已经齐了</b>，只差老人点头。老人答「好」就落库。</li>
 *   <li>{@link State#NEED_SLOTS} —— <b>话还没说完</b>（老人说「帮我加盒药」但没说药名/用量/频率），
 *       系统问了一句「这药叫什么？」。这时老人下一句<b>不是在确认，而是在补充信息</b>，
 *       所以它不能被「好」触发，也不能拿它去执行工具——缺字段执行等于替老人编数据。</li>
 * </ul>
 * 两态放在同一个键下而不是各开一个键：对老人来说这就是「同一件还没说完的事」，
 * 分开存会出现「正在补槽位，同时还有一个待确认」这种自相矛盾的局面。
 * <p>
 * <b>为什么放 Redis 而不是建表：</b>
 * 这是一条<b>几秒钟到几分钟的生命周期</b>的临时状态，不是业务记录。
 * 它的正确行为是「过一会儿自动消失」——Redis 的 TTL 天生就干这个；
 * 建表反而要自己写清理任务，还要为「很久以前没确认的动作」想一套归档策略，
 * 属于把临时状态养成产品功能。
 * <p>
 * <b>取出即删：</b>老人连说两声「好」也只能执行一次，不会重复建提醒；
 * 补槽位时同理，同一句话不会被当成两次补充。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PendingActionStore {

    /**
     * 有效期 5 分钟。
     * <p>
     * 够老人听完复述、想一下、再回答；又不至于让他十分钟前说的半句话突然生效。
     * 追问场景下这个时长更宽裕：老人要去翻药盒看名字，5 分钟是「来得及但不至于忘掉上下文」的量。
     */
    static final Duration TTL = Duration.ofMinutes(5);

    private static final String PREFIX = "ai:pending-action:";

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    /** 这件「还没说完的事」卡在哪一步 */
    public enum State {
        /** 槽位齐了，等老人点头 */
        CONFIRM,
        /** 槽位不齐，等老人补一句话 */
        NEED_SLOTS
    }

    /**
     * 一件还没说完的事。
     *
     * @param toolName          准备调用的工具
     * @param arguments         已经拿到的参数（NEED_SLOTS 时是<b>半成品</b>，会随老人的补充变多）
     * @param spokenSummary     念给老人听的那句话：CONFIRM 时是复述，NEED_SLOTS 时是追问
     * @param originalUtterance 最初那句原话，写审计日志用
     * @param state             见 {@link State}
     * @param askedSlot         NEED_SLOTS 时正在问哪个槽位（drugName/dosage/frequency），供审计与回显；
     *                          CONFIRM 时为 null
     * @param askedSlots        这一趟<b>已经问过</b>的槽位（含当前这个）。见下面 why
     * @param round             已经问过几轮了。用来兜住「老人答非所问」——
     *                          问满 {@code maxRounds} 还问不齐就体面地放弃，而不是追着老人一直问
     * @param retries           这一趟里「我们没听清、把问题又念了一遍」的次数（2026-09-21 加）。
     *                          <b>它与 round 是两件事，别混</b>：round 记的是"我问了几个字段"，
     *                          问满就该收手；retries 记的是"同一句我念了几遍"，老人被听错是他没说清、
     *                          也不是他不想答，不能拿它去消耗 round 的额度（否则五个字段里错三次，
     *                          剩下两个就永远问不到了）。见 {@code VoiceCommandService#repeatQuestion}
     */
    public record PendingAction(
            String toolName,
            Map<String, Object> arguments,
            String spokenSummary,
            String originalUtterance,
            State state,
            String askedSlot,
            List<String> askedSlots,
            int round,
            int retries) {

        public PendingAction {
            // 老版本暂存（或手工构造）没带 state 时按「等确认」处理：
            // 那是改动之前唯一存在过的状态，行为跟以前一致最安全
            if (state == null) {
                state = State.CONFIRM;
            }
            arguments = arguments == null ? new LinkedHashMap<>() : new LinkedHashMap<>(arguments);
            // 反序列化老记录时这个字段不存在（null）——按空表处理，行为与这次改动之前一致
            askedSlots = askedSlots == null ? List.of() : List.copyOf(askedSlots);
            // retries 同理：老记录里没有这一格，Jackson 给基本类型 int 填 0，
            // 正好是"一次都还没重念过"，行为与改动之前一致。（刻意用 int 而不是 Integer：
            // 这里不存在"没填"与"填了 0"要分开的情形）
        }

        /** 还需要老人补一句话吗 */
        public boolean needsSlots() {
            return state == State.NEED_SLOTS;
        }
    }

    /**
     * 「已经问过的槽位」为什么必须存下来（2026-09-21 加）。
     * <p>
     * 因为追问里多了一种答案：<b>「不知道」</b>。老人答了它，那个字段仍然是空的——
     * 于是「缺什么就问什么」这条朴素规则会把他问进一个死循环：
     * 问「一次吃多少」→「不知道」→ 下一轮还是缺 dosage → 再问「一次吃多少」……
     * 五轮上限全耗在同一句话上，一次有效期都没问到。
     * <p>
     * 存下「问过哪些」之后，选下一句问什么的判据从「缺什么」变成
     * <b>「缺什么、且还没问过」</b>——答不出就往下走，这才是「哪怕他说不知道也要问一遍」
     * （少爷 2026-09-21 的口径）能真正落地的形状。
     */

    /** 暂存（覆盖同一老人上一次未完成的事：以最新一句为准） */
    public void save(Long userId, PendingAction action) {
        if (userId == null || action == null) {
            return;
        }
        try {
            redis.opsForValue().set(key(userId), objectMapper.writeValueAsString(action), TTL);
            log.info("暂存未完成的事 - userId: {}, tool: {}, 状态: {}",
                    userId, action.toolName(), action.state());
        } catch (Exception e) {
            // 存不进去只影响「二次确认 / 追问」这一步，不该让整个语音链路崩掉
            log.error("暂存未完成的事失败 - userId: {}, 错误: {}", userId, e.getMessage(), e);
        }
    }

    /**
     * 取出并删除（一次性）。
     * <p>
     * 用 {@code getAndDelete} 而不是「先 get 再 delete」：两次操作之间可能有并发的第二个「好」，
     * 那样就会执行两次。getAndDelete 是原子的，天然防重复确认。
     * <p>
     * {@code handle} 开头也用它：那里需要先看清取出来的是哪一态——
     * 是「等老人补一句话」（要把这句话接上去）还是「等老人点头」（老人改口说了别的，作废）。
     * <p>
     * 这里没有单独的「作废」方法：作废 = 取出来不用它，所以取出即删已经覆盖了这件事，
     * 再提供一个 {@code clear} 只会多一个「什么时候该用哪个」的疑问。
     */
    public Optional<PendingAction> take(Long userId) {
        if (userId == null) {
            return Optional.empty();
        }
        String raw;
        try {
            raw = redis.opsForValue().getAndDelete(key(userId));
        } catch (Exception e) {
            log.error("读取待确认动作失败 - userId: {}, 错误: {}", userId, e.getMessage(), e);
            return Optional.empty();
        }
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(raw, PendingAction.class));
        } catch (Exception e) {
            log.warn("待确认动作反序列化失败，已丢弃 - userId: {}, 错误: {}", userId, e.getMessage());
            return Optional.empty();
        }
    }

    private String key(Long userId) {
        return PREFIX + userId;
    }
}
