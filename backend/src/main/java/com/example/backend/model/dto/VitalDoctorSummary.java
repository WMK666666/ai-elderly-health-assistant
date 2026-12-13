package com.example.backend.model.dto;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDate;

/**
 * 「给医生看」的小结 —— <b>后端直接产出一段纯文本</b>，前端原样显示。
 *
 * <p><b>为什么是纯文本、而不是让前端拿结构化数据去拼</b>：这一屏的用途极其单一 ——
 * 老人坐在医生对面，掏手机、点一下、把屏幕递过去。段落顺序、缩进、"判定标准"那一行
 * 一个都不能错位；交给前端拼就等于多一份真源，改一处漏一处（{@code data.spot} 那次的教训）。
 * 纯文本还有个好处：整段可直接截图、可复制进任何文档。
 */
@Data
@Builder
public class VitalDoctorSummary {

    /** 整段小结文本，前端原样显示 */
    private String text;

    /** 推算后的当前年龄（可能为 null = 没填年龄） */
    private Integer age;

    /** 判定用的年龄档中文名，如「65-79岁」 */
    private String ageBandLabel;

    /** 是否按糖尿病目标判的 */
    private boolean diabetic;

    /** 统计区间起（含） */
    private LocalDate from;

    /** 统计区间止（含） */
    private LocalDate to;
}
