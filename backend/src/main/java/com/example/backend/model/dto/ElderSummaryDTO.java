package com.example.backend.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 老人摘要信息DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ElderSummaryDTO {

    /**
     * 老人ID
     */
    private Long elderId;

    /**
     * 老人姓名
     */
    private String realName;

    /**
     * 年龄
     */
    private Integer age;

    /**
     * 性别
     */
    private String gender;

    /**
     * 用药数量
     */
    private Integer medicationCount;

    /**
     * 今日待服用数量
     */
    private Integer todayPendingCount;

    /**
     * 今日已服用数量
     */
    private Integer todayTakenCount;

    /**
     * 今日漏服数量
     */
    private Integer todayMissedCount;

    /**
     * 今日补服数量（家属核实后代记的那几顿）
     *
     * <p>与「已服用」「漏服」都并列：补服既不算按时完成，也不该继续在漏服角标上挂着。
     * 前端三个数都拿得到，才能自己决定怎么呈现。</p>
     */
    private Integer todayLateTakenCount;

    /**
     * 活跃告警数量
     */
    private Integer activeAlertCount;

    /**
     * 最后活跃时间（ISO格式，由前端格式化）
     */
    private LocalDateTime lastActiveTime;
}
