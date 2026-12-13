package com.example.backend.task;

import com.example.backend.config.ScheduledLock;
import com.example.backend.config.ScheduledLock.DistributedTaskLock;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.UserMedicineBox;
import com.example.backend.service.PlanService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 0 点复制（把昨天的用药日历滚成今天）与「同一味药只有一份日程」的口径（少爷 2026-09-26）。
 *
 * <p>钉住两件事，两件都是「同名多盒 + 上一盒吃光自动换盒」引出来的真会发生的错：
 * <ol>
 *   <li><b>判重按「药」不按「盒」</b>。同名多盒在日历上共用一份日程，今天那几行可能已经
 *       改挂到另一盒（上一盒吃光）。这时若还按 {@code box_item_id} 比，会把
 *       「今天已经排过这一味药」误判成「今天还没排」，于是又复制一份 ——
 *       <b>同一顿出现两行</b>，正是这次要修掉的那个重复。</li>
 *   <li><b>复制出来的行挂「此刻在服的那一盒」</b>。否则昨晚吃光的那盒会一直被扣：
 *       库存扣不动（那盒已经是 0，{@code deductInventory} 返回 0 行就静默返回），
 *       日历也永远不切到下一盒 —— 提醒照响，药却永远记不上。</li>
 * </ol>
 *
 * <p>为什么纯单测而不连库：这两条判断都在「哪一行该不该跳过 / 新行挂哪一盒」这一个岔口上，
 * 造数连库反而看不出是判重口径错了还是数据本来就不对。
 *
 * <p>⚠️ {@code DistributedTaskLock} 是 {@code final} 类，Mockito 4.x 默认的 subclass
 * mock maker 造不出它的 mock ⇒ 这里用**真实实例**（喂一个假的 StringRedisTemplate）。
 */
@ExtendWith(MockitoExtension.class)
class NextDayPlanCopyTest {

    private static final Long USER_ID = 1L;
    private static final Long DRUG_ID = 77L;
    /** 先开封、昨天还在吃的那一盒 */
    private static final Long BOX_ID = 100L;
    /** 后买的、接下来接手的那一盒 */
    private static final Long BOX_ID_SECOND = 200L;

    @Mock private UserMedicineBoxMapper userMedicineBoxMapper;
    @Mock private MedicationPlanMapper medicationPlanMapper;
    @Mock private PlanService planService;
    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOperations;

    private ScheduledTask scheduledTask;

    private final LocalDate today = LocalDate.now(BUSINESS_ZONE);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // 让分布式锁真的能拿到（拿不到就 return，后面什么都不查，用例会假绿）
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

        ScheduledTask task = new ScheduledTask();
        ReflectionTestUtils.setField(task, "userMedicineBoxMapper", userMedicineBoxMapper);
        ReflectionTestUtils.setField(task, "medicationPlanMapper", medicationPlanMapper);
        ReflectionTestUtils.setField(task, "planService", planService);
        ReflectionTestUtils.setField(task, "distributedTaskLock",
                new ScheduledLock().distributedTaskLock(redisTemplate));
        this.scheduledTask = task;
    }

    @Test
    void 今天已经排过这一味药_哪怕改挂了另一盒_也不再复制一份() {
        when(medicationPlanMapper.selectList(any())).thenReturn(
                List.of(yesterdayPlan(BOX_ID)),        // 昨天那行挂在第一盒
                List.of(todayPlan(BOX_ID_SECOND)));    // 今天已经有一行，刚改挂到第二盒

        scheduledTask.generateNextDayMedicationPlan();

        verify(medicationPlanMapper, times(0)).insert(any());
    }

    @Test
    void 昨天那盒吃光了_今天的行改挂下一盒() {
        when(medicationPlanMapper.selectList(any())).thenReturn(
                List.of(yesterdayPlan(BOX_ID)),
                List.of());                            // 今天还没有任何行
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(activeBox(BOX_ID));
        when(planService.resolveServingBoxId(USER_ID, DRUG_ID)).thenReturn(BOX_ID_SECOND);

        scheduledTask.generateNextDayMedicationPlan();

        ArgumentCaptor<MedicationPlan> captor = ArgumentCaptor.forClass(MedicationPlan.class);
        verify(medicationPlanMapper).insert(captor.capture());
        assertEquals(BOX_ID_SECOND, captor.getValue().getBoxItemId(),
                "昨晚那盒已经吃光，今天的行要从下一盒扣（先开先吃）——"
                        + "否则今天照样去扣一盒空的，库存一条不扣，日历也永远不切过去。");
    }

    @Test
    void 查不到在服的盒_退回昨天那盒_与改动前一致() {
        when(medicationPlanMapper.selectList(any())).thenReturn(
                List.of(yesterdayPlan(BOX_ID)),
                List.of());
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(activeBox(BOX_ID));
        when(planService.resolveServingBoxId(USER_ID, DRUG_ID)).thenReturn(null);

        scheduledTask.generateNextDayMedicationPlan();

        ArgumentCaptor<MedicationPlan> captor = ArgumentCaptor.forClass(MedicationPlan.class);
        verify(medicationPlanMapper).insert(captor.capture());
        assertEquals(BOX_ID, captor.getValue().getBoxItemId(),
                "这一味药暂时没有可用的盒（都停了/都空了）→ 退回昨天那盒，"
                        + "不能因为查不到就写个 null 进去（行会变成「没有归属」，扣库存无处可扣）。");
    }

    // ── 造数 ────────────────────────────────────────────────────────────────

    private MedicationPlan yesterdayPlan(Long boxItemId) {
        MedicationPlan plan = new MedicationPlan();
        plan.setId(500L);
        plan.setUserId(USER_ID);
        plan.setDrugId(DRUG_ID);
        plan.setBoxItemId(boxItemId);
        plan.setPlanDate(today.minusDays(1));
        plan.setTimeSlot("morning");
        plan.setDosageAtTime("1片");
        plan.setStatus(MedicationPlan.Status.TAKEN.getCode());
        return plan;
    }

    private MedicationPlan todayPlan(Long boxItemId) {
        MedicationPlan plan = new MedicationPlan();
        plan.setId(501L);
        plan.setUserId(USER_ID);
        plan.setDrugId(DRUG_ID);
        plan.setBoxItemId(boxItemId);
        plan.setPlanDate(today);
        plan.setTimeSlot("morning");
        plan.setDosageAtTime("1片");
        plan.setStatus(MedicationPlan.Status.PENDING.getCode());
        return plan;
    }

    /** 在服的一盒：有效、已开始、天天吃 */
    private UserMedicineBox activeBox(Long id) {
        UserMedicineBox item = new UserMedicineBox();
        item.setId(id);
        item.setUserId(USER_ID);
        item.setDrugId(DRUG_ID);
        item.setStatus(UserMedicineBox.Status.ACTIVE.getCode());
        item.setStartDate(today.minusDays(5));
        item.setFrequency("每日一次");
        item.setRemainingQuantity(new BigDecimal("5"));
        return item;
    }
}
