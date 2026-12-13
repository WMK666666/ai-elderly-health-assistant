package com.example.backend.model.enums;

/**
 * 提醒阶段枚举
 * none（未触发）/ pre_remind（提前提醒，T-10 分钟）/ due_now（到时提醒，T）/
 * remind_again（再次提醒，T+10 分钟）/ overdue（超时提醒，历史档）/ notify_family（T+15 分钟已通知家属）
 *
 * <p><b>四声的顺序不能乱</b>：{@link #REMIND_AGAIN} 是 2026-09-23 加的一档，
 * 它必须排在 {@link #DUE_NOW} 之后、{@link #NOTIFY_FAMILY} 之前 ——
 * 阶段推进是按 {@link #rank()} 只许往前走的，插错位置会让"再次提醒"永远轮不到。
 *
 * @author backend
 * @since 1.0.0
 */
public enum ReminderStage {

    NONE("none", "未触发"),
    PRE_REMIND("pre_remind", "提前提醒"),
    DUE_NOW("due_now", "到时提醒"),
    REMIND_AGAIN("remind_again", "再次提醒"),
    OVERDUE("overdue", "超时提醒"),
    NOTIFY_FAMILY("notify_family", "已通知家属");

    private final String code;
    private final String description;

    ReminderStage(String code, String description) {
        this.code = code;
        this.description = description;
    }

    /**
     * 阶段高低（只许往前走时用它比较）。
     * <p>
     * {@link #OVERDUE} 与 {@link #DUE_NOW} 同档：它只是老数据里的一个历史值
     * （当年"超时提醒"那一档已并入通知家属），同档才能让老行被"再次提醒"正常推着走。
     */
    public int rank() {
        return switch (this) {
            case NONE -> 0;
            case PRE_REMIND -> 1;
            case DUE_NOW, OVERDUE -> 2;
            case REMIND_AGAIN -> 3;
            case NOTIFY_FAMILY -> 4;
        };
    }

    public String getCode() {
        return code;
    }

    public String getDescription() {
        return description;
    }

    public static ReminderStage fromCode(String code) {
        if (code == null) {
            return NONE;
        }
        for (ReminderStage stage : values()) {
            if (stage.code.equals(code)) {
                return stage;
            }
        }
        return NONE;
    }
}
