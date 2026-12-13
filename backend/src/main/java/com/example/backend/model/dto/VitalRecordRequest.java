package com.example.backend.model.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 录入一次体征的请求 —— <b>页面按钮与语音两条路共用</b>。
 *
 * <p>页面走 HTTP 表单（{@code VitalRecordController}）、语音走 AI 工具
 * （{@code VitalToolHandler.record_vital_sign}），但两者都收敛到
 * {@code VitalRecordingService.record(...)} —— 判定标准、覆盖规则、家属通知
 * <b>只有那一处实现</b>。
 *
 * <p>⚠️ 这是刻意的：项目里"同一条说法两处各判"踩过好几次坑，
 * 而这里更严重 —— 页面按一套标准判"偏高"、语音按另一套判"正常"的话，
 * 老人先听语音说没事、再看见页面写偏高，他不知道该信哪个。
 *
 * <p>⚠️ <b>数字不全时不要替他补</b>：{@code systolic} 与 {@code diastolic} 必须成对出现，
 * 缺一个就应当反问他（页面表单本来就校验，语音那条路要靠这个判断）。
 */
@Data
public class VitalRecordRequest {

    /** 体征类型：blood_pressure / blood_sugar */
    private String signType;

    /** 高压/收缩压 mmHg（血压必填） */
    private Integer systolic;

    /** 低压/舒张压 mmHg（血压必填） */
    private Integer diastolic;

    /** 脉搏 次/分（血压可选，老人不填就不传） */
    private Integer pulse;

    /** 血糖值 mmol/L（血糖必填） */
    private BigDecimal glucose;

    /** 测量时机：fasting / after_meal / random / before_bed（血糖用，可不传） */
    private String timing;

    /**
     * 录入来源：voice / manual（默认 manual）。
     * <p>只用于留痕与分析，不参与判定 —— 判定标准不该因为"从哪儿录进来的"而不同。
     */
    private String source;
}
