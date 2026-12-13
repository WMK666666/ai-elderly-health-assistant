package com.example.backend.service;

import com.example.backend.model.dto.AddMedicineRequest;
import com.example.backend.model.dto.MedicineBoxResponse;
import com.example.backend.model.dto.MedicineQuantityAdjust;
import com.example.backend.model.dto.MedicineShortageWarningDTO;
import com.example.backend.model.dto.UpdateMedicineRequest;

import java.util.List;

/**
 * 药箱服务接口
 */
public interface MedicineBoxService {

    /**
     * 添加药品到药箱
     *
     * @param userId  用户ID
     * @param request 添加药品请求
     */
    void addMedicineToBox(Long userId, AddMedicineRequest request);

    /**
     * 往药箱加一盒药，并同时排进今天的用药日历（一次事务）。
     * <p>
     * <b>为什么这两件事要合起来做一个方法：</b>
     * 只加药箱不排日历，药不会出现在「今日用药」里，也不会产生任何提醒——
     * 老人说「帮我加一盒药」，他要的是「到点提醒我吃」，不是「药箱里多一行」。
     * 而分开做就会留下半成品：加完药箱、排日历那一步失败了，药箱里躺着一个永远不会提醒的药，
     * 从界面上看却「加成功了」。
     *
     * @param timeSlots 今天要排的时段（由服用频率推出，如 [morning, evening]）；
     *                  传空表表示这盒药先只记药箱、不进日历（例如「必要时服用」这类没有固定时段的）
     * @return 新药箱条目的主键 id
     */
    Long addMedicineWithPlan(Long userId, AddMedicineRequest request, List<String> timeSlots);

    /**
     * 改药箱条目，并把<b>明天起</b>的服药时段按新用法重排（一次事务）。
     * <p>
     * <b>为什么只动明天：</b>今天的计划行老人已经在看了，上午那顿甚至吃过了。
     * 改一次用法就把今天已发生的计划删掉重排，等于抹掉他的服药记录。
     * 但也不能只改药箱——明日计划的时段是从「最近几天的计划行」复制出来的
     * （见 {@code PlanServiceImpl.generateDailyPlanFromMedicineBox}），
     * 不动那些行的话，频率改了也只会照旧提醒，老人会以为改没生效。
     *
     * @param timeSlots 新用法对应的时段；传 null 或空表表示只改药箱字段、不重排
     */
    void updateMedicineWithPlan(Long userId, Long boxId, UpdateMedicineRequest request,
                                List<String> timeSlots);

    /**
     * 获取药箱列表
     *
     * @param userId 用户ID
     * @param status 状态过滤（active/stopped/all），默认为 active
     * @return 药箱列表
     */
    List<MedicineBoxResponse> getMedicineBoxList(Long userId, String status);

    /**
     * 搜索药箱中药品
     *
     * @param userId 用户ID
     * @param keyword 搜索关键词，支持模糊匹配药品名称、用量或备注
     * @param status 状态过滤（active/stopped/all），默认为 active
     * @return 匹配的药箱条目列表
     */
    List<MedicineBoxResponse> searchMedicineBox(Long userId, String keyword, String status);

    /**
     * 修改药箱条目
     *
     * @param userId 用户ID
     * @param boxId  药箱条目ID
     * @param request 更新请求（支持部分字段更新）
     */
    void updateMedicineBoxEntry(Long userId, Long boxId, UpdateMedicineRequest request);

    /**
     * 删除药箱条目（逻辑删除，将状态改为 stopped）
     *
     * @param userId 用户ID
     * @param boxId  药箱条目ID
     */
    void deleteMedicineBoxEntry(Long userId, Long boxId);

    /**
     * 获取今日新过期的药品列表
     *
     * @param userId 用户ID
     * @return 今日新过期的药品列表（status=stopped 且 expiryDate <= 今天）
     */
    List<MedicineBoxResponse> getTodayExpiredMedicines(Long userId);

    /**
     * 获取缺药预警列表
     * 基于服用频率、每次剂量和剩余药量计算剩余天数，
     * 返回剩余天数小于7天的活跃药品预警
     *
     * @param userId 用户ID（雪花算法ID）
     * @return 缺药预警列表，按剩余天数升序排列
     */
    List<MedicineShortageWarningDTO> getShortageWarnings(Long userId);

    /**
     * 把药箱里每种药「还能吃几天」算一遍，**不限**「只报不足 7 天的」。
     * <p>
     * 给 AI 回答老人「我这个药还能吃多久」用：那种还有一个多月的药压根不进缺药预警，
     * 而老人问的就是它。算法与 {@link #getShortageWarnings} 共用一份，只是不加那道筛选；
     * 算不出（没排日历 / 剩余量为 NULL）的药不出现在结果里，下游就不会拿瞎算的数去念。
     *
     * @param userId 用户ID
     * @return 每种药的剩余天数（未筛选）
     */
    List<MedicineShortageWarningDTO> getStockDaysOverview(Long userId);

    /**
     * 改某一盒药的「还剩多少」（三种改法见 {@link MedicineQuantityAdjust}）。
     * <p>
     * 三条判据都只在这一个出口里实现，别在调用方各算一遍：
     * <ul>
     *   <li>{@code deduct}：剩多少**没记清**（NULL）时没法减 —— 直接报错让他数一下，
     *       绝不先补一个默认值再减（补出来的数是假的，后面一路错下去）；
     *       减到负数一律**夹到 0**（掉了 5 片而只剩 2 片，那就是空了）。</li>
     *   <li>{@code set}：他数出来的数直接写；给负数就拒绝。</li>
     *   <li>{@code clear}：写成 NULL。注意 MyBatis-Plus 的 {@code updateById} 只更新非 null 字段，
     *       所以这条路必须显式 set null，不能走 {@link #updateMedicineBoxEntry}。</li>
     * </ul>
     * <b>只动剩余量</b>：一共买了多少（totalQuantity）是历史事实，掉了几片不改它。
     *
     * @param userId  用户ID
     * @param boxId   药箱条目ID
     * @param adjust  怎么改
     * @return 改完之后还剩多少（清空返回 null）
     */
    java.math.BigDecimal adjustRemainingQuantity(Long userId, Long boxId, MedicineQuantityAdjust adjust);
}
