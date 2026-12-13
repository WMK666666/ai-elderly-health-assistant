package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.conditions.update.Update;
import com.example.backend.common.BusinessException;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.MedicationLogMapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.ReminderLogMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.entity.MedicationPlan;
import com.example.backend.model.entity.UserMedicineBox;
import com.example.backend.service.ReminderLineService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 「加入用药日历」把「从哪天吃到哪天」接进来之后的行为（2026-09-23 少爷口径）。
 *
 * <p>钉住三件事，每件都对应一个真会发生的错：
 * <ol>
 *   <li><b>两个日期要写回药箱</b>。它们决定 0 点复制、按历史补今天、间隔服药数格子、
 *       以及「同名多盒哪盒在吃」——写了日历不改药箱，两处就会各说各话。</li>
 *   <li><b>整段区间要一次铺出来</b>。只排一天的话，「未来才开始吃」和「两天吃一次」
 *       这两种情形永远开不了头：0 点复制只捞<b>前一天</b>的行当模板，
 *       前一天没有行，这一盒就静默停摆（老人只会觉得「提醒怎么不响了」）。</li>
 *   <li><b>铺的时候要守全项目那几条口径</b>：间隔服药跳格子、不超过有效期、
 *       已有的行不重铺（老人今天已经服过的那几顿不能被盖掉）。</li>
 * </ol>
 *
 * <p>为什么用纯单测而不是连库：要验的是「铺了哪些天、有没有越界」，这些判断全是纯函数
 * （{@code dueOn} 与区间取小），造数连库反而看不出来。
 */
@ExtendWith(MockitoExtension.class)
class PlanAddFromBoxTest {

    private static final Long USER_ID = 1L;
    private static final Long DRUG_ID = 77L;
    private static final Long BOX_ID = 100L;
    /** 同一味药（同 DRUG_ID）的**第二盒**：药箱里是另一盒库存，日历上却是同一份日程 */
    private static final Long BOX_ID_SECOND = 200L;

    @Mock private MedicationPlanMapper medicationPlanMapper;
    @Mock private MedicationLogMapper medicationLogMapper;
    @Mock private ReminderLogMapper reminderLogMapper;
    @Mock private DrugBaseMapper drugBaseMapper;
    @Mock private UserMedicineBoxMapper userMedicineBoxMapper;
    @Mock private UserMapper userMapper;
    /** 一周用药记录里的「用药提醒」那一行（2026-09-25 两线分开）—— 本类用例走不到它，只需占位 */
    @Mock private ReminderLineService reminderLineService;

    private PlanServiceImpl planService;

    /** 业务上的「今天」取北京时间：容器在 UTC，裸用 now() 会在北京时间 0~8 点差一天 */
    private final LocalDate today = LocalDate.now(BUSINESS_ZONE);

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, MedicationPlan.class);
        TableInfoHelper.initTableInfo(assistant, UserMedicineBox.class);
    }

    @BeforeEach
    void setUp() {
        planService = new PlanServiceImpl(medicationPlanMapper, medicationLogMapper, reminderLogMapper,
                drugBaseMapper, userMedicineBoxMapper, userMapper, reminderLineService);
    }

    // ── ① 两个日期写回药箱 ──────────────────────────────────────────────────

    @Test
    void 加入日历_把开始与结束日期写回药箱() {
        UserMedicineBox box = box("每日一次", null, null);
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        addToPlan(BOX_ID, List.of("morning"),
                today, today.plusDays(6));

        assertEquals(today, box.getStartDate(),
                "开始服药日期要落到药箱上：0 点复制、缺药预警、间隔服药的格子原点全读这一列");
        assertEquals(today.plusDays(6), box.getEndDate(),
                "结束服药日期同理——不写回药箱，过了这天 0 点复制照样天天给他排");
        verify(userMedicineBoxMapper).updateById(box);
    }

    @Test
    void 加入日历_把频率与用量写回药箱() {
        UserMedicineBox box = box("每日一次", null, null);
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        addToPlan(BOX_ID, List.of("morning", "evening"),
                today, today.plusDays(6), "每日两次", "2片");

        assertEquals("每日两次", box.getFrequency(),
                "频率要写回药箱：0 点复制的「今天该不该吃」、缺药预警、家属周报全读这一列");
        assertEquals("2片", box.getDosage(), "用量也要写回：日历行上的「每次几片」与库存扣减按它算");
        verify(userMedicineBoxMapper).updateById(box);
    }

    @Test
    void 加入日历_这次没说怎么吃就不动药箱里的频率与用量() {
        UserMedicineBox box = box("每日两次", null, null);
        box.setDosage("1片");
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        // 老人只改了「吃到哪天」，没提怎么吃 —— 这时他上次说过的吃法必须留着。
        // 若把空参数当"清空"写回去，药箱会变成"一天几顿不知道"，
        // 0 点复制的间隔服药判断跟着失效（两天吃一次会退化成天天吃）
        addToPlan(BOX_ID, List.of("morning", "evening"),
                today, today.plusDays(6), null, "   ");

        assertEquals("每日两次", box.getFrequency(), "空 = 这次没说，不该把上次的吃法清掉");
        assertEquals("1片", box.getDosage(), "空白串也算没说，不该把用量写成空白");
    }

    @Test
    void 加入日历_频率改成一天两次_后面每天都要铺两顿() {
        UserMedicineBox box = box("每日一次", null, null);
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        addToPlan(BOX_ID, List.of("morning", "evening"),
                today, today.plusDays(3), "每日两次", null);

        assertEquals("每日两次", box.getFrequency(), "频率得先落到药箱上");
        List<MedicationPlan> inserted = capturedInserts();
        assertEquals(4 * 2, inserted.size(),
                "频率先写回、再铺行：铺的时候读的就是新频率，4 天要铺出 8 顿 —— "
                        + "顺序反了就会照旧吃法铺成一天一顿，而药箱里写着一天两次");
        List<String> slots = inserted.stream().map(MedicationPlan::getTimeSlot)
                .collect(Collectors.toList());
        assertTrue(slots.contains("morning") && slots.contains("evening"),
                "两个时段都要铺到，实际：" + slots);
    }

    // ── ② 整段铺出来 ────────────────────────────────────────────────────────

    @Test
    void 加入日历_区间内每天都铺_顿数等于天数乘时段数() {
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box("每日三次", null, null));
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        addToPlan(BOX_ID,
                List.of("morning", "noon", "evening"), today, today.plusDays(6));

        List<MedicationPlan> inserted = capturedInserts();
        assertEquals(7 * 3, inserted.size(),
                "7 天 × 3 顿要一次铺全——只排今天的话，明天以后的行没人当模板，整盒药静默停摆");
        assertTrue(inserted.stream().allMatch(p -> MedicationPlan.Status.PENDING.getCode()
                        .equals(p.getStatus())),
                "铺出来的都该是「还没服」");
        assertEquals(7, inserted.stream().map(MedicationPlan::getPlanDate).distinct().count());
    }

    @Test
    void 加入日历_开始日在未来_从那天起铺_今天到前一天一行不铺() {
        LocalDate start = today.plusDays(3);
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box("每日一次", null, null));
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        addToPlan(BOX_ID, List.of("morning"),
                start, today.plusDays(5));

        List<MedicationPlan> inserted = capturedInserts();
        assertEquals(3, inserted.size(), "开始日到结束日一共三天，每天都该有一顿");
        assertTrue(inserted.stream().allMatch(p -> !p.getPlanDate().isBefore(start)),
                "开始日之前的这几天不该有行——他今天还没开始吃");
    }

    @Test
    void 加入日历_结束日没说_只铺开始那天_之后靠0点复制() {
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box("每日一次", null, null));
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        addToPlan(BOX_ID, List.of("morning"), today, null);

        List<MedicationPlan> inserted = capturedInserts();
        assertEquals(1, inserted.size(),
                "没说吃到哪天就不能替他编一个疗程长度——编出来的数字会被 0 点复制当成真的，到点把药停了");
        assertEquals(today, inserted.get(0).getPlanDate());
    }

    // ── ③ 铺的时候守口径 ────────────────────────────────────────────────────

    @Test
    void 加入日历_两天吃一次_只铺该吃的那些天() {
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box("两天吃一次", null, null));
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        addToPlan(BOX_ID, List.of("morning"),
                today, today.plusDays(6));

        List<MedicationPlan> inserted = capturedInserts();
        assertEquals(4, inserted.size(),
                "第 1/3/5/7 天该吃、中间那三天不吃。这一条同时是「链头」那个坑的证据："
                        + "不预铺的话，第一个「不该吃」的日子一到，0 点复制就再也捞不到模板了");
        List<LocalDate> dates = inserted.stream().map(MedicationPlan::getPlanDate)
                .collect(Collectors.toList());
        assertEquals(List.of(today, today.plusDays(2), today.plusDays(4), today.plusDays(6)), dates);
    }

    @Test
    void 加入日历_结束日晚于有效期_只铺到有效期为止() {
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box("每日一次", today.plusDays(2), null));
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        addToPlan(BOX_ID, List.of("morning"),
                today, today.plusDays(30));

        assertEquals(3, capturedInserts().size(),
                "不给过期药排日程是全项目统一口径。铺行是新加的一处，不能是唯一漏掉的那一处");
    }

    @Test
    void 加入日历_同一天同一时段已经有行_不重铺() {
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box("每日两次", null, null));
        MedicationPlan already = new MedicationPlan();
        already.setUserId(USER_ID);
        already.setBoxItemId(BOX_ID);
        already.setPlanDate(today);
        already.setTimeSlot("morning");
        already.setStatus(MedicationPlan.Status.TAKEN.getCode());
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of(already));

        addToPlan(BOX_ID, List.of("morning", "evening"),
                today, today);

        List<MedicationPlan> inserted = capturedInserts();
        assertEquals(1, inserted.size(),
                "今天早上那顿他已经服过了，再插一行 pending 等于同一顿催两次、还可能多扣一次库存");
        assertEquals("evening", inserted.get(0).getTimeSlot());
    }

    @Test
    void 加入日历_同样的入参再点一次_一行都不重铺() {
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box("每日两次", null, null));
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of(
                plan(today, "morning"), plan(today, "evening"),
                plan(today.plusDays(1), "morning"), plan(today.plusDays(1), "evening")));

        addToPlan(BOX_ID, List.of("morning", "evening"),
                today, today.plusDays(1));

        verify(medicationPlanMapper, times(0)).insert(any());

        // 清理只针对「明天及以后、且这次没勾的时段 / 落在新区间之外的」，
        // 而不是"整段删了重铺"：这里的删除是软删，整段删会把整个疗程标一遍 deleted，
        // 一周视图又连软删的行一起查 —— 老人会看到同一顿并排出现两遍
        String sql = capturedDeleteSql();
        assertTrue(sql.contains("plan_date") && sql.contains("time_slot"),
                "清理条件要落到具体的日子与时段上。实际: " + sql);
    }

    @Test
    void 加入日历_结束日早于开始日_明确报错且一行都不写() {
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box("每日一次", null, null));

        assertThrows(BusinessException.class, () -> addToPlan(BOX_ID, List.of("morning"), today.plusDays(5), today));

        verify(medicationPlanMapper, times(0)).insert(any());
        verify(userMedicineBoxMapper, times(0)).updateById(any());
    }

    @Test
    void 加入日历_没选时段_不排也不报错() {
        addToPlan(BOX_ID, List.of(), today, today.plusDays(6));

        verify(medicationPlanMapper, times(0)).insert(any());
        verify(userMedicineBoxMapper, times(0)).selectById(any());
    }

    // ── ④ 改吃法：不能留下按旧吃法铺好的未来 ────────────────────────────────

    @Test
    void 改吃法重排_从明天起重铺到疗程结束_而不是只重排明天() {
        LocalDate tomorrow = today.plusDays(1);
        UserMedicineBox box = box("每日一次", null, today.plusDays(3));
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());
        when(medicationPlanMapper.delete(any())).thenReturn(3);

        planService.reschedulePlanForDate(USER_ID, BOX_ID, tomorrow, List.of("morning"));

        assertTrue(capturedDeleteSql().contains("plan_date"),
                "按日期区间清：光清明天一天，后天往后还是旧吃法铺的行，"
                        + "老人看到的是「改了白改：一天三次到后天又自己长回来了」");

        List<MedicationPlan> inserted = capturedInserts();
        assertEquals(3, inserted.size(),
                "明天起共三天（明天、后天、大后天）都要按新吃法重建");
        assertTrue(inserted.stream().allMatch(p -> !p.getPlanDate().isBefore(tomorrow)));
    }

    @Test
    void 改吃法重排_疗程已经过完_清掉旧行但不再新建() {
        LocalDate tomorrow = today.plusDays(1);
        when(userMedicineBoxMapper.selectById(BOX_ID))
                .thenReturn(box("每日一次", null, today.minusDays(1)));
        when(medicationPlanMapper.delete(any())).thenReturn(2);

        planService.reschedulePlanForDate(USER_ID, BOX_ID, tomorrow, List.of("morning"));

        verify(medicationPlanMapper, times(0)).insert(any());
    }

    // ── ⑤ 改吃法：按旧吃法铺的未来行，相位变了也要清（#47）────────────────

    @Test
    void 加入日历_频率改成两天吃一次_明天那行要被清掉() {
        LocalDate tomorrow = today.plusDays(1);
        UserMedicineBox box = box("两天吃一次", null, today.plusDays(6));
        box.setStartDate(today);
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box);

        // 库里躺着的这一行，是上一版「天天吃」时铺出来的：按新频率，明天（第 1 格）本不该吃
        MedicationPlan staleRow = plan(tomorrow, "morning");
        staleRow.setId(999L);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of(staleRow));

        addToPlan(BOX_ID, List.of("morning"),
                today, today.plusDays(6), "两天吃一次", null);

        verify(medicationPlanMapper).deleteById(999L);

        List<LocalDate> dates = capturedInserts().stream()
                .map(MedicationPlan::getPlanDate).distinct().collect(Collectors.toList());
        assertTrue(dates.stream().noneMatch(tomorrow::equals),
                "明天不该吃，就不能又铺回来。实际：" + dates);
        assertTrue(dates.contains(today) && dates.contains(today.plusDays(2)),
                "该吃的格子（第 0/2 格）照旧要铺。实际：" + dates);
    }

    @Test
    void 加入日历_天天吃的药没有相位这回事_一行都不清() {
        when(userMedicineBoxMapper.selectById(BOX_ID))
                .thenReturn(box("每日两次", null, today.plusDays(3)));
        MedicationPlan existing = plan(today.plusDays(1), "morning");
        existing.setId(999L);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of(existing));

        addToPlan(BOX_ID, List.of("morning", "evening"),
                today, today.plusDays(3), "每日两次", null);

        verify(medicationPlanMapper, times(0)).deleteById(any());
    }

    // ── ⑥ 同一味药的多盒，在日历上共用一份日程（少爷 2026-09-26 拍板）────────
    //
    //  药箱层：A、B、C 是几盒**各自算有效期**的库存（AI 靠这个判"哪盒快过期"）；
    //  日历层：同一个 drug_id 只有一份日程 —— 后填的那盒不算"新建一份日程"，而是"改这一份"。
    //  扣库存按行上挂的 box_item_id 走，所以"挂哪一盒"才是这套语义的落点。

    @Test
    void 同名第二盒填进来_同一顿不新增行_只把用量改成新的() {
        UserMedicineBox secondBox = boxWithId(BOX_ID_SECOND, "2片", new BigDecimal("30"));
        when(userMedicineBoxMapper.selectById(BOX_ID_SECOND)).thenReturn(secondBox);
        // 第一盒（BOX_ID）已经把这 7 天每天早上那一格占住了，那几行仍挂在第一盒上
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of(
                plan(today, "morning"), plan(today.plusDays(1), "morning"),
                plan(today.plusDays(2), "morning"), plan(today.plusDays(3), "morning"),
                plan(today.plusDays(4), "morning"), plan(today.plusDays(5), "morning"),
                plan(today.plusDays(6), "morning")));

        addToPlan(BOX_ID_SECOND, List.of("morning"),
                today, today.plusDays(6), "每日一次", "2片");

        verify(medicationPlanMapper, times(0)).insert(any());

        String sql = capturedUpdateSql();
        assertTrue(sql.contains("dosage_at_time"),
                "用量要按这次填进来的吃法改成 2 片。实际: " + sql);
        assertTrue(sql.contains("drug_id"),
                "改的范围是「这一味药」跨盒收敛，不是只有新盒自己那几行。实际: " + sql);
        assertTrue(!sql.contains("box_item_id"),
                "覆盖只改吃法、不重挂盒（乙方案）：行仍挂在先开封那盒上，等它吃光再自动换。实际: " + sql);
    }

    @Test
    void 覆盖只动明天及以后_今天那几顿一行不碰() {
        UserMedicineBox secondBox = boxWithId(BOX_ID_SECOND, "2片", new BigDecimal("30"));
        when(userMedicineBoxMapper.selectById(BOX_ID_SECOND)).thenReturn(secondBox);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        addToPlan(BOX_ID_SECOND, List.of("morning"),
                today, today.plusDays(6), "每日一次", "2片");

        String sql = capturedUpdateSql();
        assertTrue(sql.contains(today.plusDays(1).toString()),
                "覆盖的起点是明天。实际: " + sql);
        assertTrue(!sql.contains(today.toString()),
                "今天那顿可能已经吃过，改它就等于篡改已经发生的事。实际: " + sql);
    }

    @Test
    void 这盒吃光_明天及以后的行自动改挂下一盒() {
        UserMedicineBox usedUp = boxWithId(BOX_ID, "1片", BigDecimal.ZERO);
        UserMedicineBox nextBox = boxWithId(BOX_ID_SECOND, "1片", new BigDecimal("30"));
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(usedUp);
        // 扣完之后库里还能查到「在服」的只剩下一盒：用完那盒剩 0，被 onlyUnfinished 挡在查询之外
        when(userMedicineBoxMapper.selectList(any())).thenReturn(List.of(nextBox));
        when(userMedicineBoxMapper.deductInventory(eq(BOX_ID), any())).thenReturn(1);

        planService.deductInventory(BOX_ID, "1片");

        String sql = capturedUpdateSql();
        assertTrue(sql.contains("box_item_id"),
                "这一盒吃光了，明天起的行要改挂下一盒，否则明天照样去扣一盒空的。实际: " + sql);
        assertTrue(sql.contains(String.valueOf(BOX_ID_SECOND)),
                "接手的是「下一个在服的那盒」。实际: " + sql);
        assertTrue(sql.contains(today.plusDays(1).toString()),
                "只动明天及以后：今天的行留着，撤销（我吃错了）才能把用量精确还回原来那一盒。实际: " + sql);
    }

    @Test
    void 认不出药品库的药_退回按盒判重_不跨盒硬并() {
        UserMedicineBox unknown = box("每日一次", null, null);
        unknown.setDrugId(null);
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(unknown);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        addToPlan(BOX_ID, List.of("morning"), today, today);

        String sql = capturedSelectSql();
        assertTrue(sql.contains("box_item_id"),
                "没有 drug_id 就没有可共享的身份，只能按盒收敛——凭名字硬并等于替老人"
                        + "决定两样东西是一回事。实际: " + sql);
    }

    // ── ⑦ 「覆盖」是整份：止日 / 时段也一起覆盖（少爷 2026-09-26 当面认可）────
    //
    //  他原话：「例二完全合理」—— 即「填 B 盒时止日只填到 9/30，就会把这一味药
    //  10/1 以后的日程一起撤掉」。这一节把这句话钉住：以后谁想把这几条清理条件
    //  「顺手」放宽成"只覆盖这一段"，都会在这里变红。

    @Test
    void 覆盖是整份_止日填短了_止日之后还没服的行会被清掉() {
        UserMedicineBox secondBox = boxWithId(BOX_ID_SECOND, "2片", new BigDecimal("30"));
        when(userMedicineBoxMapper.selectById(BOX_ID_SECOND)).thenReturn(secondBox);
        // 这一味药原来排到了 10 天后；这次只填到 +2 天
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of(
                plan(today.plusDays(3), "morning"), plan(today.plusDays(10), "morning")));

        addToPlan(BOX_ID_SECOND, List.of("morning"),
                today, today.plusDays(2), "每日一次", "2片");

        String sql = capturedDeleteSql();
        assertTrue(sql.contains("plan_date") && sql.contains(today.plusDays(2).toString()),
                "止日（+2 天）之后、还没服的那几行要一起清掉 —— 日历上只有一份日程，"
                        + "这次填的就是它的全貌，不是「只覆盖这一段」。实际: " + sql);
    }

    @Test
    void 覆盖是整份_这次没勾的时段_那几顿会被清掉() {
        UserMedicineBox secondBox = boxWithId(BOX_ID_SECOND, "2片", new BigDecimal("30"));
        when(userMedicineBoxMapper.selectById(BOX_ID_SECOND)).thenReturn(secondBox);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        // 原来早晚各一次；这次只勾早上
        addToPlan(BOX_ID_SECOND, List.of("morning"),
                today, today.plusDays(6), "每日一次", "2片");

        String sql = capturedDeleteSql();
        assertTrue(sql.contains("time_slot"),
                "这次没勾的时段要清掉：不该出现「晚上继续扣 A、早上扣 B」——"
                        + "哪几顿也是这一份日程的一部分。实际: " + sql);
    }

    // ── ⑧ 「开始」的两个口子（少爷 2026-09-26 真机实测挖出，当天拍板）──────────
    //
    //  老人上午 10 点加「早上吃」的药，原来会把「今天早上」那行铺出来 —— 而它在系统里
    //  的催办点是 08:15，早过了。漏服扫描每分钟跑一次，判据就是「今天 + 还没服 + 过了
    //  催办点」⇒ 当场判「他今天早上没吃药」并通知家属。他 10 点才把药加进来，
    //  早上那顿根本不存在。
    //
    //  另一头：他 10 点改口「改成明天开始吃」，原来清理范围的下限写死为「明天」，
    //  今天就永远在射程外 —— 今天那一行照旧提醒、照旧被判漏服。
    //
    //  两条的规则是同一条：**今天这一天的时段，只认「还没过催办点」的那些。**
    //  已过点的留着走完漏服判定（他早上确实该吃，不能因为后来改口就当没发生）；
    //  还没到点的才按他新说的算。
    //
    //  ⚠️ 「现在几点」由包级入口显式传进来。自己取系统钟的话，这几支就只能测出
    //     "当前钟点恰好成立"的那种结果，换个钟点跑就红，等于没测。

    @Test
    void 今天已经过了催办点的时段_不铺这一行() {
        UserMedicineBox box = box("每日两次", null, null);
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        // 上午 10:00：早上（催办点 08:15）已过，中午（12:15）还没到
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(10, 0));
        addToPlan(BOX_ID, List.of("morning", "noon"),
                today, today.plusDays(1), "每日两次", "1片", now);

        List<MedicationPlan> inserted = capturedInserts();
        assertTrue(inserted.stream().noneMatch(p -> today.equals(p.getPlanDate())
                        && "morning".equals(p.getTimeSlot())),
                "今天早上这顿已经过了催办点，铺出来就会立刻被判漏服、还通知家属 —— "
                        + "而他 10 点才把药加进来，早上那顿根本不存在。实际铺了：" + inserted);
        assertTrue(inserted.stream().anyMatch(p -> today.equals(p.getPlanDate())
                        && "noon".equals(p.getTimeSlot())),
                "还没到点的中午照铺（他 10 点加的药，中午那顿是真要吃）。实际铺了：" + inserted);
        assertEquals(2, inserted.stream().filter(p -> today.plusDays(1).equals(p.getPlanDate())).count(),
                "明天两顿都要铺。实际铺了：" + inserted);
    }

    @Test
    void 清早加入日历_今天四顿一顿都不挡() {
        UserMedicineBox box = box("每日一次", null, null);
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of());

        // 00:30：四个时段都还没到催办点 → 一顿都不该被挡
        // （防的是「顺手把正常情况也挡掉」：0 点复制出来的行都在这条路上）
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(0, 30));
        addToPlan(BOX_ID,
                List.of("morning", "noon", "evening", "before_bed"),
                today, today, "每日一次", "1片", now);

        assertEquals(4, capturedInserts().size(),
                "清早加日历，今天四顿照铺 —— 挡住它们就等于这一盒今天没有提醒。");
    }

    @Test
    void 今天已经过了催办点的行_改口时不清它() {
        UserMedicineBox box = box("每日两次", null, null);
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of(plan(today, "morning")));

        // 10:00 改口只勾「中午」：早上那顿已过催办点 → 不进清理范围
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(10, 0));
        addToPlan(BOX_ID, List.of("noon"),
                today, today.plusDays(6), "每日两次", "1片", now);

        String sql = capturedDeleteSql();
        assertTrue(sql.contains("time_slot") && sql.contains("morning"),
                "今天早上（已过催办点）不能进清理范围：他早上确实该吃，不能因为他 10 点改了口"
                        + "就当没发生 —— 留着让它走完漏服判定、照常通知家属"
                        + "（「漏告知远比多告知严重」这条底线）。实际: " + sql);
    }

    @Test
    void 改成明天开始_今天还没到点的行要被清掉() {
        UserMedicineBox box = box("每日两次", null, null);
        when(userMedicineBoxMapper.selectById(BOX_ID)).thenReturn(box);
        when(medicationPlanMapper.selectList(any())).thenReturn(List.of(plan(today, "evening")));

        // 10:00 改口「改成明天开始吃」：今晚（催办点 18:15，还没到）那顿不该再催
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(10, 0));
        addToPlan(BOX_ID, List.of("morning"),
                today.plusDays(1), today.plusDays(6), "每日一次", "1片", now);

        String sql = capturedDeleteSql();
        assertTrue(sql.contains(today.toString()),
                "清理范围的下限要放开到「今天」—— 原来写死为明天，今天就永远在射程外，"
                        + "他明明改了「明天开始」、今天那行却照旧到点催他。实际: " + sql);
    }

    // ── ⑨ 「日历里还有没有这一味药待服的行」（入口预检用，少爷 2026-09-26）────
    //
    //  老人第二次说「帮我把这盒药排一下」时，得先分清这是"新建"还是"改已有的"。
    //  分不清就会闷头再排一遍、把他自己定过的吃法覆盖掉，而他不会知道。

    @Test
    void 认得出药品库的药_按药跨盒看有没有待服的行() {
        when(medicationPlanMapper.selectCount(any())).thenReturn(1L);

        assertTrue(planService.hasUpcomingPendingPlan(USER_ID, DRUG_ID, BOX_ID));

        String sql = capturedSelectCountSql();
        assertTrue(sql.contains("drug_id"),
                "同名多盒在日历上共用一份日程，要按药看。实际: " + sql);
        assertFalse(sql.contains("box_item_id"),
                "认得出药品库的药就不该按盒收敛。实际: " + sql);
        assertTrue(sql.contains("plan_date"),
                "判据是「今天及以后」——止日过了就该回到「没有安排」。实际: " + sql);
    }

    @Test
    void 认不出药品库的药_退回按盒看() {
        when(medicationPlanMapper.selectCount(any())).thenReturn(1L);

        assertTrue(planService.hasUpcomingPendingPlan(USER_ID, null, BOX_ID));

        assertTrue(capturedSelectCountSql().contains("box_item_id"),
                "没有 drug_id 就没有可共享的身份，只能按盒——与判重那处同一把尺子");
    }

    @Test
    void 一行待服的都没有_就算还没有安排() {
        when(medicationPlanMapper.selectCount(any())).thenReturn(0L);
        assertFalse(planService.hasUpcomingPendingPlan(USER_ID, DRUG_ID, BOX_ID));
    }

    /** 抽查入口预检那条 selectCount 的 where：是"按药"还是"按盒"、有没有"今天及以后" */
    @SuppressWarnings("rawtypes")
    private String capturedSelectCountSql() {
        ArgumentCaptor<Wrapper<MedicationPlan>> captor = wrapperCaptor();
        verify(medicationPlanMapper).selectCount(captor.capture());
        Wrapper<MedicationPlan> wrapper = captor.getValue();
        return wrapper.getSqlSegment() + " " + ((AbstractWrapper) wrapper).getParamNameValuePairs();
    }

    /** 同一味药（同 DRUG_ID）的其中一盒：id 不同 = 药箱里的另一盒库存 */
    private UserMedicineBox boxWithId(Long id, String dosage, BigDecimal remaining) {
        UserMedicineBox item = new UserMedicineBox();
        item.setId(id);
        item.setUserId(USER_ID);
        item.setDrugId(DRUG_ID);
        item.setDosage(dosage);
        item.setFrequency("每日一次");
        item.setRemainingQuantity(remaining);
        item.setStatus(UserMedicineBox.Status.ACTIVE.getCode());
        return item;
    }

    /**
     * 把 update wrapper 拼成一段可读文本。
     * <p>
     * <b>注意 SET 与 WHERE 分两处存</b>（{@code getSqlSet()} 与 {@code getSqlSegment()}）：
     * 只看 WHERE 是看不出「这次把用量改成了什么 / 把行改挂到了哪一盒」的 ——
     * 而这两件事恰好就是「覆盖」与「自动换盒」的全部内容。
     */
    @SuppressWarnings("rawtypes")
    private String capturedUpdateSql() {
        ArgumentCaptor<Wrapper<MedicationPlan>> captor = wrapperCaptor();
        verify(medicationPlanMapper).update(any(), captor.capture());
        Wrapper<MedicationPlan> wrapper = captor.getValue();
        String set = wrapper instanceof Update ? ((Update<?, ?>) wrapper).getSqlSet() : "";
        return set + " WHERE " + wrapper.getSqlSegment() + " "
                + ((AbstractWrapper) wrapper).getParamNameValuePairs();
    }

    /**
     * 同 {@link #capturedDeleteSql()}：判重范围到底是「这一盒」还是「这一味药」，
     * 抽查的就是铺行前那条 select 的 where。
     */
    @SuppressWarnings("rawtypes")
    private String capturedSelectSql() {
        ArgumentCaptor<Wrapper<MedicationPlan>> captor = wrapperCaptor();
        verify(medicationPlanMapper).selectList(captor.capture());
        Wrapper<MedicationPlan> wrapper = captor.getValue();
        return wrapper.getSqlSegment() + " " + ((AbstractWrapper) wrapper).getParamNameValuePairs();
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    /**
     * 走「包级入口」，把「现在几点」固定成<b>清早 00:30</b> —— 四个时段都还没到催办点。
     * <p>
     * <b>为什么数行数的那批用例必须走这一版</b>：它们验的是区间 / 频率 / 有效期这些口径，
     * 不该随测试运行的真实钟点变红。2026-09-26 加「今天已过催办点的时段不铺」时就踩到了 ——
     * 上午跑，今天早上那行不铺，「7 天 × 3 顿 = 21」当场变 20。
     * <p>
     * 真正要验那条判据的用例（见 §⑧）自己显式传钟，不走这里。
     */
    private void addToPlan(Long boxItemId, List<String> slots, LocalDate from, LocalDate to) {
        addToPlan(boxItemId, slots, from, to, null, null);
    }

    /** 同上，带上「怎么吃」（频率 + 用量） */
    private void addToPlan(Long boxItemId, List<String> slots, LocalDate from, LocalDate to,
                           String frequency, String dosage) {
        addToPlan(boxItemId, slots, from, to, frequency, dosage,
                LocalDateTime.of(today, LocalTime.of(0, 30)));
    }

    /** 同上，但「现在几点」由用例指定（验「今天已过催办点」的那几支用） */
    private void addToPlan(Long boxItemId, List<String> slots, LocalDate from, LocalDate to,
                           String frequency, String dosage, LocalDateTime now) {
        planService.addBoxItemToMedicationPlan(USER_ID, boxItemId, slots, from, to,
                frequency, dosage, false, now);
    }

    private List<MedicationPlan> capturedInserts() {
        ArgumentCaptor<MedicationPlan> captor = ArgumentCaptor.forClass(MedicationPlan.class);
        verify(medicationPlanMapper, atLeastOnce()).insert(captor.capture());
        return captor.getAllValues();
    }

    /**
     * 把 wrapper 拼成一段可读文本。
     * <p>
     * <b>必须带上参数值</b>：MyBatis-Plus 生成的 SQL 里值是占位符
     * （{@code plan_date = #{ew.paramNameValuePairs.MPGENVAL1}}），
     * 只看 {@code getSqlSegment()} 是看不出它到底在按哪一天清的 ——
     * 那样「只清明天」和「从明天起全清」这两种写法长得一模一样。
     */
    @SuppressWarnings("rawtypes")
    private String capturedDeleteSql() {
        ArgumentCaptor<Wrapper<MedicationPlan>> captor = wrapperCaptor();
        verify(medicationPlanMapper).delete(captor.capture());
        Wrapper<MedicationPlan> wrapper = captor.getValue();
        return wrapper.getSqlSegment() + " " + ((AbstractWrapper) wrapper).getParamNameValuePairs();
    }

    @SuppressWarnings("unchecked")
    private <T> ArgumentCaptor<Wrapper<T>> wrapperCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    /**
     * @param frequency 用药频率（现在下拉框里的 7 个词形之一）
     * @param expiry    有效期，null = 老人没看清
     * @param endDate   药箱上写着的疗程结束日，null = 还没安排
     */
    private UserMedicineBox box(String frequency, LocalDate expiry, LocalDate endDate) {
        UserMedicineBox item = new UserMedicineBox();
        item.setId(BOX_ID);
        item.setUserId(USER_ID);
        item.setDrugId(DRUG_ID);
        item.setDosage("1片");
        item.setFrequency(frequency);
        item.setRemainingQuantity(new BigDecimal("30"));
        item.setExpiryDate(expiry);
        item.setEndDate(endDate);
        item.setStatus(UserMedicineBox.Status.ACTIVE.getCode());
        return item;
    }

    /** 库里已经有的一行日历（用来验"不重铺"） */
    private MedicationPlan plan(LocalDate date, String slot) {
        MedicationPlan item = new MedicationPlan();
        item.setUserId(USER_ID);
        item.setBoxItemId(BOX_ID);
        item.setDrugId(DRUG_ID);
        item.setPlanDate(date);
        item.setTimeSlot(slot);
        item.setDosageAtTime("1片");
        item.setStatus(MedicationPlan.Status.PENDING.getCode());
        return item;
    }
}
