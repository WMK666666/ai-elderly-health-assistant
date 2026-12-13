package com.example.backend.model.dto;

import com.example.backend.model.entity.UserMedicineBox;
import lombok.Data;

import javax.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * 添加药品到药箱请求DTO
 */
@Data
public class AddMedicineRequest {

    /**
     * 药品基础库ID（AI搜索到的药品可能为空）
     */
    private Long drugId;

    /**
     * 每次用量（如"1片""5ml"）。
     * <p>
     * <b>可以为空 = 「老人没答上来」，不是「不用吃」。</b>（V13 迁移已把该列放开为可空。）
     * 家里备的药常常答不出用法——一盒创可贴说不出「一次几片」——而<b>用法的真源是用药日历</b>：
     * 日历行的 {@code dosage_at_time} 才是「这顿吃多少」，药箱只需回答
     * 「一共有多少、什么时候过期」。留空时那个字段就只影响药箱列表的显示。
     */
    @Size(max = 50, message = "每次用量最多 50 个字符")
    private String dosage;

    /**
     * 服用频率（如"每日两次""睡前"）。可空，理由同 {@link #dosage}；
     * 频率的真源是日历行的 {@code time_slot}（上午/中午/晚上/睡前）。
     */
    @Size(max = 50, message = "服用频率最多 50 个字符")
    private String frequency;

    /**
     * 开始服用日期（默认当前日期 yyyy-MM-dd）
     */
    private String startDate;

    /**
     * 预计结束日期
     */
    private String endDate;

    /**
     * 药品有效期（触发临期提醒的核心字段）。
     * <p>
     * <b>可以为空 = 「不知道」，不是「不过期」。</b>老人往往看不清药盒上的小字，
     * 而编造一个默认值会真的改变行为：每日复制计划的定时任务会把 {@code expiryDate <= 今天}
     * 的药排除出当日计划，所以假值要么让过期药继续被排进计划（老人吃过期药），
     * 要么把本来还能吃的药静默停掉。留空则那个判断会跳过（它自带 {@code expiryDate != null}），
     * 行为是安全的——代价只是这盒药不再有临期预警。
     */
    private String expiryDate;

    /**
     * 总数量（如30片、60片）。<b>这是「加药箱」现在唯一的数量类必填项</b>（另一项是药名）。
     * <p>
     * 可以为空 = 「不知道」，但留空是最后一步的退让，不是首选：
     * 先取老人说的数；他答不上来时，AI 会照药品库的规格把问题问得更好答
     * （「一盒是 9 袋，您买了几盒？」——只需答盒数，不必数袋数，见 {@code PackageSizeParser}）；
     * 仍然问不出来才留空。**刻意不补默认值**：编一个数字出来，
     * 「还能吃几天」就成了假警报，比没有预警更糟（与 {@link #expiryDate} 同一条原则）。
     */
    private BigDecimal totalQuantity;

    /**
     * 备注说明（最长500字符）
     */
    private String note;

    /**
     * 药品名称（AI搜索或手动输入的药品名称，用于在药品ID为空时显示）
     */
    private String drugName;

    /**
     * 药品名称（兼容字段，与drugName相同）
     */
    private String name;

    /**
     * 药品规格（如"0.25g*20片"）
     */
    private String spec;

    /**
     * 生产厂家
     */
    private String manufacturer;

    /**
     * 状态，默认 active（对应 UserMedicineBox.Status.ACTIVE）
     */
    private String status = UserMedicineBox.Status.ACTIVE.getCode();
}
