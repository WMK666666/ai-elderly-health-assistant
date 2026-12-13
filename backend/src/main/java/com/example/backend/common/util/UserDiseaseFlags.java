package com.example.backend.common.util;

import com.example.backend.model.entity.SysUser;

/**
 * 「这个人有没有某个慢病」的<b>唯一判据</b>。
 *
 * <p><b>为什么要有这个类（2026-09-27）</b>：{@code sys_user.chronic_diseases} 是自由文本
 * （前端 15 个固定选项用「、」拼起来，如 {@code "高血压、糖尿病"}），
 * 判"有没有糖尿病"只能靠 {@code contains}。
 *
 * <p>而项目里原本<b>已经有一处</b>同样的判据（{@code DeepSeekServiceImpl} 的药物-疾病冲突检测里
 * {@code diseaseLower.contains("糖尿病")}）。本项目的规矩是
 * <b>同一条说法不许两处各判</b> —— 两处各写一份，改一处漏一处，最后变成"同一个老人，
 * 冲突检测说他有糖尿病、血糖判定说他没"。
 *
 * <p>所以把判据收到这里，冲突检测与血糖判定<b>共用同一处</b>。
 *
 * <p>⚠️ 判断的是"文本里有没有这几个字"，不是结构化字段。所以：
 * <ul>
 *   <li>{@code null} / 空串 ⇒ 一律 {@code false}（<b>没填 = 不知道</b>，不当成"没有"，
 *       调用方该按更严格的一侧兜底）；</li>
 *   <li>老人自己手输的其它写法（如"2型糖尿病""糖尿病史"）都能被 {@code contains("糖尿病")} 命中。</li>
 * </ul>
 */
public final class UserDiseaseFlags {

    /** 糖尿病 —— 血糖判定要按它切换目标（糖尿病患者控制目标 vs 普通人群异常线） */
    public static final String DIABETES = "糖尿病";

    /** 高血压 */
    public static final String HYPERTENSION = "高血压";

    /** 冠心病 */
    public static final String CORONARY_HEART_DISEASE = "冠心病";

    /** 慢性肾病 —— 用药安全评估要看它 */
    public static final String CHRONIC_KIDNEY_DISEASE = "慢性肾病";

    /** 慢性肝病 */
    public static final String CHRONIC_LIVER_DISEASE = "慢性肝病";

    private UserDiseaseFlags() {
    }

    /**
     * 慢病史文本里是否含某个关键词（大小写不敏感，对中文无影响、对英文成分有意义）。
     *
     * @param chronicDiseases 慢病史原文，可为 {@code null}
     * @param keyword         关键词，如 {@link #DIABETES}
     */
    public static boolean contains(String chronicDiseases, String keyword) {
        if (chronicDiseases == null || chronicDiseases.isBlank() || keyword == null || keyword.isBlank()) {
            return false;
        }
        return chronicDiseases.toLowerCase().contains(keyword.toLowerCase());
    }

    /** 这个人有没有糖尿病（慢病史原文版） */
    public static boolean hasDiabetes(String chronicDiseases) {
        return contains(chronicDiseases, DIABETES);
    }

    /** 这个人有没有糖尿病（实体版） */
    public static boolean hasDiabetes(SysUser user) {
        return user != null && hasDiabetes(user.getChronicDiseases());
    }
}
