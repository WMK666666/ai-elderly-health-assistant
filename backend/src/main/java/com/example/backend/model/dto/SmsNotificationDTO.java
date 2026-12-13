package com.example.backend.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 短信通知DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SmsNotificationDTO {

    /**
     * 通知记录ID
     */
    private Long id;

    /**
     * 监护人ID
     */
    private Long guardianId;

    /**
     * 老人ID
     */
    private Long elderId;

    /**
     * 事件类型
     */
    private String eventType;

    /**
     * 通知内容
     */
    private String message;

    /**
     * 接收手机号
     */
    private String phone;

    /**
     * 发送状态
     */
    private String sendStatus;

    /**
     * 发送时间
     */
    private LocalDateTime sentAt;

    /**
     * 创建时间
     */
    private LocalDateTime createdAt;

    /**
     * 是否已读
     */
    private Boolean isRead;

    /**
     * 关联对象类型：plan（用药计划的一顿）/ reminder（一次性提醒）；NULL = 这条通知没有可操作的对象。
     *
     * <p>家属端靠它决定要不要在这条通知上长一颗「老人已经补服」按钮 —— 只对 {@code plan} 显示。</p>
     */
    private String refType;

    /**
     * 关联对象主键（{@code medication_plan.id}）
     */
    private Long refId;
}
