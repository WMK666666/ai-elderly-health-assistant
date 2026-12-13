package com.example.backend.service.impl;

import com.example.backend.common.BusinessException;
import com.example.backend.common.ResponseCode;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.backend.mapper.ElderNotificationMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.dto.ElderNotificationDTO;
import com.example.backend.model.entity.ElderNotification;
import com.example.backend.model.entity.EmergencyContact;
import com.example.backend.model.entity.SysUser;
import com.example.backend.service.EmergencyContactService;
import com.example.backend.service.ElderNotificationService;
import com.example.backend.service.NotificationOutboxService;
import com.example.backend.websocket.WebSocketHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 老人端通知服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ElderNotificationServiceImpl implements ElderNotificationService {

    /** 销提醒关联通知时最多扫多少条未处理通知，防止一次读取过量 */
    private static final int HANDLE_SCAN_LIMIT = 50;

    private final ElderNotificationMapper elderNotificationMapper;
    private final EmergencyContactService emergencyContactService;
    private final UserMapper userMapper;
    private final WebSocketHandler webSocketHandler;
    private final ObjectMapper objectMapper;
    private final NotificationOutboxService notificationOutboxService;

    @Override
    public ElderNotificationDTO createNotification(Long elderId, String notificationType, String title, String content, String extraData) {
        ElderNotification notification = new ElderNotification();
        notification.setElderId(elderId);
        notification.setNotificationType(notificationType);
        notification.setTitle(title);
        notification.setContent(content);
        notification.setExtraData(extraData);
        notification.setIsRead(0);
        notification.setIsHandled(0);

        elderNotificationMapper.insert(notification);
        log.info("创建老人通知 - elderId: {}, type: {}, id: {}", elderId, notificationType, notification.getId());

        // 通过WebSocket实时推送
        try {
            ElderNotificationDTO dto = toDTO(notification);
            String message = objectMapper.writeValueAsString(Map.of(
                    "type", "new_notification",
                    "data", dto
            ));
            notificationOutboxService.enqueue(notificationType, notification.getId(), elderId, message);
            log.info("WebSocket推送通知成功 - elderId: {}", elderId);
        } catch (Exception e) {
            log.warn("WebSocket推送通知失败 - elderId: {}, error: {}", elderId, e.getMessage());
        }

        return toDTO(notification);
    }

    @Override
    public List<ElderNotificationDTO> getNotifications(Long elderId, Integer limit) {
        if (limit == null || limit <= 0) {
            limit = 20;
        }
        LambdaQueryWrapper<ElderNotification> query = new LambdaQueryWrapper<>();
        query.eq(ElderNotification::getElderId, elderId)
                .orderByDesc(ElderNotification::getCreatedAt);
        Page<ElderNotification> page = new Page<>(1, limit, false);
        Page<ElderNotification> pageResult = elderNotificationMapper.selectPage(page, query);
        return pageResult.getRecords().stream().map(this::toDTO).collect(Collectors.toList());
    }

    @Override
    public int getUnreadCount(Long elderId) {
        LambdaQueryWrapper<ElderNotification> query = new LambdaQueryWrapper<>();
        query.eq(ElderNotification::getElderId, elderId)
                .eq(ElderNotification::getIsRead, 0);
        return Math.toIntExact(elderNotificationMapper.selectCount(query));
    }

    @Override
    public void markAsRead(Long elderId, Long notificationId) {
        // 一条 UPDATE 解决，条件里带上 elder_id：不是自己那条就改不到。
        // 不写成「先 selectById 再 updateById」—— 那样中间那一步的归属判断
        // 全靠调用方自觉，将来从别处调这个方法是会漏的（2026-10-26 加固）。
        LambdaUpdateWrapper<ElderNotification> update = new LambdaUpdateWrapper<>();
        update.eq(ElderNotification::getId, notificationId)
                .eq(ElderNotification::getElderId, elderId)
                .eq(ElderNotification::getIsRead, 0)
                .set(ElderNotification::getIsRead, 1);
        elderNotificationMapper.update(null, update);
    }

    /**
     * 第二道闸：调用方传进来的老人，必须就是这条通知真实所属的老人。
     * <p>
     * 拿「调用方说的 elderId」和「库里查出的 elderId」比，而不是反过来信调用方 ——
     * 这就是 2026-10-26 那组越权漏洞的形状：代码拿着请求里的 id 直接去改库。
     */
    private void requireSameElder(Long elderId, Long actualElderId) {
        if (elderId == null || actualElderId == null || !elderId.equals(actualElderId)) {
            throw new BusinessException(ResponseCode.FORBIDDEN, "无权访问该老人数据");
        }
    }

    @Override
    public void markAllAsRead(Long elderId) {
        LambdaUpdateWrapper<ElderNotification> update = new LambdaUpdateWrapper<>();
        update.eq(ElderNotification::getElderId, elderId)
                .eq(ElderNotification::getIsRead, 0)
                .set(ElderNotification::getIsRead, 1);
        elderNotificationMapper.update(null, update);
    }

    @Override
    public int markNotificationsHandled(Long elderId, Long reminderId, String notificationType) {
        if (elderId == null || reminderId == null
                || notificationType == null || notificationType.isBlank()) {
            return 0;
        }

        // 只扫「还没处理过」的：已处理的没什么可改，也把扫描量压到最小
        LambdaQueryWrapper<ElderNotification> query = new LambdaQueryWrapper<>();
        query.eq(ElderNotification::getElderId, elderId)
                .eq(ElderNotification::getNotificationType, notificationType)
                .eq(ElderNotification::getIsHandled, 0)
                .orderByDesc(ElderNotification::getCreatedAt)
                .last("LIMIT " + HANDLE_SCAN_LIMIT);
        List<ElderNotification> candidates = elderNotificationMapper.selectList(query);
        if (candidates == null || candidates.isEmpty()) {
            return 0;
        }

        List<Long> targetIds = candidates.stream()
                .filter(n -> refersToReminder(n.getExtraData(), reminderId))
                .map(ElderNotification::getId)
                .collect(Collectors.toList());
        if (targetIds.isEmpty()) {
            return 0;
        }

        LambdaUpdateWrapper<ElderNotification> update = new LambdaUpdateWrapper<>();
        update.in(ElderNotification::getId, targetIds)
                .set(ElderNotification::getIsRead, 1)
                .set(ElderNotification::getIsHandled, 1);
        int affected = elderNotificationMapper.update(null, update);
        log.info("提醒关联通知已销 - elderId: {}, reminderId: {}, 条数: {}", elderId, reminderId, affected);
        return affected;
    }

    /**
     * 这条通知记的 {@code reminderId} 是不是这一条。
     * <p>
     * 按 JSON 字段读，而不是用 {@code LIKE '%12%'} 匹配整串附加数据：
     * 后者会把 reminderId=112、125 的通知一起命中，凭空销掉别人。
     */
    private boolean refersToReminder(String extraData, Long reminderId) {
        if (extraData == null || extraData.isBlank()) {
            return false;
        }
        try {
            JsonNode node = objectMapper.readTree(extraData).get("reminderId");
            return node != null && !node.isNull() && reminderId.equals(node.asLong());
        } catch (Exception e) {
            // 附加数据只影响展示层，坏数据不该让「销通知」这件事整体失败
            log.debug("通知附加数据解析失败，跳过该条 - extraData: {}, 错误: {}", extraData, e.getMessage());
            return false;
        }
    }

    @Override
    public EmergencyContact addEmergencyContactFromNotification(Long elderId, Long notificationId) {
        ElderNotification notification = elderNotificationMapper.selectById(notificationId);
        if (notification == null) {
            throw new BusinessException("通知不存在");
        }
        // 第二道闸（控制器已用 OwnershipGuard 判过）：传进来的老人必须就是这条通知的归属，
        // 否则后面会用 notification.getElderId() 往别人家插联系人。
        requireSameElder(elderId, notification.getElderId());
        if (!"bind_request".equals(notification.getNotificationType())) {
            throw new BusinessException("该通知类型不支持添加紧急联系人");
        }
        if (notification.getIsHandled() == 1) {
            throw new BusinessException("该通知已处理");
        }

        // 解析extraData获取家属信息
        try {
            Map<String, Object> extra = objectMapper.readValue(notification.getExtraData(), Map.class);
            Long guardianId = Long.valueOf(extra.get("guardianId").toString());
            String guardianName = (String) extra.get("guardianName");
            String guardianPhone = extra.get("guardianPhone") != null ? (String) extra.get("guardianPhone") : "";
            String relationship = (String) extra.get("relationship");

            // 创建紧急联系人
            EmergencyContact contact = new EmergencyContact();
            contact.setElderId(notification.getElderId());
            contact.setName(guardianName);
            contact.setPhone(guardianPhone);
            contact.setRelationship(relationship);

            // 检查是否已有主要联系人
            EmergencyContact existingPrimary = emergencyContactService.getContactByElderId(notification.getElderId());
            contact.setIsPrimary(existingPrimary == null ? 1 : 0);

            EmergencyContact saved = emergencyContactService.saveContact(contact);

            // 标记通知为已处理
            notification.setIsHandled(1);
            notification.setIsRead(1);
            elderNotificationMapper.updateById(notification);

            log.info("从通知添加紧急联系人成功 - notificationId: {}, contactId: {}", notificationId, saved.getId());
            return saved;
        } catch (Exception e) {
            log.error("从通知添加紧急联系人失败 - notificationId: {}", notificationId, e);
            throw new RuntimeException("添加紧急联系人失败：" + e.getMessage());
        }
    }

    @Override
    public void updateEmergencyContactPhoneFromNotification(Long elderId, Long notificationId) {
        ElderNotification notification = elderNotificationMapper.selectById(notificationId);
        if (notification == null) {
            throw new BusinessException("通知不存在");
        }
        // 第二道闸：不同归属直接拒，不能拿别人家的通知改别人家的紧急联系人电话
        requireSameElder(elderId, notification.getElderId());
        if (!"phone_update".equals(notification.getNotificationType())) {
            throw new BusinessException("该通知类型不支持更新电话");
        }
        if (notification.getIsHandled() == 1) {
            throw new BusinessException("该通知已处理");
        }

        try {
            Map<String, Object> extra = objectMapper.readValue(notification.getExtraData(), Map.class);
            String guardianName = (String) extra.get("guardianName");
            String newPhone = (String) extra.get("newPhone");

            // 查找老人紧急联系人中匹配该家属姓名的记录，更新电话
            List<EmergencyContact> contacts = emergencyContactService.getContactsByElderId(notification.getElderId());
            boolean updated = false;
            for (EmergencyContact contact : contacts) {
                if (guardianName.equals(contact.getName())) {
                    contact.setPhone(newPhone);
                    emergencyContactService.updateContact(contact);
                    updated = true;
                    log.info("更新紧急联系人电话 - contactId: {}, newPhone: {}", contact.getId(), newPhone);
                }
            }

            if (!updated) {
                log.warn("未找到匹配的紧急联系人 - elderId: {}, guardianName: {}", notification.getElderId(), guardianName);
            }

            // 标记通知为已处理
            notification.setIsHandled(1);
            notification.setIsRead(1);
            elderNotificationMapper.updateById(notification);
        } catch (Exception e) {
            log.error("从通知更新紧急联系人电话失败 - notificationId: {}", notificationId, e);
            throw new RuntimeException("更新电话失败：" + e.getMessage());
        }
    }

    @Override
    public int deleteReadNotifications(Long elderId) {
        LambdaQueryWrapper<ElderNotification> query = new LambdaQueryWrapper<>();
        query.eq(ElderNotification::getElderId, elderId)
                .eq(ElderNotification::getIsRead, 1);
        int count = Math.toIntExact(elderNotificationMapper.selectCount(query));
        elderNotificationMapper.delete(query);
        log.info("删除已读通知 - elderId: {}, count: {}", elderId, count);
        return count;
    }

    private ElderNotificationDTO toDTO(ElderNotification notification) {
        return ElderNotificationDTO.builder()
                .id(notification.getId())
                .elderId(notification.getElderId())
                .notificationType(notification.getNotificationType())
                .title(notification.getTitle())
                .content(notification.getContent())
                .extraData(notification.getExtraData())
                .isRead(notification.getIsRead())
                .isHandled(notification.getIsHandled())
                .createdAt(notification.getCreatedAt())
                .build();
    }
}
