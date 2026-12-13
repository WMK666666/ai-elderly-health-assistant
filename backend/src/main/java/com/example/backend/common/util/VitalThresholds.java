package com.example.backend.common.util;

import com.example.backend.model.entity.VitalRecord.Level;
import com.example.backend.model.entity.VitalRecord.MeasureTiming;

import java.math.BigDecimal;

/**
 * 血压 / 血糖的<b>判定唯一真源</b>（2026-09-27 少爷拍板：按年龄分段 + 糖尿病切目标）。
 *
 * <p><b>所有阈值只写在这里</b>：要调标准就改这一个类，不允许别处再写一份数字
 * （项目吃过"两份真源、改一处漏一处"的亏）。
 *
 * <p>⚠️ <b>阈值改动不影响历史数据</b>：{@code elder_vital_record.level} 是写入时算好落库的，
 * 记录当时用了哪一档（{@code level_age_band} / {@code level_diabetic}）也一起存了。
 * 这正是"医生小结是<b>当时的判断</b>"的意思 —— 以后调整标准不能把历史结论改掉。
 *
 * <p><b>数字出处</b>：血压走《中国高血压防治指南》的老年分段降压目标；
 * 血糖「无糖尿病」一列为普通人群异常线，「有糖尿病」一列走《中国老年糖尿病诊疗指南(2021)》
 * 按健康状态分层的控制目标（本方案把健康状况按年龄粗映射：{@code <65}→良好 /
 * {@code 65–79}→中等 / {@code ≥80}→差 —— 严格来说该按健康状况评估，但库里没有那个字段）。
 * <p>⚠️ 上线前建议请医生过一遍。尤其"无糖尿病"的空腹 7.0 / 饭后 11.1 是糖尿病诊断线。
 */
public final class VitalThresholds {

    // ── 血压：重度偏高（两档年龄都不放宽 —— 180/110 以上属高血压急症范围） ──
    private static final int BP_CRITICAL_SYSTOLIC = 180;
    private static final int BP_CRITICAL_DIASTOLIC = 110;

    /** 舒张压偏高线：各年龄段统一 90 */
    private static final int BP_DIASTOLIC_HIGH = 90;

    /** 舒张压偏低线：各年龄段统一 60 */
    private static final int BP_DIASTOLIC_LOW = 60;

    private VitalThresholds() {
    }

    // ────────────────────────── 血压 ──────────────────────────

    /**
     * 判血压。
     *
     * <p>判定顺序 <b>critical → low → high → normal</b>，不是随意排的：
     * <ul>
     *   <li>{@code critical} 最优先 —— 高压 185 同时低压 55 时，该说的是"高得太多"，
     *       不是"有点低"；</li>
     *   <li>{@code low} 排在 {@code high} 前 —— 低血压会当场晕倒，比偏高更紧急。</li>
     * </ul>
     *
     * @param band 年龄档；{@code null} 视为 {@link VitalAgeBand#UNKNOWN}（走最敏感档）
     */
    public static Level assessBloodPressure(Integer systolic, Integer diastolic, VitalAgeBand band) {
        if (systolic == null || diastolic == null) {
            // 血压要两个数才算一次测量：少一个就"没法判"。
            // ⚠️ 这里返回"正常"而不是照着一个数判"偏高"，是因为结论会被念给老人、也会落库：
            //    他只听清了高压就说出来，我们按 150 报一句"有点高"，他要么白紧张，
            //    要么就按着这个结论去加药。缺的那一项由调用方（VitalRecordingService）反问他补上，
            //    补完再判 —— 那是另一个环节的事，不该在这里用一个半截的数下结论。
            return Level.NORMAL;
        }
        VitalAgeBand effective = band == null ? VitalAgeBand.UNKNOWN : band;
        effective = effective.effective();

        if (isAtLeast(systolic, BP_CRITICAL_SYSTOLIC) || isAtLeast(diastolic, BP_CRITICAL_DIASTOLIC)) {
            return Level.CRITICAL;
        }
        if (isBelow(systolic, systolicLowLine(effective)) || isBelow(diastolic, BP_DIASTOLIC_LOW)) {
            return Level.LOW;
        }
        if (isAtLeast(systolic, systolicHighLine(effective)) || isAtLeast(diastolic, BP_DIASTOLIC_HIGH)) {
            return Level.HIGH;
        }
        return Level.NORMAL;
    }

    /**
     * 收缩压"偏高"线：65 岁以下 140，65 岁以上 150。
     * <p>依据老年分段降压目标 —— 高龄老人血压压得过低，跌倒、晕厥风险更大，
     * 所以对 150 上下的容忍度更高。
     */
    static int systolicHighLine(VitalAgeBand band) {
        return band == VitalAgeBand.LT65 ? 140 : 150;
    }

    /**
     * 收缩压"偏低"线：80 岁及以上 100，其余 90。
     * <p>高龄老人 95 的收缩压已经不是"正常偏低"，而是"要慢点起、当心跌倒"的那个区间。
     */
    static int systolicLowLine(VitalAgeBand band) {
        return band == VitalAgeBand.GE80 ? 100 : 90;
    }

    // ────────────────────────── 血糖 ──────────────────────────

    /**
     * 判血糖。
     *
     * @param glucose  血糖值 mmol/L
     * @param timing   测量时机；{@code null} 或 {@link MeasureTiming#RANDOM} 按<b>非空腹</b>（宽松）处理，
     *                 并应当追问他到底是空腹还是饭后
     * @param band     年龄档；{@code null} 走最敏感档
     * @param diabetic 有没有糖尿病 —— <b>有则切到糖尿病患者控制目标</b>
     */
    public static Level assessBloodSugar(BigDecimal glucose, MeasureTiming timing,
                                         VitalAgeBand band, boolean diabetic) {
        if (glucose == null) {
            return Level.NORMAL;
        }
        VitalAgeBand effective = band == null ? VitalAgeBand.UNKNOWN : band;
        effective = effective.effective();

        double value = glucose.doubleValue();

        // ⚠️ 低血糖先判：老人低血糖会直接晕倒、摔伤，比高血糖危险得多。
        // ⚠️ 糖尿病档的低血糖线**不是**目标下限（目标下限 5.6 只是"理想控制"的下沿，
        //    空腹 5.0 对糖尿病老人说明控制得好，报"偏低"就是天天误报、最后他会把功能关掉）。
        if (value < sugarLowLine(effective)) {
            return Level.LOW;
        }
        boolean fasting = timing == MeasureTiming.FASTING;
        double highLine = sugarHighLine(effective, fasting, diabetic);
        // ⚠️ 两档"压线"的含义不同，不能统一成一个比较符（这是个很容易写错、又没人看得出来的一处）：
        //   · 无糖尿病那档给的是"异常线"—— 说法是「≥7.0 偏高」，达到即偏高；
        //   · 糖尿病那档给的是"控制目标上限"—— 说法是「目标 5.0–7.2」，
        //     7.2 本身**在达标区间里**，要 7.3 才算高。
        // 用错方向的话，糖尿病老人空腹正好 7.2 会被报"偏高"，而他其实是达标的。
        boolean over = diabetic ? value > highLine : value >= highLine;
        return over ? Level.HIGH : Level.NORMAL;
    }

    /** 低血糖线：越老越紧（<65: 3.9，65–79: 4.0，≥80: 4.4）—— 老人低血糖比高血糖危险 */
    static double sugarLowLine(VitalAgeBand band) {
        return switch (band) {
            case LT65 -> 3.9;
            case AGE_65_79 -> 4.0;
            default -> 4.4;
        };
    }

    /**
     * 血糖"偏高"线。
     *
     * <p><b>有糖尿病</b> ⇒ 走《中国老年糖尿病诊疗指南(2021)》的控制目标上限（按健康状态分层，
     * 本方案按年龄粗映射）。比普通人群线更宽松 —— 对糖尿病老人，"稍微高一点"是常态，
     * 标准定太严会天天报警。
     * <p><b>没有糖尿病</b> ⇒ 走普通人群异常线（空腹 7.0 是糖尿病诊断线）。
     *
     * @param fasting 是否空腹（只有点明"空腹"才算，其余按非空腹宽松处理）
     */
    static double sugarHighLine(VitalAgeBand band, boolean fasting, boolean diabetic) {
        if (diabetic) {
            return fasting
                    ? switch (band) {
                        case LT65 -> 7.2;
                        case AGE_65_79 -> 8.3;
                        default -> 10.0;
                    }
                    : switch (band) {
                        case LT65 -> 10.0;
                        case AGE_65_79 -> 11.1;
                        default -> 13.9;
                    };
        }
        return fasting
                ? switch (band) {
                    case LT65 -> 7.0;
                    case AGE_65_79 -> 7.8;
                    default -> 8.3;
                }
                : switch (band) {
                    case LT65 -> 11.1;
                    case AGE_65_79 -> 11.1;
                    default -> 13.9;
                };
    }

    // ────────────────────────── 小工具 ──────────────────────────

    private static boolean isAtLeast(Integer value, int threshold) {
        return value != null && value >= threshold;
    }

    private static boolean isBelow(Integer value, int threshold) {
        return value != null && value < threshold;
    }
}
