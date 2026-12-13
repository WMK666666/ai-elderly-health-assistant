package com.example.backend.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.mapper.GuardianElderRelationMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.entity.GuardianElderRelation;
import com.example.backend.model.entity.SysUser;
import com.example.backend.model.enums.RelationStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 把一件事告诉老人的<b>所有</b>家属 —— 两条提醒时间线共用的唯一出口。
 *
 * <p><b>为什么要抽出来</b>：用药日历那条线（{@code ProgressiveReminderServiceImpl.notifyFamily}）
 * 从第一天起就有这段"查在册家属 → 逐个发短信 → 单条失败不影响别人"的代码，
 * 2026-09-23 给定时提醒那条线补「超时 15 分钟通知家属」时，如果照抄一份，
 * 以后"家属范围"改一次（比如支持多个监护人、或者加一个免打扰开关）就得记得改两处 ——
 * 这个项目已经在"两处各写一遍"上栽过好几次（见 {@code AiToolServiceImpl#matchTodayDoses} 的注释）。
 *
 * <p><b>两个刻意的行为</b>：
 * <ul>
 *   <li>单个家属发失败只记日志、不往外抛：一位家属手机号是脏数据，不该让其他家属也收不到，
 *       更不该把"今天这顿药没吃"这件事整体回滚成失败；</li>
 *   <li>查不到家属就直接返回 0，不报错：没有家属的老人本来就不该有任何提示。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GuardianAlertNotifier {

    private final GuardianElderRelationMapper guardianElderRelationMapper;
    private final UserMapper userMapper;
    private final SmsNotificationService smsNotificationService;

    /**
     * 给这位老人的每一位在册家属各发一条通知。
     *
     * @param elderId   老人的用户 id（{@code sys_user.id}）
     * @param eventType {@link com.example.backend.model.enums.EventType} 的 code
     * @param message   短信正文（已经拼好的整句）
     * @return 成功发出的条数（只用于日志与测试断言）
     */
    public int notifyAll(Long elderId, String eventType, String message) {
        return notifyAll(elderId, eventType, message, null, null);
    }

    /**
     * 带「动作锚点」的版本：把"这条通知说的是哪一顿 / 哪一条"一起发给家属端。
     *
     * <p>家属端靠它在家属收到的那条漏服通知上长一颗「老人已经补服」按钮；
     * 没有锚点，按钮就无从知道该补哪一行。三参版本内部调的就是它。</p>
     *
     * @param refType 关联对象类型：plan（用药计划的一顿）/ reminder（一次性提醒）
     * @param refId   关联对象主键
     */
    public int notifyAll(Long elderId, String eventType, String message, String refType, Long refId) {
        if (elderId == null || message == null || message.isBlank()) {
            return 0;
        }

        LambdaQueryWrapper<GuardianElderRelation> relationQuery = new LambdaQueryWrapper<>();
        relationQuery.eq(GuardianElderRelation::getElderId, elderId)
                .eq(GuardianElderRelation::getStatus, RelationStatus.ACTIVE.getCode());
        List<GuardianElderRelation> relations = guardianElderRelationMapper.selectList(relationQuery);
        if (relations == null || relations.isEmpty()) {
            log.debug("老人没有在册家属，无需通知 - elderId: {}", elderId);
            return 0;
        }

        int sent = 0;
        for (GuardianElderRelation relation : relations) {
            SysUser guardian = userMapper.selectById(relation.getGuardianId());
            String phone = guardian != null ? guardian.getPhone() : "";
            try {
                smsNotificationService.sendNotification(
                        relation.getGuardianId(), elderId, eventType, message, phone, refType, refId);
                sent++;
            } catch (Exception e) {
                log.error("通知家属失败 - guardianId: {}, elderId: {}",
                        relation.getGuardianId(), elderId, e);
            }
        }
        return sent;
    }

    /**
     * 老人的姓名，用于短信正文；查不到时返回「老人」。
     * <p>
     * 宁可写成「老人今日…」也不写成「null今日…」：这条短信是要发到儿女手机上的。
     */
    public String elderName(Long elderId) {
        if (elderId == null) {
            return "老人";
        }
        SysUser elder = userMapper.selectById(elderId);
        return elder != null && elder.getRealName() != null && !elder.getRealName().isBlank()
                ? elder.getRealName() : "老人";
    }
}
