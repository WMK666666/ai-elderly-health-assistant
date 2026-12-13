package com.example.backend.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 家庭药箱实体类
 * 对应数据库表：user_medicine_box
 * 
 * @author backend
 * @since 1.0.0
 */
@Data
@TableName("user_medicine_box")
public class UserMedicineBox {

    private static final long serialVersionUID = 1L;

    /**
     * 主键ID
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 所属老人ID
     * 关联sys_user表的主键
     */
    @TableField("user_id")
    private Long userId;

    /**
     * 药品ID
     * 关联drug_base表的主键
     */
    @TableField("drug_id")
    private Long drugId;

    /**
     * 这一盒药叫什么。
     * <p>
     * <b>只有 {@link #drugId} 为空时才有值</b>——那代表"药品库里查不到这药"（老人说的名字库里没有，
     * AI 补全也没落库）。有 drug_id 的行刻意留空，名字一律以 {@code drug_base} 为准，
     * 免得同一件药因为入箱路径不同（手动搜 vs 语音说）而在界面上出现两个名字。
     * <p>
     * 从前这个名字被塞在 {@link #note} 里写成一段机器标记 {@code {AI药品:小柴胡颗粒}}（V16 迁移前的写法）。
     * 那套做法的代价：详情页把机器字显示给老人、改备注等于改药名、查重要在备注里做字符串匹配。
     * 取名字的口径见 {@code DrugDisplayName}。
     */
    @TableField("drug_name")
    private String drugName;

    /**
     * 每次用量
     * 如"一片"、"半片"，用户自定义的用量描述
     */
    @TableField("dosage")
    private String dosage;

    /**
     * 频率
     * 如"每日两次"，用药频率描述
     */
    @TableField("frequency")
    private String frequency;

    /**
     * 这盒药一天吃<b>哪几顿</b>，逗号分隔（{@code morning,noon,evening,before_bed}）。
     *
     * <p><b>为什么要有这一列</b>：{@link #frequency} 只说了"几顿"，没说"哪几顿"——
     * 「一天两次」可能是早上+晚上，也可能是中午+晚上，得让老人自己选一次。
     * 选完不记住的话，两条路都会把它丢掉：前端弹窗下次进来时段是空的；
     * 而语音那条，老人哪天改一次吃法就会被 {@code inferTimeSlots} 按频率重推回默认。
     *
     * <p><b>空 = 还没问过他</b>（迁移前的老数据全是空）⇒ 与加这一列之前行为完全一致：
     * 继续按 {@link #frequency} 推断。所以老数据不用回填。
     *
     * <p>它与 {@code frequency} 是"同一次问出来"的两半：几顿 + 哪几顿。
     * 读的口径见 {@code DrugBoxSlotParser.slotsOf}（有列读列、没列才推）。
     */
    @TableField("time_slots")
    private String timeSlots;

    /**
     * 开始服用日期
     * 用户开始服用该药品的日期
     */
    @TableField("start_date")
    private LocalDate startDate;

    /**
     * 预计结束日期
     * 用户预计停止服用的日期
     */
    @TableField("end_date")
    private LocalDate endDate;

    /**
     * 药品有效期
     * 药品本身的有效期截止日期
     */
    @TableField("expiry_date")
    private LocalDate expiryDate;

    /**
     * 总数量
     * 用户添加时填写的总片数/总瓶数
     */
    @TableField("total_quantity")
    private BigDecimal totalQuantity;

    /**
     * 剩余数量
     * 根据服药记录自动扣减
     */
    @TableField("remaining_quantity")
    private BigDecimal remainingQuantity;

    /**
     * 用户备注
     * 用户添加的额外说明或注意事项
     */
    @TableField("note")
    private String note;

    /**
     * 状态
     * active（使用中）/ stopped（已停用）
     * 默认值：active
     */
    @TableField("status")
    private String status;

    /**
     * 添加时间
     * 记录创建时自动生成
     */
    @TableField(value = "created_at", fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    /**
     * 药箱状态枚举
     */
    /**
     * 把「还没吃完」这一条判据加进查询条件：**剩余为空（数量没记清）或大于 0**。
     * <p>
     * <b>为什么这一段必须有、而且只能有一份（2026-09-19）</b>：
     * 吃完了的药是<b>改剩余量为 0</b> 来标记的，{@code status} 仍然躺着 {@code active}——
     * 记录本身不删，是刻意的（删了就查不出这盒药什么时候吃完的，家属端还要看）。
     * 于是凡是「这用户手头还有没有这盒药」的判断，都不能只看 status：
     * <ul>
     *   <li>只看 status ⇒ 加第二盒同名药时，被吃完的那条<b>算成重复</b>拦下来
     *       （老人说「我又买了一盒降压药」加不进去）；</li>
     *   <li>只看 status ⇒ 日历照样给吃完的药排明天的计划，
     *       软删除就成了「列表里看不见、日历里还在提醒」的一半真话。</li>
     * </ul>
     * 之前这条判据只写在药箱列表的 XML 里，而上面这两处走的是别的代码路径，
     * 于是漏了。收在这里，各处共用同一份。
     *
     * @param query 已经带上其它条件的查询（会在这个对象上追加条件）
     */
    public static void onlyUnfinished(LambdaQueryWrapper<UserMedicineBox> query) {
        query.and(w -> w.isNull(UserMedicineBox::getRemainingQuantity)
                .or().gt(UserMedicineBox::getRemainingQuantity, BigDecimal.ZERO));
    }

    /**
     * 按「谁先开封」排序用的先后：先加入的在前，同一时刻加入的按主键在前。
     * <p>
     * 同名多盒时用它挑出「正在吃的那一盒」（见 {@code PlanServiceImpl#findServingBoxItems}）。
     * 用 <b>id</b> 兜底而不是继续比 {@code createdAt}，是因为批量写入时两个时间可能完全相同，
     * 那时若不落到主键上，「哪一盒先吃」就会取决于数据库返回顺序——同一份数据会有两种排法。
     */
    public static int compareByOpenOrder(UserMedicineBox a, UserMedicineBox b) {
        LocalDateTime at = a.getCreatedAt();
        LocalDateTime bt = b.getCreatedAt();
        if (at != null && bt != null && !at.equals(bt)) {
            return at.compareTo(bt);
        }
        return Long.compare(idOrZero(a), idOrZero(b));
    }

    private static long idOrZero(UserMedicineBox box) {
        return box.getId() == null ? 0L : box.getId();
    }

    public enum Status {
        ACTIVE("active", "使用中"),
        STOPPED("stopped", "已停用");

        private final String code;
        private final String description;

        Status(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        public static Status fromCode(String code) {
            for (Status status : values()) {
                if (status.code.equals(code)) {
                    return status;
                }
            }
            return ACTIVE;
        }
    }
}
