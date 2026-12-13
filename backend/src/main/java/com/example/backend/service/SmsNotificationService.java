package com.example.backend.service;

import com.example.backend.model.dto.SmsNotificationDTO;

import java.util.List;

/**
 * 短信通知服务接口
 */
public interface SmsNotificationService {

    /**
     * 获取通知记录历史
     *
     * @param guardianId 监护人ID
     * @param limit      返回数量限制
     * @return 短信通知DTO列表
     */
    List<SmsNotificationDTO> getNotificationHistory(Long guardianId, Integer limit);

    /**
     * 发送通知
     *
     * @param guardianId 监护人ID
     * @param elderId    老人ID
     * @param eventType  事件类型
     * @param message    通知内容
     * @param phone      接收手机号
     */
    void sendNotification(Long guardianId, Long elderId, String eventType, String message, String phone);

    /**
     * 带「动作锚点」的通知：发出时就把这条通知指的是<b>哪一个对象</b>记下来。
     *
     * <p><b>为什么需要</b>：家属端那颗「老人已经补服」按钮要长在<b>他收到的那条漏服通知</b>上，
     * 而一条通知原来只有一段中文（{@code content}）—— 从文案里正则抠"是哪一顿"是不可行的，
     * 文案改一个词就全崩。所以发的时候就把它指的对象一起写下来。</p>
     *
     * <p>不带锚点的 5 参版本内部就调它（锚点传 {@code null}），
     * 所以与"哪一顿"无关的调用点（紧急报警、临期药等）一个字都不用改。</p>
     *
     * @param refType 关联对象类型：{@code plan}（用药计划的一顿）/ {@code reminder}（一次性提醒）
     * @param refId   关联对象主键
     */
    void sendNotification(Long guardianId, Long elderId, String eventType, String message, String phone,
                          String refType, Long refId);

    /**
     * 获取未读通知数量
     *
     * @param guardianId 监护人ID
     * @return 未读数量
     */
    int getUnreadCount(Long guardianId);

    /**
     * 标记所有通知为已读
     *
     * @param guardianId 监护人ID
     */
    void markAllAsRead(Long guardianId);

    /**
     * 标记单条通知为已读
     *
     * @param guardianId     监护人ID（归属校验）
     * @param notificationId 通知ID
     */
    void markAsRead(Long guardianId, Long notificationId);

    /**
     * 删除已读通知
     *
     * @param guardianId 监护人ID
     * @return 删除数量
     */
    int deleteReadNotifications(Long guardianId);
}
