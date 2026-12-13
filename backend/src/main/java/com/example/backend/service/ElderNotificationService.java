package com.example.backend.service;

import com.example.backend.model.dto.ElderNotificationDTO;
import com.example.backend.model.entity.EmergencyContact;

import java.util.List;

/**
 * 老人端通知服务接口
 */
public interface ElderNotificationService {

    /**
     * 创建通知
     */
    ElderNotificationDTO createNotification(Long elderId, String notificationType, String title, String content, String extraData);

    /**
     * 获取老人通知列表
     */
    List<ElderNotificationDTO> getNotifications(Long elderId, Integer limit);

    /**
     * 获取未读通知数量
     */
    int getUnreadCount(Long elderId);

    /**
     * 标记单条通知为已读。
     * <p>
     * ⚠️ 两个参数<b>都要</b>：{@code elderId} 会进 SQL 的 where 条件，
     * 通知不属于这位老人就一条也改不到。这是 2026-10-26 安全加固加的第二道闸——
     * 控制器已经用 {@code OwnershipGuard} 判过一次，这里再兜一次，
     * 防止将来有人从别处直接调这个方法又绕过归属校验。
     *
     * @param elderId        这条通知所属的老人（真实归属，从库里查出）
     * @param notificationId 通知 id
     */
    void markAsRead(Long elderId, Long notificationId);

    /**
     * 标记所有通知为已读
     */
    void markAllAsRead(Long elderId);

    /**
     * 把某条定时提醒推出去的通知标记为「已读 + 已处理」。
     * <p>
     * 老人处理掉那条提醒（点「我已完成」、说「我吃过了」、或者取消）之后调用。
     * 不清的话，铃铛上的红点还在、点开还能看到一件自己刚做完的事。
     * <p>
     * 为什么要按 {@code reminderId} 精确匹配，而不是把该老人所有提醒类通知一把清掉：
     * 定时提醒可以有多条同时挂着，处理掉一条不该把其余几条一起消掉。
     *
     * @param notificationType 提醒类通知的类型码，由提醒侧传入——
     *                         让这个值只在提醒域定义一次，避免两个域各存一份常量后悄悄走散
     * @return 实际更新的条数
     */
    int markNotificationsHandled(Long elderId, Long reminderId, String notificationType);

    /**
     * 从绑定通知添加紧急联系人。
     * <p>
     * ⚠️ {@code elderId} 必须是这条通知<b>真实所属</b>的老人（调用方从库里查出后传入），
     * 与通知自身的 elderId 不一致时直接拒绝 —— 见 {@code OwnershipGuard} 的说明。
     */
    EmergencyContact addEmergencyContactFromNotification(Long elderId, Long notificationId);

    /**
     * 从电话变更通知更新紧急联系人电话。
     * <p>
     * ⚠️ 同上：{@code elderId} 必须是通知真实所属的老人，否则会改到别人家的紧急联系人。
     */
    void updateEmergencyContactPhoneFromNotification(Long elderId, Long notificationId);

    /**
     * 删除已读通知
     */
    int deleteReadNotifications(Long elderId);
}
