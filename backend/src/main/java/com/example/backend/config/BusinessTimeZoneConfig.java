package com.example.backend.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;

import javax.annotation.PostConstruct;
import java.time.ZoneId;
import java.util.TimeZone;

/**
 * 全应用统一按北京时间（Asia/Shanghai）运行 —— 在这里设一次，所有"没带时区"的时间就都对了。
 *
 * <p><b>为什么必须有这个类（2026-09-26 少爷拍板修）</b>
 *
 * <p>容器（Docker 官方镜像）默认跑在 <b>UTC</b>，而项目里时间字段一律是
 * {@code LocalDateTime}（<b>不带时区</b>）—— 这种"墙上时间"取的是 <b>JVM 默认时区</b>。
 * 于是同一个库里同时躺着两种时间：
 * <ul>
 *   <li><b>业务判定</b>（服药时段、起止日、提醒时刻）走
 *       {@code LocalDate/LocalDateTime.now(ZoneId.of("Asia/Shanghai"))} —— 一直是对的，
 *       跟容器时区无关；</li>
 *   <li><b>框架自动填充的</b> {@code created_at} / {@code updated_at} 走
 *       {@code MyMetaObjectHandler} 里的 {@code LocalDateTime.now()} —— 容器是 UTC，
 *       于是存进去的是 <b>UTC 墙上时间</b>，却被当北京时间读出来。</li>
 * </ul>
 *
 * <p><b>症状</b>：通知/列表的"x 小时前"比真实早 8 小时。
 * <b>实测铁证</b>：北京 00:31 跑的一次软删，行的 {@code updated_at} 记成了 16:31。
 *
 * <p><b>为什么设在 {@code @PostConstruct} 里，而不是改 compose 的 {@code TZ}</b>：
 * <ol>
 *   <li>跟着 jar 走，不挂在部署环境上 —— 换镜像、换机器都不会退回 UTC；</li>
 *   <li>单元测试也能覆盖到，测出来的行为与线上一致；</li>
 *   <li>定时任务（{@code @Scheduled} 的 cron 在没写 {@code zone} 时用 JVM 默认时区）
 *       也会跟着变成北京时间。本类的 {@code @PostConstruct} 发生在
 *       {@code ContextRefreshedEvent}（Spring 注册定时任务的时刻）之前，所以顺序是安全的。</li>
 * </ol>
 *
 * <p>⚠️ <b>改时区只影响"同一个瞬间怎么写下来"，不影响任何瞬间本身</b>，
 * 所以业务逻辑（今天该吃哪顿、几点提醒）在改前改后都算不出不同的结果。
 * 真正被修正的是 {@code created_at} / {@code updated_at} / {@code confirmed_at}
 * 这类"没带时区"的落库值。
 */
@Configuration
public class BusinessTimeZoneConfig {

    private static final Logger logger = LoggerFactory.getLogger(BusinessTimeZoneConfig.class);

    /**
     * 业务时区<b>真源</b>。
     *
     * <p>新代码请引用它，不要再各写一份 {@code ZoneId.of("Asia/Shanghai")} ——
     * 历史上至少 6 个类各写了一份（{@code ElderReminderController}、{@code DrugBoxSlotParser}、
     * {@code AiToolServiceImpl}、{@code VoiceCommandService}、{@code VoiceDrugNameResolver}、
     * {@code DrugCourseDraft}），要换时区就得改六处，那是迟早要出错的结构。
     */
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    @PostConstruct
    public void applyBusinessTimeZone() {
        TimeZone previous = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone(BUSINESS_ZONE));
        logger.info("业务时区已生效 - 由 {} 改为 {}（Asia/Shanghai）", previous.getID(), TimeZone.getDefault().getID());
    }
}
