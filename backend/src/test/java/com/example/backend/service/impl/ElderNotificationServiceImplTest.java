package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.backend.mapper.ElderNotificationMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.entity.ElderNotification;
import com.example.backend.service.EmergencyContactService;
import com.example.backend.service.NotificationOutboxService;
import com.example.backend.websocket.WebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 老人端通知服务单测。
 * <p>
 * 只覆盖 {@code markNotificationsHandled}（T6-7）：老人处理掉一条定时提醒后，
 * 要把它推出去的那几条通知也销掉（已读 + 已处理）。
 * <p>
 * 重点在<b>「销的是不是同一件事」</b>：
 * 这条提醒可以有多条通知（首次到点一条、15 分钟催办一条），而老人可能同时挂着好几条提醒。
 * 少销会让红点消不掉，<b>多销则会把别的提醒一起弄没</b>——后者才是真正有害的方向。
 */
@ExtendWith(MockitoExtension.class)
class ElderNotificationServiceImplTest {

    private static final String REMINDER_TYPE = "elder_reminder";

    @Mock private ElderNotificationMapper elderNotificationMapper;
    @Mock private EmergencyContactService emergencyContactService;
    @Mock private UserMapper userMapper;
    @Mock private WebSocketHandler webSocketHandler;
    @Mock private NotificationOutboxService notificationOutboxService;

    private ElderNotificationServiceImpl service;

    /**
     * MyBatis-Plus 的 Lambda 包装器靠「实体 → 列名」缓存工作，平时由扫描 Mapper 建立。
     * 纯单元测试没有 Spring 容器，必须手动初始化，否则一碰包装器就报
     * {@code can not find lambda cache for this entity}。
     */
    @BeforeAll
    static void initMybatisPlusTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, ElderNotification.class);
    }

    @BeforeEach
    void setUp() {
        service = new ElderNotificationServiceImpl(elderNotificationMapper, emergencyContactService,
                userMapper, webSocketHandler, new ObjectMapper(), notificationOutboxService);
    }

    // ── 只销同一提醒的通知 ──────────────────────────────────────────────────

    @Test
    void markNotificationsHandled_只销目标提醒_不误伤reminderId相近的那条() {
        // reminderId 12 与 112：用 LIKE '%12%' 匹配附加数据会把两条一起命中，
        // 凭空销掉老人另一条还没处理的提醒
        when(elderNotificationMapper.selectList(any())).thenReturn(List.of(
                notification(501L, "{\"reminderId\":12,\"content\":\"吃降压药\"}"),
                notification(502L, "{\"reminderId\":112,\"content\":\"吃降压药\"}"),
                notification(503L, "{\"reminderId\":12,\"content\":\"吃降压药\",\"多余键\":true}")));
        when(elderNotificationMapper.update(isNull(), any())).thenReturn(2);

        assertEquals(2, service.markNotificationsHandled(1L, 12L, REMINDER_TYPE));

        assertUpdatedIds("首次到点那条(501)与催办那条(503)都要销，reminderId=112 的(502)不能动",
                List.of(501L, 503L));
    }

    @Test
    void markNotificationsHandled_没有匹配的通知_不执行更新() {
        when(elderNotificationMapper.selectList(any())).thenReturn(List.of(
                notification(501L, "{\"guardianId\":88}")));

        assertEquals(0, service.markNotificationsHandled(1L, 12L, REMINDER_TYPE));

        verify(elderNotificationMapper, never()).update(any(), any());
    }

    @Test
    void markNotificationsHandled_附加数据不是合法JSON_跳过该条而不是整体失败() {
        when(elderNotificationMapper.selectList(any())).thenReturn(List.of(
                notification(501L, "{\"reminderId\":12"),
                notification(502L, null),
                notification(503L, "{\"reminderId\":12}")));
        when(elderNotificationMapper.update(isNull(), any())).thenReturn(1);

        // 附加数据只影响展示层，坏数据不该让「销通知」这件事整体失败
        assertEquals(1, service.markNotificationsHandled(1L, 12L, REMINDER_TYPE));
        assertUpdatedIds("只有 503 的附加数据是合法且匹配的，501 坏、502 空", List.of(503L));
    }

    @Test
    void markNotificationsHandled_参数不全_不查库() {
        assertEquals(0, service.markNotificationsHandled(null, 12L, REMINDER_TYPE));
        assertEquals(0, service.markNotificationsHandled(1L, null, REMINDER_TYPE));
        assertEquals(0, service.markNotificationsHandled(1L, 12L, null));
        assertEquals(0, service.markNotificationsHandled(1L, 12L, "  "));

        verify(elderNotificationMapper, never()).selectList(any());
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    private ElderNotification notification(Long id, String extraData) {
        ElderNotification notification = new ElderNotification();
        notification.setId(id);
        notification.setElderId(1L);
        notification.setNotificationType(REMINDER_TYPE);
        notification.setExtraData(extraData);
        notification.setIsRead(0);
        notification.setIsHandled(0);
        return notification;
    }

    /** 抓取这次 UPDATE 的包装器；没发生 UPDATE 时 verify 会直接失败（那本身就是要断言的事） */
    @SuppressWarnings("unchecked")
    private AbstractWrapper<?, ?, ?> capturedUpdate() {
        ArgumentCaptor<Wrapper<ElderNotification>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(elderNotificationMapper).update(isNull(), captor.capture());
        AbstractWrapper<?, ?, ?> wrapper = (AbstractWrapper<?, ?, ?>) captor.getValue();
        // ⚠️ 这一行必须留着：MyBatis-Plus 的条件参数是「渲染 SQL 段时」才写进参数表的，
        // in() 生成的是个懒求值的闭包。不先渲染一次，paramNameValuePairs 里就只有 set() 的那两个值，
        // 看起来像"条件压根没带上 id"——会把人引向完全错误的方向。
        wrapper.getSqlSegment();
        return wrapper;
    }

    /**
     * 断言这次 UPDATE 实际作用于哪些通知。
     * <p>
     * Lambda 包装器不暴露 id 列表，但渲染后条件里的字面值都会进参数表，
     * 把其中的 Long 捞出来就是 {@code id IN (...)} 的内容。
     * （{@code set(is_read=1)} 那两个值存的是 Integer，不会被误捞。）
     */
    private void assertUpdatedIds(String caseName, List<Long> expected) {
        Map<String, Object> params = capturedUpdate().getParamNameValuePairs();
        List<Long> actual = params.values().stream()
                .filter(Long.class::isInstance)
                .map(Long.class::cast)
                .sorted()
                .toList();
        // 失败消息里带上整张参数表，省得对着空数组猜
        assertEquals(expected, actual, caseName + " —— 参数表: " + params);
    }
}
