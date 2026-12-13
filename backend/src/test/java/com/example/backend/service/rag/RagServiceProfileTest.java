package com.example.backend.service.rag;

import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.dto.RagAnswer;
import com.example.backend.model.entity.KnowledgeChunk;
import com.example.backend.model.entity.SysUser;
import com.example.backend.service.DeepSeekService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 「个人档案到底有没有进到 RAG 回答里」的单测（2026-09-27 加）。
 * <p>
 * 这个类要钉住三件事，它们分别对应三种真实的错法：
 * <ol>
 *   <li><b>档案没进 prompt</b> —— 老人档案里写着芒果过敏，答案里却没有这一条。
 *       所以断言的是<b>真正发给模型的那段文字</b>里有没有「过敏史」这几行，
 *       而不是"代码里有没有 loadUserProfile 这个方法"。</li>
 *   <li><b>没填过敏史却照样硬答</b> —— 「能不能吃」这类问题的答案取决于这一栏，
 *       没填就答等于替他拍胸脯。所以这一类问题在过敏史为空时<b>不检索、不调模型</b>，
 *       直接回那句让他去补档案的话。</li>
 *   <li><b>把"填了没有"当成"没填"</b> —— 「无药物过敏史」是确认过、可以放心，
 *       不该被当成空白去拒答。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class RagServiceProfileTest {

    private static final Long USER_ID = 1L;

    @Mock private RagSearchService ragSearchService;
    @Mock private DeepSeekService deepSeekService;
    @Mock private UserMedicineBoxMapper userMedicineBoxMapper;
    @Mock private DrugBaseMapper drugBaseMapper;
    @Mock private UserMapper userMapper;

    private RagService service;

    @BeforeEach
    void setUp() {
        // 这里刻意用真 ObjectMapper：meta 事件要真序列化过才说明它能发出去
        service = new RagService(ragSearchService, deepSeekService, userMedicineBoxMapper,
                drugBaseMapper, userMapper, new ObjectMapper());
    }

    private SysUser user(String allergy, String chronic, String kidney, String liver) {
        SysUser u = new SysUser();
        u.setId(USER_ID);
        u.setAllergyHistory(allergy);
        u.setChronicDiseases(chronic);
        u.setKidneyFunction(kidney);
        u.setLiverFunction(liver);
        return u;
    }

    /** 造一条检索命中，让流程能走到"调模型"那一步 */
    private void stubOneHit() {
        KnowledgeChunk chunk = KnowledgeChunk.builder()
                .title("芒果")
                .content("芒果富含维生素C。")
                .sourceRef("食物营养手册")
                .build();
        when(ragSearchService.search(anyString(), anyInt()))
                .thenReturn(new RagSearchService.SearchResult(
                        RagAnswer.MODE_VECTOR, List.of(new VectorStore.ScoredChunk(chunk, 0.9))));
        when(deepSeekService.chat(anyString(), anyString())).thenReturn("芒果可以吃。");
    }

    // ── 一、档案真的进了 prompt ─────────────────────────────────────────────

    @Test
    @DisplayName("过敏史/慢病史/肾肝功能都写进发给模型的那段话里")
    void 档案进prompt() {
        when(userMapper.selectById(USER_ID))
                .thenReturn(user("芒果过敏", "高血压、糖尿病", "mild_impairment", "normal"));
        stubOneHit();

        service.ask("芒果我能不能吃", USER_ID);

        ArgumentCaptor<String> userPrompt = ArgumentCaptor.forClass(String.class);
        verify(deepSeekService).chat(anyString(), userPrompt.capture());
        String prompt = userPrompt.getValue();

        assertTrue(prompt.contains("过敏史：芒果过敏"), "过敏史必须进 prompt，实际: " + prompt);
        assertTrue(prompt.contains("慢性病史：高血压、糖尿病"), "慢病史必须进 prompt");
        // 肾功能/肝功能存的是编码（mild_impairment），进 prompt 前必须翻成人话
        assertTrue(prompt.contains("肾功能：轻度不全"), "肾功能要翻成中文，不能把 mild_impairment 喂给模型");
        assertTrue(prompt.contains("肝功能：正常"), "肝功能要翻成中文");
        assertFalse(prompt.contains("mild_impairment"), "编码不该出现在 prompt 里");
    }

    @Test
    @DisplayName("空的那几栏不写进 prompt，也不写「无」")
    void 空栏不写进prompt() {
        // 只填了过敏史，慢病/肝肾都空着
        when(userMapper.selectById(USER_ID)).thenReturn(user("青霉素过敏", null, null, null));
        stubOneHit();

        service.ask("阿司匹林饭前吃还是饭后吃", USER_ID);

        ArgumentCaptor<String> userPrompt = ArgumentCaptor.forClass(String.class);
        verify(deepSeekService).chat(anyString(), userPrompt.capture());
        String prompt = userPrompt.getValue();

        assertTrue(prompt.contains("过敏史：青霉素过敏"));
        // 「没填」和「填了没有」是两件事：没填就不写这一行，
        // 写了「慢性病史：无」会让模型以为确认过、可以放心拍胸脯
        assertFalse(prompt.contains("慢性病史"), "空栏不该出现在 prompt 里");
        assertFalse(prompt.contains("肾功能"), "空栏不该出现在 prompt 里");
    }

    // ── 二、没填过敏史 + 问「能不能吃」⇒ 不硬答 ─────────────────────────────

    @Test
    @DisplayName("问能不能吃但没填过敏史：直接回那句补档案的话，不检索不调模型")
    void 没填过敏史问能不能吃则拒答() {
        when(userMapper.selectById(USER_ID)).thenReturn(user(null, "高血压", null, null));

        RagAnswer answer = service.ask("芒果我能不能吃", USER_ID);

        assertEquals(RagService.NO_ALLERGY_HISTORY_REPLY, answer.getAnswer());
        assertEquals(RagService.MODE_NEED_PROFILE, answer.getMode());
        // 一个字都不该往下走：查了资料、调了模型就等于用没有的事实答了他的问题
        verifyNoInteractions(ragSearchService);
        verifyNoInteractions(deepSeekService);
    }

    @Test
    @DisplayName("「无药物过敏史」是填过的答案，不拒答")
    void 填了无过敏史不拒答() {
        when(userMapper.selectById(USER_ID)).thenReturn(user("无药物过敏史", null, null, null));
        stubOneHit();

        RagAnswer answer = service.ask("芒果我能不能吃", USER_ID);

        assertFalse(RagService.NO_ALLERGY_HISTORY_REPLY.equals(answer.getAnswer()),
                "确认过没有过敏的人，不该被拒答");
        verify(ragSearchService).search(anyString(), anyInt());
    }

    @Test
    @DisplayName("问的不是「能不能吃」时，过敏史空着也照常回答")
    void 非能不能问题不拒答() {
        when(userMapper.selectById(USER_ID)).thenReturn(user(null, null, null, null));
        stubOneHit();

        RagAnswer answer = service.ask("阿司匹林饭前吃还是饭后吃", USER_ID);

        assertFalse(RagService.NO_ALLERGY_HISTORY_REPLY.equals(answer.getAnswer()));
        verify(ragSearchService).search(anyString(), anyInt());
        verify(deepSeekService).chat(anyString(), anyString());
    }

    @Test
    @DisplayName("未登录（userId 为 null）不做档案个性化，也不会因此拒答")
    void 匿名不拒答() {
        stubOneHit();

        RagAnswer answer = service.ask("芒果我能不能吃", null);

        assertFalse(RagService.NO_ALLERGY_HISTORY_REPLY.equals(answer.getAnswer()));
        verify(userMapper, never()).selectById(any());
    }
}
