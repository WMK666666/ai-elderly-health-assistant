package com.example.backend.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 服药确认记录实体类
 * 对应数据库表：medication_log
 * 
 * @author backend
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("medication_log")
public class MedicationLog extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /**
     * 计划明细ID
     * 关联medication_plan表的主键
     */
    @TableField("plan_id")
    private Long planId;

    /**
     * 老人ID
     * 关联sys_user表的主键
     */
    @TableField("user_id")
    private Long userId;

    /**
     * 代记人：家属的 sys_user.id。
     * <p><b>NULL = 老人自己记的</b> —— 这一列同时就是「这笔记是不是别人替他记的」的唯一判据，
     * 所以老人端那条自记路径一个字都不用改。</p>
     */
    @TableField("confirmed_by")
    private Long confirmedBy;

    /**
     * 代记人身份：elder / guardian；NULL = 老人自己记的。
     * <p>当前只有「补服」会写 'guardian'。</p>
     */
    @TableField("confirmed_by_role")
    private String confirmedByRole;

    /**
     * 状态
     * taken（已服用）/ missed（已错过）/ late_taken（已补服，家属代记）/ skipped（已跳过）
     */
    @TableField("status")
    private String status;

    /**
     * 确认时间
     * 用户确认服药的时间
     */
    @TableField("confirmed_at")
    private LocalDateTime confirmedAt;

    /**
     * 备注
     * 用户添加的备注信息
     */
    @TableField("note")
    private String note;

    /**
     * 服药状态枚举
     */
    public enum Status {
        TAKEN("taken", "已服用"),
        MISSED("missed", "已错过"),
        /**
         * 补服（2026-09-25 新增）：由家属代记的那一笔，与 {@link MedicationPlan.Status#LATE_TAKEN} 同义。
         * 落这条记录时同时写 {@code confirmed_by}=家属id、{@code confirmed_by_role}='guardian'，
         * 而老人自己记的永远是 {@code confirmed_by IS NULL}。
         */
        LATE_TAKEN("late_taken", "已补服"),
        SKIPPED("skipped", "已跳过");

        private final String code;
        private final String description;

        Status(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        public static Status fromCode(String code) {
            for (Status status : values()) {
                if (status.code.equals(code)) {
                    return status;
                }
            }
            return MISSED;
        }
    }
}