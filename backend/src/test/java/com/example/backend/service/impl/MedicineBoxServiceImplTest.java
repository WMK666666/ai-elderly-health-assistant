package com.example.backend.service.impl;

import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.MedicationPlanMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.dto.AddMedicineRequest;
import com.example.backend.model.entity.SysUser;
import com.example.backend.model.entity.UserMedicineBox;
import com.example.backend.service.PlanService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 加入药箱的落库约束。
 * <p>
 * 这一组测试钉住的是「老人说不出/看不清的字段怎么办」——AI 帮老人加药时，
 * 有效期和总数量他几乎不可能答得上来，而这两个字段<b>不是纯展示字段</b>：
 * <ul>
 *   <li>有效期参与三个业务判断：每日复制计划与生成当日计划时排除 {@code expiryDate < 今天}
 *       的药、缺药预警排除已过期的药、以及家属端的「临期药品」列表。
 *       （口径 2026-09-19 统一为「到期当天还能吃」，也就是<b>只有小于今天才算过期</b>；
 *       此前生成计划那处用的是 {@code <= 今天}，比别处早一天，同一天里会出现
 *       「药箱不标红、过期弹窗不报、日历却已经停了这顿药」的不一致。）
 *       所以<b>编一个默认值会真的改变行为</b>——要么让过期药继续被排进当日计划（老人吃过期药），
 *       要么把还能吃的药静默停掉。</li>
 *   <li>总数量只服务「缺药预警」，留空只是没有预警，不产生错误行为。</li>
 * </ul>
 * 因此结论是<b>存 NULL = 未知，而不是补一个看起来合理的假值</b>；留空时那两处判断
 * 都自带 {@code != null} 判断会跳过，行为是安全的。
 */
@ExtendWith(MockitoExtension.class)
class MedicineBoxServiceImplTest {

    @Mock private UserMedicineBoxMapper userMedicineBoxMapper;
    @Mock private UserMapper userMapper;
    @Mock private MedicationPlanMapper medicationPlanMapper;
    @Mock private DrugBaseMapper drugBaseMapper;
    @Mock private PlanService planService;

    private MedicineBoxServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new MedicineBoxServiceImpl(userMedicineBoxMapper, userMapper,
                medicationPlanMapper, drugBaseMapper, planService);

        SysUser user = new SysUser();
        user.setId(6L);
        when(userMapper.selectOne(any())).thenReturn(user);
        // 同药重复添加的检查：默认「不重复」
        when(userMedicineBoxMapper.selectCount(any())).thenReturn(0L);
        when(userMedicineBoxMapper.insert(any())).thenReturn(1);
    }

    /**
     * 核心：老人没说有效期、没说总数量 → 存 NULL，不编默认值。
     * <p>
     * 这条如果退化成「默认一年后过期」，临期预警对一个真正下个月过期的药就永远不会响，
     * 老人会一直吃到过期——这正是「假值等于假行为」的典型。
     */
    @Test
    void 加入药箱_有效期与总数量都没说_存成未知而不是编一个默认值() {
        service.addMedicineToBox(6L, request(null, "睡前一次", null));

        UserMedicineBox saved = capturedInsert();
        assertNull(saved.getExpiryDate(),
                "没说有效期要存 NULL＝未知；编一个默认值会让「过期不进计划」和临期预警同时失真");
        assertNull(saved.getTotalQuantity(), "没说总数量要存 NULL");
        assertNull(saved.getRemainingQuantity(), "总数量未知时余量也必须为空，不能凭空等于某个数");
        assertEquals("睡前一次", saved.getFrequency(), "老人说过的字段要原样存下来");
    }

    /** 守住正常路径：说了有效期和总数量就照常解析，别把「未知」写成了「一律为空」 */
    @Test
    void 加入药箱_说了有效期和总数量_照常解析并让余量等于总量() {
        service.addMedicineToBox(6L,
                request("2027-06-30", "一天两次", new BigDecimal("24")));

        UserMedicineBox saved = capturedInsert();
        assertEquals(LocalDate.of(2027, 6, 30), saved.getExpiryDate());
        assertEquals(new BigDecimal("24"), saved.getTotalQuantity());
        assertEquals(new BigDecimal("24"), saved.getRemainingQuantity(), "初始剩余数量应等于总数量");
    }

    /**
     * 药不在 {@code drug_base} 里时的既有机制：药名存进 {@code user_medicine_box.drug_name} 一列，
     * 药箱显示名（{@code MedicineBoxResponse.drugName}）从那里取第三档。
     * <p>
     * 换句话说「库里没有这个药」本来就能存、能显示，不需要为了它去联网查药名。
     * <p>
     * V16 之前这个名字是被塞进 {@code note} 写成一枚机器标记 {@code {AI药品:X}} 的；
     * 那一版还有个副作用 —— 备注栏里会平白多出一段机器话，家属改备注时看得见、
     * 删不掉（删了药名就丢）。现在名字与备注各占一格，两边互不干扰。
     */
    @Test
    void 加入药箱_药品不在库里_药名进drug_name一列供药箱显示() {
        AddMedicineRequest req = request(null, "一天一次", new BigDecimal("12"));
        req.setDrugId(null);
        req.setName("某医院自制咳嗽糖浆");

        service.addMedicineToBox(6L, req);

        UserMedicineBox saved = capturedInsert();
        assertEquals("某医院自制咳嗽糖浆", saved.getDrugName(),
                "库外药品的药名必须进 drug_name 一列，否则药箱里会显示成「未知药品」");
        String note = saved.getNote();
        assertTrue(note == null || !note.contains("{AI药品:"),
                "V16 起备注里不该再出现机器标记；实际 note=" + note);
    }

    private AddMedicineRequest request(String expiryDate, String frequency,
                                       BigDecimal totalQuantity) {
        AddMedicineRequest req = new AddMedicineRequest();
        req.setDrugId(11L);
        req.setDosage("1片");
        req.setFrequency(frequency);
        req.setExpiryDate(expiryDate);
        req.setTotalQuantity(totalQuantity);
        // 名称会让「同药重复添加」的检查也走一遍，避免那个分支没被覆盖
        req.setName("拜耳阿司匹林");
        return req;
    }

    private UserMedicineBox capturedInsert() {
        ArgumentCaptor<UserMedicineBox> captor = ArgumentCaptor.forClass(UserMedicineBox.class);
        org.mockito.Mockito.verify(userMedicineBoxMapper).insert(captor.capture());
        return captor.getValue();
    }
}
