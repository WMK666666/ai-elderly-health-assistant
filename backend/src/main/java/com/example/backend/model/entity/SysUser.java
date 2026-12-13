package com.example.backend.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 用户实体类
 * 对应数据库表：sys_user
 *
 * @author backend
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_user")
public class SysUser extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /**
     * 用户ID（雪花算法生成）
     * 用于对外暴露的用户标识
     */
    @TableField("user_id")
    private Long userId;

    /**
     * 登录名
     * 唯一约束，用于用户登录认证
     */
    @TableField("username")
    private String username;

    /**
     * 加密密码
     * 存储经过加密处理的用户密码，不可明文存储
     */
    @TableField("password")
    private String password;

    /**
     * 真实姓名/称呼
     * 用户的实际姓名或常用称呼
     */
    @TableField("real_name")
    private String realName;

    /**
     * 手机号
     */
    @TableField("phone")
    private String phone;

    /**
     * 年龄
     * 用户年龄，可选字段
     */
    @TableField("age")
    private Integer age;

    /**
     * {@link #age} 的<b>生效日</b>（申报 / 修改年龄那天，北京时间）。
     *
     * <p><b>为什么要它（2026-09-27 少爷拍板「过年自动加一岁」）</b>：
     * {@code age} 是<b>死值</b> —— 老人 2026 年填 79，到 2027 年这里还是 79，
     * 而本项目的健康判定恰好按年龄分档，跨了档就会一直用旧标准。
     *
     * <p>改成"填生日"能解决，但<b>老人多半记不清自己的生日</b>（本项目的真实用户特征），
     * 所以走另一条路：<b>注册还是填年龄，之后每年春节自动长一岁</b> ——
     * 对老人来说"过一年长一岁"是天经地义的，他不会有疑问。
     *
     * <p>算法见 {@code UserAgeResolver}：
     * {@code 当前年龄 = age + 「本列之后到今天，过了几个春节」}。
     *
     * <p>⚠️ <b>年龄必须走 {@code UserAgeResolver.currentAge(...)} 取，不要直接读 {@link #age}</b> ——
     * 否则会出现"个人信息页显示 79、健康记录按 80 判定"，就是 {@code data.spot} 那次的
     * 两份真源老坑。唯一的例外是个人信息页的输入框回显（那是在回显他自己填的东西，性质不同）。
     */
    @TableField("age_set_at")
    private LocalDate ageSetAt;

    /**
     * 性别：male/female
     */
    @TableField("gender")
    private String gender;

    /**
     * 身高（cm）
     * 用于BMI/剂量计算等用药评估
     */
    @TableField("height")
    private BigDecimal height;

    /**
     * 体重（kg）
     * 用于BMI/剂量计算等用药评估
     */
    @TableField("weight")
    private BigDecimal weight;

    /**
     * 过敏史描述
     * 如"青霉素过敏"，用于用药安全提醒
     */
    @TableField("allergy_history")
    private String allergyHistory;

    /**
     * 慢性病史描述
     * 如"高血压、糖尿病"，用于用药安全评估
     */
    @TableField("chronic_diseases")
    private String chronicDiseases;

    /**
     * 肾功能状态
     * normal/mild_impairment/moderate_impairment/severe_impairment/unknown
     */
    @TableField("kidney_function")
    private String kidneyFunction;

    /**
     * 肝功能状态
     * normal/mild_impairment/moderate_impairment/severe_impairment/unknown
     */
    @TableField("liver_function")
    private String liverFunction;

    /**
     * 是否孕期：0否/1是
     */
    @TableField("is_pregnant")
    private Integer isPregnant;

    /**
     * 是否哺乳期：0否/1是
     */
    @TableField("is_breastfeeding")
    private Integer isBreastfeeding;

    /**
     * 是否吸烟：0否/1是
     */
    @TableField("is_smoking")
    private Integer isSmoking;

    /**
     * 是否饮酒：0否/1是
     */
    @TableField("is_drinking")
    private Integer isDrinking;

    /**
     * 角色
     * elder（老人）/ family（家属）
     * 默认值：elder
     */
    @TableField("role")
    private String role;

    /**
     * 最后活跃时间
     * 记录用户最后一次操作的时间，用于家属端展示"最近活跃"
     */
    @TableField("last_active_time")
    private LocalDateTime lastActiveTime;

    /**
     * 家属绑定的老人ID（自关联）
     * 用于建立家属与老人之间的关联关系
     */
    @TableField("bind_elder_id")
    private Long bindElderId;

    

    /**
     * 用户角色枚举
     */
    public enum Role {
        ELDER("elder", "老人"),
        FAMILY("family", "家属");

        private final String code;
        private final String description;

        Role(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        public static Role fromCode(String code) {
            for (Role role : values()) {
                if (role.code.equals(code)) {
                    return role;
                }
            }
            return ELDER;
        }
    }

    /**
     * 器官功能状态枚举
     */
    public enum OrganFunction {
        NORMAL("normal", "正常"),
        MILD("mild_impairment", "轻度不全"),
        MODERATE("moderate_impairment", "中度不全"),
        SEVERE("severe_impairment", "重度不全"),
        UNKNOWN("unknown", "不详");

        private final String code;
        private final String description;

        OrganFunction(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public String getCode() {
            return code;
        }

        public String getDescription() {
            return description;
        }

        public static OrganFunction fromCode(String code) {
            if (code == null) {
                return UNKNOWN;
            }
            for (OrganFunction v : values()) {
                if (v.code.equalsIgnoreCase(code)) {
                    return v;
                }
            }
            return UNKNOWN;
        }
    }
}