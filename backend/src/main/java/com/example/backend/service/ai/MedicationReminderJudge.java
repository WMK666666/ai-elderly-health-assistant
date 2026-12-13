package com.example.backend.service.ai;

import com.example.backend.common.util.DoseTimeline;

import java.time.LocalDateTime;
import java.util.regex.Pattern;

/**
 * 一条 {@code elder_reminder} 是不是「吃药的事」，以及此刻还允不允许老人自己点完成。
 *
 * <p><b>为什么要把这两问单独收在一处（2026-09-24 少爷要求"堵死所有入口"）</b>：
 * 「这条提醒的完成能不能点」有<b>四个</b>入口要判 —— 老人端的到点窗按钮、时间线上的按钮、
 * 后端 {@code ElderReminderController}、后端 {@code ElderReminderServiceImpl#markDone}
 * （语音销账还走 {@link AiToolServiceImpl} 那一份）。判据一旦各写一份，
 * 就必然出现"按钮点不了、接口却放行"这种老人无从理解的矛盾。
 *
 * <p><b>两类提醒的规矩不一样，这是本类存在的理由</b>：
 * <ul>
 *   <li><b>吃药的事</b>（「提醒我吃降压药」）—— 窗口是 {@code [T-10, T+15)}，
 *       过了这顿归家属（服药时间是医嘱的一部分，见 {@link DoseTimeline} 的类注释）；</li>
 *   <li><b>别的提醒</b>（「下午三点复诊」「提醒我喝水」）—— 只卡下界。
 *       过了一天他才想起来点完成，这件事该让他办成：那不是服药，没有"医嘱时间"这回事。</li>
 * </ul>
 */
public final class MedicationReminderJudge {

    /**
     * 服药动词开头的正文（「吃阿司匹林」「服降压药」）。
     * <p>
     * 刻意<b>不含「喝」</b>：「提醒我喝水」是最常见的非用药提醒，
     * 被一句「我吃过了」销掉是荒唐的。
     */
    private static final Pattern TAKING_VERB = Pattern.compile("^\\s*[吃服嚼含]");

    private MedicationReminderJudge() {
    }

    /**
     * 这条提醒是不是「吃药的事」。
     * <p>
     * 两条判据任一成立即算：建的时候记了药名，或正文读起来是一次服药动作。
     * <p>
     * 第二条不能只看 {@link DrugNameSuggester#DRUG_WORD}（药/片/胶囊…那个"药品词"表）：
     * 老人说「提醒我吃阿司匹林」时，规则层按「宁可不填，不可填错」不填 drugName
     * （没有剂型后缀就认不出是不是药名），而「阿司匹林」里也没有任何药品词——
     * 只靠药品词判，这条提醒就永远销不掉，而那明明就是吃药。所以要看的其实是<b>动作</b>。
     * <p>
     * <b>药品词表不复制一份</b>：{@link DrugNameSuggester#DRUG_WORD} 是全库那一份
     * （见它自己的说明），这里只引用。
     */
    public static boolean isMedication(String content, String drugName) {
        if (drugName != null && !drugName.isBlank()) {
            return true;
        }
        String text = content == null ? "" : content;
        return DrugNameSuggester.DRUG_WORD.matcher(text).find()
                || TAKING_VERB.matcher(text).find();
    }

    /**
     * 这条提醒此刻还允许老人自己记「我完成了」吗。
     * <p>
     * 吃药的事 → {@link DoseTimeline#recordableDoseNow(LocalDateTime, LocalDateTime)}（两头卡）；
     * 别的提醒 → {@link DoseTimeline#recordableNow(LocalDateTime, LocalDateTime)}（只卡下界）。
     */
    public static boolean completableNow(String content, String drugName,
                                         LocalDateTime remindAt, LocalDateTime now) {
        return isMedication(content, drugName)
                ? DoseTimeline.recordableDoseNow(remindAt, now)
                : DoseTimeline.recordableNow(remindAt, now);
    }

    /**
     * 这条提醒是不是<b>已经过了「我吃了」那个窗口</b>（= 吃药的事，且到了 T+15 及以后）。
     * <p>
     * 用来把"过了这顿"与"还不到点"分开：两句话对老人完全相反
     * （「这顿药已经过了时候啦，请和家属确定」 vs 「还不到记的时候呢」）。
     */
    public static boolean pastDoseWindow(String content, String drugName,
                                         LocalDateTime remindAt, LocalDateTime now) {
        return isMedication(content, drugName) && DoseTimeline.pastRecordWindow(remindAt, now);
    }
}
