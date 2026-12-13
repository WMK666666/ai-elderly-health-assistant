package com.example.backend.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * AI 调用用量日志：一行 = 一次模型调用（或一次"规则层直接答"）。
 * <p>
 * <b>不继承 {@link BaseEntity}</b>：这张表是只增不改的流水，没有 updated_at，也不需要逻辑删除
 * （7 天后直接物理删）。硬套基类反而要凭空造三列。
 */
@Data
@TableName("ai_usage_log")
public class AiUsageLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 发起请求的用户；匿名或系统调用为空 */
    private Long userId;

    /** 入口：voice.command / voice.confirm / rag.ask / rag.stream / other */
    private String entry;

    /** 通道：deepseek / ollama；rule = 规则层直接答（没调模型） */
    private String provider;

    private String model;

    private Integer promptTokens;

    /** 缓存命中的输入 token（单价约为未命中的 1/10~1/50） */
    private Integer cachedTokens;

    private Integer completionTokens;

    private Integer totalTokens;

    private Integer latencyMs;

    /** 1=成功 0=失败 */
    private Integer success;

    /** 1=token 由字数估算（流式拿不到 usage 时） */
    private Integer estimated;

    private LocalDateTime createdAt;
}
