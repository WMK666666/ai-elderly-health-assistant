package com.example.backend.service.monitor;

import java.time.DayOfWeek;
import java.time.LocalDateTime;

/**
 * DeepSeek 官价与费用折算。
 * <p>
 * <b>价格来源：</b> DeepSeek 官方定价页（api-docs.deepseek.com/zh-cn/quick_start/pricing），
 * 2026-10-22 抓取，{@code deepseek-flash} 档。官方直接以人民币标价，不需要汇率折算 ——
 * 折算过一次就再也说不清"这个数是真花的钱还是我按某个汇率猜的"。
 * <p>
 * <b>为什么价格要写死在代码里、而不是每次去读官网：</b> 官网没有机器可读的价格接口。
 * 写死的代价是调价后要改一次代码；好处是任何一个"¥0.03"都能追溯到这张常量表。
 * 页面上会把这几个数字一起显示出来，看到的人可以自己核对是不是旧价。
 * <p>
 * <b>高峰/空闲：</b> 官方口径是北京时间周一至周五（不含法定节假日）9:00–12:00、14:00–18:00
 * 为高峰，其余时段（含周末与节假日）为空闲，空闲价是高峰价的一半。
 * <p>
 * ⚠️ <b>已知误差：不校正法定节假日。</b> 项目里没有节假日表，调休上班的周末会被算成空闲、
 * 春节这类长假会被算成高峰。影响量级：一天最多把 0.5 倍差价算错，且只在大规模使用时看得出来。
 * 要修就得引一张节假日表 —— 现阶段不值当，所以这里明写出来，不假装精确。
 */
public final class DeepSeekPricing {

    /** 官网定价页地址，页面上原样展示，方便核对"这价格是不是我贴的那一版"。 */
    public static final String SOURCE_URL = "https://api-docs.deepseek.com/zh-cn/quick_start/pricing";

    /** 取价日期：写死而不是用 LocalDate.now()，否则页面每天都显示"今天刚查过"。 */
    public static final String QUOTED_ON = "2026-10-22";

    /** 元 / 百万 tokens，下标 0=空闲 1=高峰。 */
    public static final double INPUT_CACHE_HIT_IDLE = 0.02;
    public static final double INPUT_CACHE_HIT_PEAK = 0.04;
    public static final double INPUT_CACHE_MISS_IDLE = 1.00;
    public static final double INPUT_CACHE_MISS_PEAK = 2.00;
    public static final double OUTPUT_IDLE = 4.00;
    public static final double OUTPUT_PEAK = 8.00;

    private DeepSeekPricing() {
    }

    /**
     * 是否处于高峰时段。传入的必须是<b>北京时间</b>（库里的 created_at 就是北京时间）。
     * <p>
     * 只看星期与小时，不看节假日 —— 见类注释里的已知误差。
     */
    public static boolean isPeak(LocalDateTime beijingTime) {
        if (beijingTime == null) {
            return false;
        }
        DayOfWeek day = beijingTime.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
            return false;
        }
        int hour = beijingTime.getHour();
        return (hour >= 9 && hour < 12) || (hour >= 14 && hour < 18);
    }

    /**
     * 一次调用的费用（元）。
     *
     * @param promptTokens     输入 token 总数（含缓存命中部分）
     * @param cachedTokens     其中缓存命中的部分
     * @param completionTokens 输出 token
     * @param peak             是否高峰时段
     */
    public static double cost(int promptTokens, int cachedTokens, int completionTokens, boolean peak) {
        int prompt = Math.max(promptTokens, 0);
        // 防止脏数据把命中数算得比总数还大，导致"未命中"变成负数、费用被抵掉
        int hit = Math.min(Math.max(cachedTokens, 0), prompt);
        int miss = prompt - hit;
        int output = Math.max(completionTokens, 0);
        double hitPrice = peak ? INPUT_CACHE_HIT_PEAK : INPUT_CACHE_HIT_IDLE;
        double missPrice = peak ? INPUT_CACHE_MISS_PEAK : INPUT_CACHE_MISS_IDLE;
        double outputPrice = peak ? OUTPUT_PEAK : OUTPUT_IDLE;
        return (hit / 1_000_000d) * hitPrice
                + (miss / 1_000_000d) * missPrice
                + (output / 1_000_000d) * outputPrice;
    }
}
