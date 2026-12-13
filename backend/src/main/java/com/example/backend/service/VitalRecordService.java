package com.example.backend.service;

import com.example.backend.model.entity.VitalRecord;

import java.time.LocalDate;
import java.util.List;

/**
 * 老人自测体征记录（血压 / 血糖）的读写服务。
 *
 * <p><b>本接口只管"取数 / 存数"，不做判定、不拼文案</b>：
 * 判定在 {@code VitalThresholds}、对比分析与话术在 {@code VitalAnalysisService}。
 * 分开是因为判定标准要能被单测单独钉住，而话术经常改。
 *
 * <p><b>一天同一类型只有一行</b>（库里的唯一键 {@code uk_vital_day_type}）：
 * 所以这里没有"新增一条"，只有 {@link #saveOrUpdateToday} 的<b>覆盖</b>语义。
 */
public interface VitalRecordService {

    /**
     * 取"今天这一类型"的那一行 —— 覆盖写入与"第二次仍异常"的判定都靠它。
     *
     * @return 今天还没记过时返回 {@code null}（调用方据此区分"第一次"和"第二次"）
     */
    VitalRecord findToday(Long userId, String signType);

    /** 取某一天的那一行（对比昨天用；同一天只有一行，所以不需要"最近一次"的说法） */
    VitalRecord findByDate(Long userId, String signType, LocalDate date);

    /** 取最近一次（不限日期）—— AI 答"我血压多少"时念的就是它 */
    VitalRecord findLatest(Long userId, String signType);

    /**
     * 覆盖写入今天这一行：<b>今天已有则改它，没有则插一条</b>。
     *
     * <p>⚠️ 更新时<b>只写业务列</b>，{@code guardian_notified} 一律保持原值 ——
     * 口径是"同一人 同一类型 同一天 只通知一次"，老人下午又测一遍不该再惊动家属。
     *
     * <p>⚠️ 第二次录入<b>没报的列会被清空</b>（比如第一次填了脉搏、第二次没填，脉搏置空）——
     * 因为语义是"这一行现在代表最新那次测量"，不是"把两次合并"。所以这里显式 set 每一列，
     * 不走 {@code updateById} 的"非 null 才更新"策略。
     *
     * @param record 已经算好 {@code level} / {@code levelAgeBand} / {@code levelDiabetic} 的记录
     * @return 落库后的记录（带主键）
     */
    VitalRecord saveOrUpdateToday(VitalRecord record);

    /** 把某一行标记为"已通知家属"，返回是否真的改到了（0 行说明并发下已被改过） */
    boolean markGuardianNotified(Long recordId);

    /**
     * 最近 N 天（含今天）的全部记录，按测量时刻<b>倒序</b> —— 页面列表用。
     *
     * @param days 天数，如 7 表示"最近 7 天（含今天）"
     */
    List<VitalRecord> listRecent(Long userId, int days);

    /** 某个类型在某段日期内的记录，按测量时刻<b>正序</b> —— 算中位数、算完成情况用 */
    List<VitalRecord> listByTypeAndRange(Long userId, String signType, LocalDate from, LocalDate to);
}
