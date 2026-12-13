package com.example.backend.mapper;


import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.backend.model.entity.MedicationPlan;
import org.apache.ibatis.annotations.Param;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

public interface MedicationPlanMapper extends BaseMapper<MedicationPlan> {
    /**
     * 查询用户指定日期的所有未删除用药计划
     */
    List<MedicationPlan> selectUserDailyPlans(@Param("userId") Long userId, @Param("planDate") LocalDate planDate);

    /**
     * 查询用户一周内所有用药计划（<b>包括已删除的</b>）
     * <p>
     * <b>刻意连软删一起查</b>：一周用药记录要支持「撤销」——撤销掉的顿仍要显示出来（灰着），
     * 否则老人点了撤销、那一行直接从屏幕上消失，他以为记录丢了；同时也能避免"删了再建"时
     * 同一天同一顿并排出现两行。所以这条查询<B>只给"显示"用，绝不能用它算率</B>。
     */
    List<MedicationPlan> selectUserWeeklyPlans(@Param("userId") Long userId, @Param("startDate") LocalDate startDate, @Param("endDate") LocalDate endDate);

    /**
     * 查询用户一周内的用药计划，<b>排除软删</b>——只给统计用。
     * <p>
     * <b>为什么必须另开一条</b>（2026-09-25 少爷报的缺陷 1）：{@link #selectUserWeeklyPlans}
     * 带着软删行，而周报的按时率分母直接用了它 ⇒ 老人把某顿药删掉（改吃法、撤销）之后，
     * 那一行仍然占着分母，率被算小，家属看到的数字是错的。
     * 两条查询分工固定下来：<b>显示看 {@code selectUserWeeklyPlans}，算率看这条</b>。
     */
    List<MedicationPlan> selectUserWeeklyPlansActive(@Param("userId") Long userId, @Param("startDate") LocalDate startDate, @Param("endDate") LocalDate endDate);

    /**
     * 不经 @TableLogic 过滤，按 planId + userId 查一条
     * 给 action 接口用：撤销历史记录时，软删除的计划也允许操作
     */
    MedicationPlan selectByIdIgnoreDeleted(@Param("id") Long id, @Param("userId") Long userId);

    /**
     * 不经 @TableLogic 过滤，按 id 改 status
     * 给 action 接口用：撤销历史记录时，软删除的计划也允许改状态
     *
     * <p>⚠️ {@code updatedAt} 由 <b>Java 传进来</b>，不在 SQL 里写 {@code NOW()}：
     * MySQL 容器的会话时区是 <b>UTC</b>，{@code NOW()} 会写进 UTC 时间，
     * 与框架填充（{@code MyMetaObjectHandler}，业务时区）那一套混在一列里差 8 小时。
     */
    int updateStatusIgnoreDeleted(@Param("id") Long id, @Param("status") String status,
                                  @Param("updatedAt") LocalDateTime updatedAt);
}
