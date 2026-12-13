package com.example.backend.controller;

import com.example.backend.mapper.UserMapper;
import com.example.backend.model.dto.DrugConflictRequest;
import com.example.backend.model.dto.DrugConflictResponse;
import com.example.backend.model.entity.SysUser;
import com.example.backend.service.DeepSeekService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「前端真在调的那三条冲突检测路径，到底带没带健康档案」的单测（2026-09-27 加）。
 * <p>
 * <b>为什么要专门钉这件事</b>：规则式的过敏/慢病/肾功能/肝功能冲突
 *（{@code DeepSeekServiceImpl.analyzeDrugConflicts} 里那几段）<b>全靠请求体里带没带档案才跑</b>。
 * 在本次修改之前，只有 {@code /check-with-profile} 组了档案，而前端真正调的是
 * {@code /check}、{@code /analyze}、{@code /quick-check-local} 三条 —— 都不带。
 * 于是那几段检查一直"看起来是接上了的"，实际上一次都没跑过：
 * 档案里写着「青霉素过敏」的老人，加一盒青霉素类的药，<b>一句警告都不会响</b>。
 * <p>
 * 所以这里断言的不是"代码里有没有 fillProfile 这个方法"，而是
 * <b>真正交给检测服务的那份请求体里，档案字段是不是有值</b>。
 */
@ExtendWith(MockitoExtension.class)
class DrugConflictControllerTest {

    private static final Long USER_ID = 6L;

    @Mock private DeepSeekService deepSeekService;
    @Mock private UserMapper userMapper;

    private DrugConflictController controller;

    @BeforeEach
    void setUp() {
        controller = new DrugConflictController();
        // 控制器的两个依赖是字段注入（@Autowired private），单测里用反射塞进去
        ReflectionTestUtils.setField(controller, "deepSeekService", deepSeekService);
        ReflectionTestUtils.setField(controller, "userMapper", userMapper);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER_ID, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    /** 王哥来了（uid6）的真实档案形状：芒果过敏 + 高血压 */
    private SysUser wangGe() {
        SysUser u = new SysUser();
        u.setId(USER_ID);
        u.setAllergyHistory("芒果过敏");
        u.setChronicDiseases("高血压");
        u.setKidneyFunction(null);
        u.setLiverFunction(null);
        return u;
    }

    @Test
    @DisplayName("加新药时调的那条 /check：档案必须一起送进去")
    void check路径带档案() {
        when(userMapper.selectById(USER_ID)).thenReturn(wangGe());

        controller.checkDrugConflicts(List.of("阿莫西林"));

        ArgumentCaptor<DrugConflictRequest> captor = ArgumentCaptor.forClass(DrugConflictRequest.class);
        verify(deepSeekService).analyzeDrugConflicts(captor.capture());
        DrugConflictRequest sent = captor.getValue();
        assertEquals("芒果过敏", sent.getAllergyHistory(), "过敏史没送进去 ⇒ 过敏冲突检查等于没开");
        assertEquals("高血压", sent.getChronicDiseases());
        assertEquals(List.of("阿莫西林"), sent.getDrugNames());
    }

    @Test
    @DisplayName("/analyze：补档案的同时，不许动调用方传进来的药名/保健品/饮料/食物")
    void analyze路径带档案且不动他的输入() {
        when(userMapper.selectById(USER_ID)).thenReturn(wangGe());
        DrugConflictRequest fromFrontend = DrugConflictRequest.builder()
                .drugNames(List.of("阿司匹林"))
                .supplements(List.of("鱼油"))
                .beverages(List.of("白酒"))
                .foods(List.of("芒果"))
                .build();

        controller.analyzeDrugConflicts(fromFrontend);

        ArgumentCaptor<DrugConflictRequest> captor = ArgumentCaptor.forClass(DrugConflictRequest.class);
        verify(deepSeekService).analyzeDrugConflicts(captor.capture());
        DrugConflictRequest sent = captor.getValue();
        assertEquals("芒果过敏", sent.getAllergyHistory());
        assertEquals("高血压", sent.getChronicDiseases());
        assertEquals(List.of("阿司匹林"), sent.getDrugNames(), "药名是他要查的东西，一个字都不许改");
        assertEquals(List.of("鱼油"), sent.getSupplements());
        assertEquals(List.of("白酒"), sent.getBeverages());
        assertEquals(List.of("芒果"), sent.getFoods());
    }

    @Test
    @DisplayName("/quick-check-local：既要带档案，也不能偷偷改成走 AI")
    void 快速本地检测带档案且不调AI() {
        when(userMapper.selectById(USER_ID)).thenReturn(wangGe());

        controller.quickCheckLocalConflicts(List.of("阿莫西林"));

        ArgumentCaptor<DrugConflictRequest> captor = ArgumentCaptor.forClass(DrugConflictRequest.class);
        // 这条接口的契约是"本地规则、不经过 AI、毫秒级返回"。
        // 用 analyzeDrugConflicts 顶替它会在配了 API Key 的环境上变成一次模型调用，
        // 所以必须钉在 quickCheckWithLocalRules 这个重载上
        verify(deepSeekService).quickCheckWithLocalRules(captor.capture());
        verify(deepSeekService, never()).analyzeDrugConflicts(any());
        assertEquals("芒果过敏", captor.getValue().getAllergyHistory());
    }

    @Test
    @DisplayName("取不到当前用户时照常检测，不能因为补档案把原来能用的功能弄挂")
    void 取不到用户时不炸() {
        when(userMapper.selectById(USER_ID)).thenReturn(null);
        when(deepSeekService.analyzeDrugConflicts(any()))
                .thenReturn(DrugConflictResponse.builder().build());

        assertNotNull(controller.checkDrugConflicts(List.of("阿司匹林")).getData(),
                "查不到用户也要正常返回，不能抛异常");
        ArgumentCaptor<DrugConflictRequest> captor = ArgumentCaptor.forClass(DrugConflictRequest.class);
        verify(deepSeekService).analyzeDrugConflicts(captor.capture());
        assertNull(captor.getValue().getAllergyHistory());
        assertEquals(List.of("阿司匹林"), captor.getValue().getDrugNames());
    }

    @Test
    @DisplayName("未登录 / principal 不是 Long 时不炸，只当没有档案")
    void 未登录不炸() {
        SecurityContextHolder.clearContext();
        when(deepSeekService.analyzeDrugConflicts(any()))
                .thenReturn(DrugConflictResponse.builder().build());

        assertNotNull(controller.checkDrugConflicts(List.of("阿司匹林")).getData());
        verify(userMapper, never()).selectById(any());
        verify(deepSeekService).analyzeDrugConflicts(any(DrugConflictRequest.class));
    }

    @Test
    @DisplayName("药名原样传下去，一个不少")
    void 药名原样传下去() {
        controller.checkDrugConflicts(List.of("阿司匹林", "阿莫西林"));

        ArgumentCaptor<DrugConflictRequest> captor = ArgumentCaptor.forClass(DrugConflictRequest.class);
        verify(deepSeekService).analyzeDrugConflicts(captor.capture());
        assertEquals(2, captor.getValue().getDrugNames().size());
    }
}
