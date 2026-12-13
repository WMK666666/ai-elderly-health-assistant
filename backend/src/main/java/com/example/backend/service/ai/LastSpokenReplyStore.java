package com.example.backend.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * 「我上一条播报说的是什么」——供老人说「再说一遍 / 没听清」时原样重播（#1）。
 *
 * <p><b>为什么必须原样重播，不能让模型复述：</b>老人说"没听清"，要的是<b>同一句话</b>再响一遍。
 * 让模型复述等于把同一件事换一种说法讲第二遍——他第二遍听到的是新的句子，更糊涂。
 * 而且模型会漏要点：把「您是让我记下「感冒灵颗粒」晚上那次已经吃过了吗？」
 * 缩成「您是让我记一下吃药吗？」，最重要的"哪一顿"就没了。
 *
 * <p><b>为什么连类型一起存：</b>重播的不只是那句话，还有"这句话要老人做什么"。
 * 上一条若是追问（{@code needInfo}），重播后屏幕上得继续等他答一句；
 * 若是确认（{@code confirm}），重播后那两个「好 / 不用了」按钮得还在。
 * 只存文本的话，重播会退化成一个"说完了"的普通播报，
 * 老人听完想点头，屏幕上却没有按钮了。
 *
 * <p><b>与 {@link PendingActionStore} 的关键差别——这里是 {@code get} 不是 {@code getAndDelete}：</b>
 * 「再说一遍」可以连说三次，每次都得念出同一句；而"待确认的动作"取出即删，
 * 因为它只能被执行一次。两者语义不同，不能共用一个 store。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LastSpokenReplyStore {

    /**
     * 有效期 10 分钟。
     * <p>
     * 比 {@link PendingActionStore} 的 5 分钟长一点：老人可能听完一句话、愣了一会儿
     * 才反应过来"没听清"。10 分钟内他随时可以要重播；再久就该让他重新说一遍了
     * （那时追问的半成品也早过期了，重播一句孤零零的问句反而更糊涂）。
     */
    static final Duration TTL = Duration.ofMinutes(10);

    private static final String PREFIX = "ai:last-reply:";

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    /**
     * 上一条播报。
     *
     * @param type     播报时的结果类型（见 {@code VoiceCommandResult.TYPE_*}）。
     *                 重播时照它还原，confirm/needInfo 才不会退化成普通播报
     * @param reply    念给老人的原话，一字不改
     * @param toolName 关联的工具名，可为 null
     * @param slot     {@code needInfo} 时正在问的那一项（drugName/dosage/frequency），
     *                 重播后前端据此继续等同一项；其余情况为 null
     */
    public record LastSpokenReply(String type, String reply, String toolName, String slot) {
    }

    /**
     * 记下刚播报的那一句。
     * <p>
     * 空话不记：存一句空的只会让"再说一遍"念出一片寂静，
     * 还不如让 {@link #get} 返回空、由调用方给一句"我还没说过什么"的兜底。
     */
    public void save(Long userId, String type, String reply, String toolName, String slot) {
        if (userId == null || reply == null || reply.isBlank()) {
            return;
        }
        try {
            redis.opsForValue().set(key(userId),
                    objectMapper.writeValueAsString(new LastSpokenReply(type, reply, toolName, slot)), TTL);
        } catch (Exception e) {
            // 记不上只影响「再说一遍」这一个能力，不能让它把整条语音链路带崩
            log.warn("记「上一条播报」失败（「再说一遍」这次会退化成兜底话术）- userId: {}, 错误: {}",
                    userId, e.getMessage());
        }
    }

    /** 取上一条播报；没有（或过期）时返回空，由调用方给兜底话术。 */
    public Optional<LastSpokenReply> get(Long userId) {
        if (userId == null) {
            return Optional.empty();
        }
        String raw;
        try {
            raw = redis.opsForValue().get(key(userId));
        } catch (Exception e) {
            log.warn("读「上一条播报」失败 - userId: {}, 错误: {}", userId, e.getMessage());
            return Optional.empty();
        }
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(raw, LastSpokenReply.class));
        } catch (Exception e) {
            log.warn("「上一条播报」反序列化失败，已忽略 - userId: {}, 错误: {}", userId, e.getMessage());
            return Optional.empty();
        }
    }

    private String key(Long userId) {
        return PREFIX + userId;
    }
}
