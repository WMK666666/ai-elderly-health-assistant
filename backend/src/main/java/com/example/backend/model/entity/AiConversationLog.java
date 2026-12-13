package com.example.backend.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 大模型对话记录实体类
 * 对应数据库表：ai_conversation_log
 * 
 * @author backend
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("ai_conversation_log")
public class AiConversationLog extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /**
     * 用户ID
     * 关联sys_user表的主键
     */
    @TableField("user_id")
    private Long userId;

    /**
     * 查询类型
     * explain（用药说明）/ conflict_check（冲突检查）/ emergency（紧急咨询）
     */
    @TableField("query_type")
    private String queryType;

    /**
     * 用户输入
     * 用户输入的文本或OCR识别结果
     */
    @TableField("user_input")
    private String userInput;

    /**
     * AI返回白话内容
     * 大模型返回的、面向普通用户的白话解释内容
     */
    @TableField("ai_output")
    private String aiOutput;

    /**
     * 是否通过安全检查
     * 1表示通过，0表示未通过，默认值为1
     */
    @TableField("safety_check_passed")
    private Integer safetyCheckPassed;

    /**
     * 时间
     * 对话发生的时间
     */
    @TableField(value = "created_at", fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    /**
     * 查询类型枚举
     * <p>
     * 注意：{@link #VOICE_COMMAND} 是语音指令的<b>审计记录</b>，不属于「聊天」。
     * 回读对话历史时只取聊天类（见 {@code AiEmergencyServiceImpl.CHAT_QUERY_TYPES}），
     * 所以建提醒这类指令不会混进 AI 的上下文里，模型不会把「提醒我吃药」当成聊过的话题。
     */
    public enum QueryType {
        EXPLAIN("explain", "用药说明"),
        CONFLICT_CHECK("conflict_check", "冲突检查"),
        EMERGENCY("emergency", "紧急咨询"),
        VOICE_COMMAND("voice_command", "语音指令");

        private final String code;
        private final String description;

        QueryType(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        public static QueryType fromCode(String code) {
            for (QueryType type : values()) {
                if (type.code.equals(code)) {
                    return type;
                }
            }
            return EXPLAIN;
        }
    }

    // ------------------------------------------------------------------
    // 警告：这里曾经有一对 boolean 重载
    //     public boolean isSafetyCheckPassed() { ... }
    //     public void setSafetyCheckPassed(boolean passed) { ... }
    //
    // 它们和 Lombok @Data 为 safetyCheckPassed(Integer) 生成的
    // getSafetyCheckPassed(): Integer / setSafetyCheckPassed(Integer)
    // 构成了「同一属性、两个返回类型互不兼容的 getter」。MyBatis 的 Reflector
    // 会把该属性的 invoker 替换成 AmbiguousMethodInvoker，此后任何一次读它都抛：
    //     ReflectionException: Illegal overloaded getter method with
    //     ambiguous type for property 'safetyCheckPassed'
    // 注意是「读的时候才抛」——构造 Reflector 本身不报错，所以很容易误判为无害。
    //
    // 后果不是报错给用户，而是 AiConversationLogServiceImpl.saveLog 的
    // catch 把它吞成一行 error 日志——于是 ai_conversation_log 一行都写不进去，
    // 通话审计与「多轮对话上下文」全部静默失效（历史早于此注释，见 V12）。
    //
    // 所以：绝不要再给这个字段加 boolean 重载。要布尔语义请用不同名字，
    // 例如 hasPassedSafetyCheck()。
    // ------------------------------------------------------------------

    /**
     * 是否通过安全检查（布尔语义的便捷读法）。
     * <p>
     * 刻意不叫 {@code isSafetyCheckPassed}——见上方警告。
     */
    public boolean hasPassedSafetyCheck() {
        return safetyCheckPassed != null && safetyCheckPassed == 1;
    }
}