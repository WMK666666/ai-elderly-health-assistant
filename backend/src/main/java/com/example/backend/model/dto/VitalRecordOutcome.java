package com.example.backend.model.dto;

import lombok.Builder;
import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 录一次体征的结果 —— 页面与语音两条路共用同一个返回。
 *
 * <p>两条路的差异只在"怎么呈现"：语音把 {@link #message} 念出来，页面把它弹成提示；
 * 里面的判定、话术、是否通知了家属则完全一致（都出自 {@code VitalRecordingService}）。
 */
@Data
@Builder
public class VitalRecordOutcome {

    /** 录进去了没有。{@code false} 只有一种原因：数字不全，需要反问他 */
    private boolean success;

    /**
     * 缺的是哪一项，取值 {@code signType / systolic / diastolic / glucose}；不缺时为 null。
     * <p>页面据此把对应输入框标红，语音链路据此组织反问 —— <b>不靠解析 message 里的文字</b>
     * （那样改一个字就崩）。
     */
    private String needInfoField;

    /** 给老人念 / 显示的话（已组织好：复述数字 + 结论 + 建议，或反问） */
    private String message;

    /** 落库后的记录主键 */
    private Long recordId;

    // ── 判定留痕 ──

    private String signType;

    private String signTypeLabel;

    private String level;

    private String levelLabel;

    /** 用的哪一档年龄标准 */
    private String ageBand;

    private String ageBandLabel;

    /** 是否按糖尿病目标判的 */
    private boolean diabetic;

    /** 这次记的数值写法，如 {@code "150/95"} */
    private String reading;

    // ── 分析（与页面显示的是同一份） ──

    private String summary;

    private String advice;

    private String spokenText;

    // ── 家属通知 ──

    /** 是否因为"今天第二次仍异常"通知了家属 */
    private boolean guardianNotified;

    /** 今天是不是已经记过一次了（这次是覆盖修改） */
    private boolean secondTimeToday;

    /** 给 AI 工具返回用的 data 段（不要塞 null，模型会照着编） */
    public Map<String, Object> toDataMap() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("signType", signType);
        data.put("signTypeLabel", signTypeLabel);
        data.put("reading", reading);
        data.put("level", level);
        data.put("levelLabel", levelLabel);
        data.put("ageBand", ageBand);
        data.put("diabetic", diabetic);
        data.put("secondTimeToday", secondTimeToday);
        data.put("guardianNotified", guardianNotified);
        if (summary != null) {
            data.put("summary", summary);
        }
        if (advice != null) {
            data.put("advice", advice);
        }
        if (spokenText != null) {
            data.put("spokenText", spokenText);
        }
        if (needInfoField != null) {
            data.put("needInfoField", needInfoField);
        }
        return data;
    }
}
