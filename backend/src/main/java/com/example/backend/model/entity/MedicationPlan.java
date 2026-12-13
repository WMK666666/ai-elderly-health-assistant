package com.example.backend.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;

/**
 * 用药计划实体类
 * 对应数据库表：medication_plan
 * 
 * @author backend
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("medication_plan")
public class MedicationPlan extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /**
     * 老人ID
     * 关联sys_user表的主键
     */
    @TableField("user_id")
    private Long userId;

    /**
     * 药品ID
     * 关联drug_base表的主键
     */
    @TableField("drug_id")
    private Long drugId;

    /**
     * 关联药箱条目ID
     * 关联user_medicine_box表的主键，可为空
     */
    @TableField("box_item_id")
    private Long boxItemId;

    /**
     * 计划日期
     * 用药计划的日期
     */
    @TableField("plan_date")
    private LocalDate planDate;

    /**
     * 时段
     * morning（上午）/ noon（中午）/ evening（晚上）/ before_bed（睡前）
     */
    @TableField("time_slot")
    private String timeSlot;

    /**
     * 该时段用量，如"1片"——<b>「怎么吃」的唯一真源</b>（药箱那边只管库存，见 V13）。
     * <p>
     * <b>可以为空 = 「老人没说」，不是「不用吃」</b>（V14 迁移已放开该列）。
     * 用途与空值处理：
     * <ul>
     *   <li>扣库存：解析不出用量时按 <b>1 份</b>兜底（{@code PlanServiceImpl.parseDosage}）；</li>
     *   <li>缺药预警：为空的行不计入每日消耗（{@code MedicineBoxServiceImpl.sumDosageAtTime}）
     *       —— 宁可不预警，也不报假警报；</li>
     *   <li>界面：为空就不显示「用量：」那一行，不编一个默认值骗老人。</li>
     * </ul>
     */
    @TableField("dosage_at_time")
    private String dosageAtTime;

    /**
     * 状态
     * pending（待服用）/ taken（已服用）/ missed（已错过）/ skipped（已跳过）
     * 默认值：pending
     */
    @TableField("status")
    private String status;

    /**
     * 提前提醒分钟数
     * 如15，表示提前15分钟提醒用户服药
     */
    @TableField("remind_before")
    private Integer remindBefore;

    /**
     * 提醒阶段
     * none（未触发）/ pre_remind（提前提醒）/ due_now（到时提醒）/ overdue（超时提醒）/ notify_family（已通知家属）
     * 默认值：none
     */
    @TableField("reminder_stage")
    private String reminderStage;

    /**
     * 时段枚举
     */
    public enum TimeSlot {
        MORNING("morning", "上午"),
        NOON("noon", "中午"),
        EVENING("evening", "晚上"),
        BEFORE_BED("before_bed", "睡前");

        private final String code;
        private final String description;

        TimeSlot(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        public static TimeSlot fromCode(String code) {
            for (TimeSlot slot : values()) {
                if (slot.code.equals(code)) {
                    return slot;
                }
            }
            return MORNING;
        }
    }

    /**
     * 用药状态枚举
     */
    public enum Status {
        PENDING("pending", "待服用"),
        TAKEN("taken", "已服用"),
        MISSED("missed", "已错过"),
        /**
         * 补服（2026-09-25 新增）：老人**确实吃了**，但不在医嘱那一顿的时间，由家属核实后代记。
         *
         * <p>与 {@link #TAKEN} 的区别**不看"老人几点吃的"**（那个问不出来），
         * 只看「这笔记是谁在什么时候记的」：老人自己在 [T-10, T+15) 里记的才是 TAKEN。</p>
         *
         * <p><b>单独一口桶</b> —— <b>不进按时服药率</b>的分子与分母。
         * 服药时间是医嘱的一部分（降压药跟昼夜节律、抑酸药要空腹），
         * 把晚吃的记成按时，家属看到的服药率就是假的。</p>
         *
         * <p>⚠️ 它必须留在 {@link #fromCode} 认得的值里：那个方法对未知码**默认返回 PENDING**，
         * 所以漏加这一项不会报错，只会让补服被静静算成「待服用」。</p>
         */
        LATE_TAKEN("late_taken", "已补服"),
        SKIPPED("skipped", "已跳过"),
        COMPLETED("completed", "已完成"),
        CANCELLED("cancelled", "已取消");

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
            return PENDING;
        }
    }
}