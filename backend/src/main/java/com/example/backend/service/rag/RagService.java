package com.example.backend.service.rag;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.backend.common.util.ConsumabilityQuestion;
import com.example.backend.common.util.SafetyGuard;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.mapper.UserMapper;
import com.example.backend.mapper.UserMedicineBoxMapper;
import com.example.backend.model.dto.RagAnswer;
import com.example.backend.model.entity.DrugBase;
import com.example.backend.model.entity.SysUser;
import com.example.backend.model.entity.UserMedicineBox;
import com.example.backend.service.DeepSeekService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * RAG 问答门面服务（检索增强生成）
 * <p>
 * 链路：<b>Retrieval（检索）→ Augmented（增强）→ Generation（生成）</b>
 * <ol>
 *   <li><b>检索</b>：问题向量化 → 向量索引 Top-K 召回语义相近的知识切片；
 *       向量检索无结果时降级为本地关键词倒排索引（KEYWORD 模式）</li>
 *   <li><b>增强</b>：把召回的知识切片按 [1][2] 编号拼进 prompt，作为生成的事实依据；
 *       同时注入<b>用户药箱上下文</b>（当前服用药品列表），实现基于真实用药的个性化回答</li>
 *   <li><b>生成</b>：DeepSeek 仅基于给定资料作答 + 引用标注 + 免责声明；
 *       LLM 不可用时降级为直接返回最相关切片原文（LOCAL 模式，保证离线可用）</li>
 * </ol>
 * 分级降级设计延续项目「AI + 本地双引擎」思想。
 */
@Service
public class RagService {

    private static final Logger logger = LoggerFactory.getLogger(RagService.class);

    private final RagSearchService ragSearchService;
    private final DeepSeekService deepSeekService;
    private final UserMedicineBoxMapper userMedicineBoxMapper;
    private final DrugBaseMapper drugBaseMapper;
    /** 读健康档案（过敏史/慢病史/肾肝功能）用 —— 见 {@link #loadUserProfile} */
    private final UserMapper userMapper;
    private final ObjectMapper objectMapper;

    @Value("${ai.rag.top-k:3}")
    private int topK;

    /**
     * 老人问「我能不能吃」而档案里<b>没填过敏史</b>时回他那句话（少爷 2026-09-27 定稿，逐字照用）。
     * <p>
     * <b>为什么宁可拒答也不按通用资料答</b>：同一句「芒果能不能吃」，
     * 档案里记着芒果过敏和没记，答案正好相反。系统手里没有这一栏时，
     * 按资料答出来的那句「芒果富含维生素」<b>对着这个人可能是错的</b>——
     * 而这种错法老人根本看不出来，他会照着做。答不出来就说答不出来，
     * 顺手推他一把去补档案，比给一个自信的错答案安全。
     */
    public static final String NO_ALLERGY_HISTORY_REPLY =
            "您还没填过敏史，我还不知道您过不过敏，抱歉不能直接回答您这个问题，"
                    + "建议让家里人补一下您的个人档案";

    /** 问到「能不能吃」类问题、但档案里那一栏是空的 ⇒ 回 {@link #NO_ALLERGY_HISTORY_REPLY} */
    public static final String MODE_NEED_PROFILE = "NEED_PROFILE";

    public RagService(RagSearchService ragSearchService,
                      DeepSeekService deepSeekService,
                      UserMedicineBoxMapper userMedicineBoxMapper,
                      DrugBaseMapper drugBaseMapper,
                      UserMapper userMapper,
                      ObjectMapper objectMapper) {
        this.ragSearchService = ragSearchService;
        this.deepSeekService = deepSeekService;
        this.userMedicineBoxMapper = userMedicineBoxMapper;
        this.drugBaseMapper = drugBaseMapper;
        this.userMapper = userMapper;
        this.objectMapper = objectMapper;
    }

    /**
     * 回答问题：检索 → 增强 → 生成（不带用户上下文，兼容调用）
     */
    public RagAnswer ask(String question) {
        return ask(question, null);
    }

    /**
     * 回答问题：检索 → 增强 → 生成（带用户药箱上下文，回答个性化）
     *
     * @param question 用户问题
     * @param userId   当前登录用户ID（sys_user 主键），为 null 时不做个性化
     */
    public RagAnswer ask(String question, Long userId) {
        if (question == null || question.trim().isEmpty()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        long t0 = System.currentTimeMillis();

        // ========== 0. 用户上下文：药箱正在服用的药 + 健康档案（过敏史/慢病史/肾肝功能） ==========
        List<String> userDrugs = loadUserDrugNames(userId);
        UserProfile profile = loadUserProfile(userId);

        // ========== 0.4 问到「能不能吃」却没填过敏史 ⇒ 如实说答不了，别硬答 ==========
        // 判据见 ConsumabilityQuestion：只认"能不能…吃/喝/一起"这一种句式，
        // 不会把「帮我加个药」这类请求办事的话吞掉。
        if (profile != null && profile.needsAllergyButBlank(question)) {
            logger.info("[RAG] 问能不能吃但档案没填过敏史，如实拒答 - userId: {}", userId);
            return RagAnswer.builder()
                    .answer(NO_ALLERGY_HISTORY_REPLY)
                    .mode(MODE_NEED_PROFILE)
                    .sources(new ArrayList<>())
                    .userDrugs(userDrugs)
                    .build();
        }

        // ========== 0.5 安全防护：prompt 注入 / 危险请求直接拒绝，不调用 LLM ==========
        if (!SafetyGuard.isSafe(question)) {
            return RagAnswer.builder()
                    .answer(SafetyGuard.refusalMessage())
                    .mode(RagAnswer.MODE_GUARDED)
                    .sources(new ArrayList<>())
                    .userDrugs(userDrugs)
                    .build();
        }

        // ========== 1. Retrieval 检索 ==========
        // 向量检索优先（语义匹配，能理解"这药和降压药一起吃行不行"这类自然问法），
        // 无结果时由 RagSearchService 自动降级为关键词倒排检索
        RagSearchService.SearchResult searchResult = ragSearchService.search(question, topK);
        String mode = searchResult.mode;
        List<VectorStore.ScoredChunk> scoredHits = searchResult.hits;
        if (scoredHits.isEmpty()) {
            logger.warn("[RAG] 检索无任何结果 - 问题: {}", question);
            return RagAnswer.builder()
                    .answer("暂时没有找到与这个问题相关的用药资料，建议咨询医生或药师。")
                    .mode(mode)
                    .sources(new ArrayList<>())
                    .build();
        }

        List<RagAnswer.Source> sources = toSources(scoredHits);

        // ========== 2. + 3. Augmented + Generation ==========
        String answer = generate(question, scoredHits, userDrugs, profile);
        if (answer == null) {
            // LLM 不可用（未配 Key/调用失败），降级为本地知识直出，保证离线可用
            logger.warn("[RAG] LLM 生成失败，降级为本地知识直出");
            mode = RagAnswer.MODE_LOCAL;
            answer = SafetyGuard.appendDisclaimer(sources.get(0).getContent());
        }

        logger.info("[RAG] 问答完成 - 问题: {}, 模式: {}, 引用: {} 条, 用户药箱: {}, 耗时: {}ms",
                question, mode, sources.size(), userDrugs, System.currentTimeMillis() - t0);
        return RagAnswer.builder()
                .answer(answer)
                .mode(mode)
                .sources(sources)
                .userDrugs(userDrugs)
                .build();
    }

    /**
     * 加载用户药箱中「使用中」的药品名称列表（个性化上下文）
     */
    private List<String> loadUserDrugNames(Long userId) {
        if (userId == null) {
            return Collections.emptyList();
        }
        LambdaQueryWrapper<UserMedicineBox> query = new LambdaQueryWrapper<UserMedicineBox>()
                .eq(UserMedicineBox::getUserId, userId)
                .eq(UserMedicineBox::getStatus, UserMedicineBox.Status.ACTIVE.getCode());
        // 吃完的不进模型上下文：否则 AI 会拿着一盒已经没有的药去讲怎么吃、能不能一起吃
        UserMedicineBox.onlyUnfinished(query);
        // 过期的也不进：老人问「我这些药能不能一起吃」，AI 若是把一盒已经不能吃的药算进去，
        // 给出的相互作用结论就是拿一个不该在里面的东西推出来的。
        // 判据与其他几处一致：expiryDate < 今天才算过期，没填有效期的照常带上。
        // 「今天」必须按业务时区算：容器跑在 UTC，北京时间 0:00~8:00 这段裸用 LocalDate.now()
        // 会拿到昨天，于是昨天刚过期的那盒又被算进"他在服用"，AI 照样会拿它推相互作用 ——
        // 与 getTodayExpiredMedicines / 缺药预警那两处是同一个坑
        query.and(w -> w.isNull(UserMedicineBox::getExpiryDate)
                .or().ge(UserMedicineBox::getExpiryDate,
                        LocalDate.now(BUSINESS_ZONE)));
        List<UserMedicineBox> boxes = userMedicineBoxMapper.selectList(query);
        if (boxes == null || boxes.isEmpty()) {
            return Collections.emptyList();
        }
        List<Long> drugIds = boxes.stream()
                .map(UserMedicineBox::getDrugId)
                .distinct()
                .collect(Collectors.toList());
        List<DrugBase> drugs = drugBaseMapper.selectBatchIds(drugIds);
        if (drugs == null) {
            return Collections.emptyList();
        }
        return drugs.stream()
                .map(d -> d.getGenericName() != null && !d.getGenericName().isEmpty()
                        ? d.getGenericName() : d.getTradeName())
                .filter(n -> n != null && !n.isEmpty())
                .distinct()
                .collect(Collectors.toList());
    }

    /**
     * 组装增强 prompt 并调用 LLM 生成回答（非流式）
     */
    private String generate(String question, List<VectorStore.ScoredChunk> hits,
                            List<String> userDrugs, UserProfile profile) {
        return deepSeekService.chat(buildSystemPrompt(), buildUserPrompt(question, hits, userDrugs, profile));
    }

    /**
     * 读这位老人「健康档案」里跟用药安全有关的那几栏。
     * <p>
     * <b>为什么必须有这一段（2026-09-27 加）</b>：在此之前，这条问答链路只查了
     * 「他药箱里有什么」（{@link #loadUserDrugNames}），<b>从没查过「他是谁」</b>。
     * 于是档案里写着芒果过敏的老人问「芒果能不能吃」，模型拿到的事实里没有这一条，
     * 只能按通用资料答——答得对，但对着这个人是错的，而且他看不出来。
     * <p>
     * 字段口径与冲突检测那条路（{@code DrugConflictController} 里组 profile 那段）保持一致，
     * 免得同一个"他是谁"在两条链路上各答一个样。
     *
     * @param userId 为 null（未登录/匿名问答）时返回 null，不做档案个性化
     * @return 档案快照；查不到用户时返回 null
     */
    private UserProfile loadUserProfile(Long userId) {
        if (userId == null) {
            return null;
        }
        SysUser user = userMapper.selectById(userId);
        if (user == null) {
            return null;
        }
        return new UserProfile(
                user.getAllergyHistory(),
                user.getChronicDiseases(),
                organDescription(user.getKidneyFunction()),
                organDescription(user.getLiverFunction()),
                user.getIsPregnant(),
                user.getIsBreastfeeding());
    }

    /**
     * 器官功能编码（{@code mild_impairment}…）→ 念得出来的人话（{@code 轻度不全}）。
     * <p>
     * 没填（null/空）或者填的是「不详」时返回 null：这两种都等于"不知道"，
     * 按上面"空栏不写进 prompt"那条规矩处理，<b>不能</b>写成「肾功能：不详」——
     * 那行字对模型没有任何用，只会让它以为这一栏"已经确认过了"。
     * <p>
     * 不翻成中文的后果是实打实的：模型会看到 {@code mild_impairment} 这种编码，
     * 只能猜，或者干脆照着英文词瞎推。
     */
    private static String organDescription(String code) {
        if (code == null || code.trim().isEmpty()) {
            return null;
        }
        String desc = SysUser.OrganFunction.fromCode(code).getDescription();
        // fromCode 认不出的码一律落回 UNKNOWN（描述为「不详」），同上面那条处理
        return SysUser.OrganFunction.UNKNOWN.getDescription().equals(desc) ? null : desc;
    }

    /**
     * 一位老人的健康档案快照（只装跟"能不能吃"有关的那几栏）。
     * <p>
     * <b>为什么把空的几栏直接不写、而不是写「无」</b>：「无药物过敏史」和「没填」是两件事——
     * 前者说明确认过、可以放心；后者一无所知。都写成「无」会让模型把"没填"当成"确认没有"，
     * 于是替老人拍胸脯。
     */
    private static final class UserProfile {

        private final String allergyHistory;
        private final String chronicDiseases;
        private final String kidneyFunction;
        private final String liverFunction;
        private final Integer pregnant;
        private final Integer breastfeeding;

        private UserProfile(String allergyHistory, String chronicDiseases,
                            String kidneyFunction, String liverFunction,
                            Integer pregnant, Integer breastfeeding) {
            this.allergyHistory = allergyHistory;
            this.chronicDiseases = chronicDiseases;
            this.kidneyFunction = kidneyFunction;
            this.liverFunction = liverFunction;
            this.pregnant = pregnant;
            this.breastfeeding = breastfeeding;
        }

        /** 他问的是「能不能吃/喝/一起用」，但过敏史那一栏是空的 ⇒ 这一问答不了 */
        private boolean needsAllergyButBlank(String question) {
            return ConsumabilityQuestion.looksLike(question) && isBlank(allergyHistory);
        }

        /**
         * 拼成一段喂给模型的事实。一栏都没有时返回空串（不写一段空标题，
         * 那只会让模型以为"这个人什么病都没有"）。
         */
        private String toPromptBlock() {
            StringBuilder sb = new StringBuilder();
            appendLine(sb, "过敏史", allergyHistory);
            appendLine(sb, "慢性病史", chronicDiseases);
            // 「正常/不详」也算有效信息，照写：告诉模型"这一栏确认过"或"这一栏不清楚"
            appendLine(sb, "肾功能", kidneyFunction);
            appendLine(sb, "肝功能", liverFunction);
            if (Integer.valueOf(1).equals(pregnant)) {
                sb.append("· 孕期：是\n");
            }
            if (Integer.valueOf(1).equals(breastfeeding)) {
                sb.append("· 哺乳期：是\n");
            }
            if (sb.length() == 0) {
                return "";
            }
            return "这位老人的健康档案（回答「能不能吃/能不能喝/能不能一起用」之前必须先看这里）：\n"
                    + sb;
        }

        private void appendLine(StringBuilder sb, String label, String value) {
            if (!isBlank(value)) {
                sb.append("· ").append(label).append("：").append(value.trim()).append("\n");
            }
        }

        private static boolean isBlank(String s) {
            // 「为空」就按字面来：null 或只有空白。
            // 刻意<b>不</b>把「无」「没有」「不详」也算成空 —— 那是老人（或家属）明确填过的答案，
            // 含"确认过，没有"的意思，和"压根没填"是两回事：前者可以放心答，
            // 后者答了就是替他拍胸脯。这条分界也是上面那段"档案里为空就不写进 prompt"的同一把尺子。
            return s == null || s.trim().isEmpty();
        }
    }

    /**
     * RAG 流式问答：先发 meta（引用来源+药箱），再流式推送生成内容（打字机效果）
     * <p>
     * onEvent 回调 JSON 字符串事件：
     *   {"type":"meta","sources":[...],"userDrugs":[...]}
     *   {"type":"delta","content":"增量文本"}
     *   {"type":"done"}
     * LLM 不可用时（无 Key/失败）自动降级：meta 之后一次性推送本地知识直出，保证离线可用。
     */
    public void askStream(String question, Long userId, java.util.function.Consumer<String> onEvent) {
        // 0.5 安全防护：注入/危险请求直接拒绝，不检索不调用 LLM
        if (!SafetyGuard.isSafe(question)) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("type", "meta");
            meta.put("mode", RagAnswer.MODE_GUARDED);
            meta.put("userDrugs", new ArrayList<>());
            meta.put("sources", new ArrayList<>());
            try {
                onEvent.accept(objectMapper.writeValueAsString(meta));
            } catch (Exception e) {
                logger.error("[RAG] meta 序列化失败 - {}", e.getMessage());
            }
            sendDelta(onEvent, SafetyGuard.refusalMessage());
            onEvent.accept("{\"type\":\"done\"}");
            return;
        }
        // 0. 用户上下文 + 1. 检索（同步，快）
        List<String> userDrugs = loadUserDrugNames(userId);
        UserProfile profile = loadUserProfile(userId);

        // 问到「能不能吃」却没填过敏史 ⇒ 如实说答不了（与同步那条 ask() 同一个判据、同一句话）。
        // 必须放在安全防护之后：命中注入/危险请求的那一句，不该被这句顶掉。
        if (profile != null && profile.needsAllergyButBlank(question)) {
            logger.info("[RAG] 流式：问能不能吃但档案没填过敏史，如实拒答 - userId: {}", userId);
            try {
                Map<String, Object> meta = new HashMap<>();
                meta.put("type", "meta");
                meta.put("mode", MODE_NEED_PROFILE);
                meta.put("userDrugs", userDrugs);
                meta.put("sources", new ArrayList<>());
                onEvent.accept(objectMapper.writeValueAsString(meta));
            } catch (Exception e) {
                logger.error("[RAG] meta 序列化失败 - {}", e.getMessage());
            }
            sendDelta(onEvent, NO_ALLERGY_HISTORY_REPLY);
            onEvent.accept("{\"type\":\"done\"}");
            return;
        }

        RagSearchService.SearchResult searchResult = ragSearchService.search(question, topK);
        List<RagAnswer.Source> sources = toSources(searchResult.hits);

        // 2. meta 事件：前端先展示来源与药箱，再等正文
        try {
            Map<String, Object> meta = new HashMap<>();
            meta.put("type", "meta");
            meta.put("mode", searchResult.mode);
            meta.put("userDrugs", userDrugs);
            meta.put("sources", sources);
            onEvent.accept(objectMapper.writeValueAsString(meta));
        } catch (Exception e) {
            logger.error("[RAG] meta 序列化失败 - {}", e.getMessage());
        }

        if (sources.isEmpty()) {
            sendDelta(onEvent, "暂时没有找到与这个问题相关的用药资料，建议咨询医生或药师。");
            sendDelta(onEvent, "\n\n" + SafetyGuard.DISCLAIMER);
            onEvent.accept("{\"type\":\"done\"}");
            return;
        }

        // 3. 流式生成（逐块回调）
        StringBuilder received = new StringBuilder();
        deepSeekService.chatStream(buildSystemPrompt(),
                buildUserPrompt(question, searchResult.hits, userDrugs, profile),
                delta -> {
                    received.append(delta);
                    sendDelta(onEvent, delta);
                });

        // LLM 不可用：流式没有任何内容 → 本地知识直出（保证离线可用）
        if (received.length() == 0) {
            logger.warn("[RAG] 流式生成无内容，降级为本地知识直出");
            String fallback = SafetyGuard.appendDisclaimer(sources.get(0).getContent());
            sendDelta(onEvent, fallback);
        }
        onEvent.accept("{\"type\":\"done\"}");
    }

    private void sendDelta(java.util.function.Consumer<String> onEvent, String content) {
        try {
            Map<String, Object> delta = new HashMap<>();
            delta.put("type", "delta");
            delta.put("content", content);
            onEvent.accept(objectMapper.writeValueAsString(delta));
        } catch (Exception e) {
            logger.error("[RAG] delta 序列化失败 - {}", e.getMessage());
        }
    }

    /**
     * 构建系统提示（角色 + 引用 + 免责约束 + 档案优先）
     */
    private String buildSystemPrompt() {
        StringBuilder system = new StringBuilder();
        system.append("你是「安芯守护」的用药知识助手，服务对象是老年人及其家属。请遵守以下规则：\n");
        system.append("1. 只根据「参考资料」中的内容回答，参考资料中没有的信息，明确说'资料中没有提到'，不要编造；\n");
        system.append("2. 用通俗易懂的大白话回答，多打比方，避免专业术语；\n");
        system.append("3. 引用参考资料时用[1][2]编号标注来源；\n");
        system.append("4. 参考资料中与问题无关的条目（如提及完全不同的药品/疾病）不要引用，直接忽略，宁可少引；\n");
        system.append("5. 回答最后必须加上一句：以上信息仅供参考，具体用药请遵医嘱；\n");
        system.append("6. 不做诊断、不推荐替代治疗方案，遇到紧急情况提示立即就医；\n");
        // 第 7、8 条（2026-09-27 加）：档案是"这个人"的事实，参考资料是"这类药"的常识。
        // 只给参考资料时，模型会答出"芒果富含维生素"这种对其他人正确、对芒果过敏的他却危险的话——
        // 而且老人根本看不出哪里不对。所以要先比档案，命中就直接说不能。
        system.append("7. 老人问「这个东西我能不能吃/能不能喝/能不能和他正在吃的药一起吃」时，"
                + "必须先比对上面那段「这位老人的健康档案」——档案是这个人自己的事实，可以放心直接用："
                + "档案里记着他过敏或忌口的东西，第一句就明确说不能吃，并说明是「您档案里记着」；\n");
        system.append("8. 档案里提到的病（如高血压、糖尿病、肾功能不全）会影响能不能吃、能不能一起用，"
                + "回答时要一并考虑；档案里确实没有相关的记载，才按参考资料回答。");
        return system.toString();
    }

    /**
     * 构建用户提示（参考资料 + 健康档案 + 药箱上下文 + 问题）
     */
    private String buildUserPrompt(String question, List<VectorStore.ScoredChunk> hits,
                                   List<String> userDrugs, UserProfile profile) {
        StringBuilder user = new StringBuilder();
        user.append("参考资料：\n");
        for (int i = 0; i < hits.size(); i++) {
            user.append("[").append(i + 1).append("] ")
                    .append(hits.get(i).chunk.getTitle());
            if (hits.get(i).chunk.getSourceRef() != null && !hits.get(i).chunk.getSourceRef().isEmpty()) {
                user.append("（来源：").append(hits.get(i).chunk.getSourceRef()).append("）");
            }
            user.append("\n").append(hits.get(i).chunk.getContent()).append("\n\n");
        }
        // 档案排在药箱之前：它是"他这个人的底子"，药箱是"他眼下在吃的东西"，
        // 判断"能不能吃"时先看底子再看眼下在吃的
        if (profile != null) {
            String block = profile.toPromptBlock();
            if (!block.isEmpty()) {
                user.append(block).append("\n");
            }
        }
        if (userDrugs != null && !userDrugs.isEmpty()) {
            user.append("用户当前药箱正在服用的药：").append(String.join("、", userDrugs))
                    .append("。如果问题与这些药有关，请优先结合它们回答，让老人感觉你了解他的用药情况。\n\n");
        }
        user.append("老人的问题：").append(question);
        return user.toString();
    }

    private List<RagAnswer.Source> toSources(List<VectorStore.ScoredChunk> hits) {
        List<RagAnswer.Source> sources = new ArrayList<>(hits.size());
        for (VectorStore.ScoredChunk hit : hits) {
            sources.add(RagAnswer.Source.builder()
                    .title(hit.chunk.getTitle())
                    .sourceType(hit.chunk.getSourceType())
                    .content(truncate(hit.chunk.getContent(), 200))
                    .sourceRef(hit.chunk.getSourceRef())
                    .score(hit.score)
                    .build());
        }
        return sources;
    }

    private String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "…";
    }
}
