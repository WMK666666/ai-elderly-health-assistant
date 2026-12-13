package com.example.backend.model.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 体征记录列表里的一行 —— <b>结论词与日期标签都由后端算好</b>。
 *
 * <p>⚠️ 为什么不让前端拿 {@code level} 自己映射成"正常/偏高"：
 * 那样前端就多了一份映射表，后端加了第四种档次（{@code critical}）时前端会显示原样的
 * {@code critical} 给老人看 —— 而这不是文案问题，是"两份真源"的老坑
 * （AI 带路的 {@code data.spot} 就是这么坏的：后端算了、前端另存一份，改一处漏一处）。
 */
@Data
@Builder
public class VitalRecordView {

    private Long id;

    private String signType;

    /** 血压 / 血糖 */
    private String signTypeLabel;

    private Integer systolic;

    private Integer diastolic;

    private Integer pulse;

    private BigDecimal glucose;

    /** 空腹 / 饭后 / 随机 / 睡前（血糖才有，可能为 null） */
    private String measureTimingLabel;

    /** normal / high / low / critical */
    private String level;

    /** 正常 / 偏高 / 偏低 / 重度偏高 */
    private String levelLabel;

    /** 这一行是异常的吗（页面据此上色，不用前端再判一次档次） */
    private boolean abnormal;

    private LocalDateTime measuredAt;

    /**
     * 这一行归属的<b>哪一天</b>（{@code yyyy-MM-dd}）。
     *
     * <p>⚠️ 别看 {@code measuredAt} 只差一个时分秒就拿它截前 10 位当日期 ——
     * 唯一键是 {@code (user_id, sign_type, record_date)}，"同一天只留一行"说的是
     * {@code record_date} 这一列。前端要按天把格子排出来，认的是<b>这个键</b>，
     * 不是"几点几分量的"。两者今天恰好同源，哪天分开算就是一处静默的错格。
     */
    private String recordDate;

    /** 日期标签：今天 / 昨天 / 9月25日 —— 后端按北京时间算，"今天"的定义只有一处 */
    private String dateLabel;

    /** 时刻，如 {@code 08:12} */
    private String timeLabel;

    /** 数值写法，如 {@code 150/95} 或 {@code 8.9} */
    private String reading;

    /** voice / manual */
    private String source;
}
