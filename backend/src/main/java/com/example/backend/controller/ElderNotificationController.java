package com.example.backend.controller;

import com.example.backend.common.BusinessException;
import com.example.backend.common.ResponseCode;
import com.example.backend.common.ResponseResult;
import com.example.backend.mapper.ElderNotificationMapper;
import com.example.backend.model.dto.ElderNotificationDTO;
import com.example.backend.model.entity.ElderNotification;
import com.example.backend.model.entity.EmergencyContact;
import com.example.backend.service.ElderNotificationService;
import com.example.backend.service.OwnershipGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 老人端通知控制器
 * elderId 从 SecurityContext 获取，不接受前端传入
 *
 * <p><b>2026-10-26 安全加固</b>：三个「按通知 id 操作」的接口（已读、加联系人、改电话）
 * 原先只凭路径里的 id 就写库，换了 id 就能改别人家的通知。现在这三个接口
 * 都先按 id 查出这条通知<b>真实所属的老人</b>，再过 {@link OwnershipGuard} 判断
 * 请求人是不是本人或已绑定家属。
 * <p>⚠️ 下面 {@code notification.getElderId()} 是<b>库里查出来的</b>，
 * 不能拿路径参数或请求体里的 elderId 代替 —— 那是攻击者可以随便写的值。
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/elder/notifications")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class ElderNotificationController {

    private final ElderNotificationService elderNotificationService;
    private final ElderNotificationMapper elderNotificationMapper;
    private final OwnershipGuard ownershipGuard;

    /**
     * 获取当前认证用户的ID（数据库主键）
     */
    private Long getCurrentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new RuntimeException("用户未认证");
        }
        return (Long) authentication.getPrincipal();
    }

    /**
     * 按 id 查出通知真实所属的老人，并校验请求人有权操作它。
     *
     * @return 这条通知真实所属的 elderId（供 service 层再兜一道）
     */
    private Long requireOwnedNotification(Long notificationId) {
        ElderNotification notification = elderNotificationMapper.selectById(notificationId);
        if (notification == null) {
            throw new BusinessException(ResponseCode.NOT_FOUND, "通知不存在");
        }
        ownershipGuard.requireSelfOrGuardian(notification.getElderId());
        return notification.getElderId();
    }

    /**
     * 获取老人通知列表
     */
    @GetMapping
    public ResponseResult<List<ElderNotificationDTO>> getNotifications(
            @RequestParam(value = "limit", defaultValue = "20") Integer limit) {
        Long elderId = getCurrentUserId();
        log.info("获取老人通知列表 - elderId: {}, limit: {}", elderId, limit);
        return ResponseResult.success(elderNotificationService.getNotifications(elderId, limit));
    }

    /**
     * 获取未读通知数量
     */
    @GetMapping("/unread-count")
    public ResponseResult<Integer> getUnreadCount() {
        Long elderId = getCurrentUserId();
        return ResponseResult.success(elderNotificationService.getUnreadCount(elderId));
    }

    /**
     * 标记单条通知为已读
     */
    @PutMapping("/{id}/read")
    public ResponseResult<String> markAsRead(@PathVariable("id") Long id) {
        Long elderId = requireOwnedNotification(id);
        elderNotificationService.markAsRead(elderId, id);
        return ResponseResult.success("已标记为已读");
    }

    /**
     * 标记所有通知为已读
     */
    @PutMapping("/read-all")
    public ResponseResult<String> markAllAsRead() {
        Long elderId = getCurrentUserId();
        elderNotificationService.markAllAsRead(elderId);
        return ResponseResult.success("已全部标记为已读");
    }

    /**
     * 从绑定通知添加紧急联系人
     */
    @PostMapping("/{id}/add-contact")
    public ResponseResult<EmergencyContact> addEmergencyContact(@PathVariable("id") Long id) {
        Long elderId = requireOwnedNotification(id);
        log.info("从通知添加紧急联系人 - notificationId: {}, elderId: {}", id, elderId);
        EmergencyContact contact = elderNotificationService.addEmergencyContactFromNotification(elderId, id);
        return ResponseResult.success("添加成功", contact);
    }

    /**
     * 从电话变更通知更新紧急联系人电话
     */
    @PostMapping("/{id}/update-phone")
    public ResponseResult<String> updateEmergencyContactPhone(@PathVariable("id") Long id) {
        Long elderId = requireOwnedNotification(id);
        log.info("从通知更新紧急联系人电话 - notificationId: {}, elderId: {}", id, elderId);
        elderNotificationService.updateEmergencyContactPhoneFromNotification(elderId, id);
        return ResponseResult.success("电话已更新");
    }

    /**
     * 清除已读通知
     */
    @DeleteMapping("/read")
    public ResponseResult<String> deleteReadNotifications() {
        Long elderId = getCurrentUserId();
        int count = elderNotificationService.deleteReadNotifications(elderId);
        return ResponseResult.success("已清除" + count + "条已读通知");
    }
}
