package com.example.backend.service.cache;

import com.example.backend.model.dto.DrugDetailResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;

/**
 * 药品详情的 Redis 缓存。
 * <p>
 * <b>为什么值得缓存：</b> {@code getDrugDetailByName} 在库里的字段不全时会调一次大模型补全
 * （DeepSeek，超时 30 秒）；库外的新药更是整份靠模型生成。老人问药的习惯恰恰是<b>翻来覆去问同一味药</b>
 * （「阿司匹林能不能吃」「那阿司匹林饭前还是饭后」），不缓存等于同一个问题反复付一次模型钱和几百毫秒。
 * <p>
 * <b>只缓"药是什么"，不缓"这个人怎么样"：</b> 缓的是通用名、成分、适应症、用法用量、注意事项这类
 * <b>药品自身的静态属性</b>，与哪位老人无关，30 分钟内不会变。
 * 药箱剩几粒、今天吃没吃、过敏史比对结果这类<b>用户态数据一律不进这里</b>——
 * 那些一变就必须立刻看见，缓一分钟都可能让老人听到"还能吃"。
 * <p>
 * <b>为什么不直接用 Spring 的 {@code @Cacheable}：</b> 本项目的 Redis 一直是<b>可降级</b>的
 * （限流器有本地兜底、待确认动作失败也不阻断主流程）。而 Spring Cache 在 Redis 连不上时会抛异常，
 * 等于"缓存坏了把查药整个带崩"。这里所有读写各自 try/catch，失败就当作没命中，继续查库。
 */
@Slf4j
@Component
public class DrugDetailCache {

    /**
     * 30 分钟。
     * <p>
     * 药品是参考数据，改动只发生在「AI 兜底把新药补进 drug_base」时，不属于分钟级变化；
     * 但也不能永久——一旦有人手工修了某条药的信息，最迟半小时要让所有人看到新的。
     */
    static final Duration TTL = Duration.ofMinutes(30);

    /**
     * v1 是格式版本号：以后 {@link DrugDetailResponse} 字段改了，改版本号即可让旧缓存自然作废，
     * 不必写迁移脚本去清 Redis。
     */
    private static final String PREFIX = "cache:drug-detail:v1:";

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public DrugDetailCache(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    /** 命中返回详情，未命中/Redis 异常一律返回 null（调用方继续查库）。 */
    public DrugDetailResponse get(String drugName) {
        String key = keyOf(drugName);
        if (key == null) {
            return null;
        }
        try {
            String json = redis.opsForValue().get(key);
            if (json == null || json.isEmpty()) {
                return null;
            }
            return objectMapper.readValue(json, DrugDetailResponse.class);
        } catch (Exception exception) {
            // 反序列化失败也要当作未命中：DTO 改字段后旧结构读不出来，是正常现象
            log.warn("药品详情缓存读取失败，按未命中处理: {}", exception.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 写入缓存。
     * <p>
     * 失败只记一条日志：缓存写不进去不该让这次查询失败——结果已经在手上，照常返回给老人。
     */
    public void put(String drugName, DrugDetailResponse detail) {
        String key = keyOf(drugName);
        if (key == null || detail == null) {
            return;
        }
        try {
            redis.opsForValue().set(key, objectMapper.writeValueAsString(detail), TTL);
        } catch (Exception exception) {
            log.warn("药品详情缓存写入失败（不影响本次返回）: {}", exception.getClass().getSimpleName());
        }
    }

    /**
     * 主动作废。
     * <p>
     * 目前没有调用点：AI 兜底落库那条路故意不缓存（见 {@code DrugServiceImpl#getDrugDetailByName}），
     * 所以不存在"写库后缓存还是旧的"这种局面。留着是给以后手工改药信息用的。
     */
    public void evict(String drugName) {
        String key = keyOf(drugName);
        if (key == null) {
            return;
        }
        try {
            redis.delete(key);
        } catch (Exception exception) {
            log.warn("药品详情缓存清除失败: {}", exception.getClass().getSimpleName());
        }
    }

    /**
     * 统一的键口径：去首尾空白 + 转小写。
     * <p>
     * 转小写是为了让「Aspirin」「aspirin」「ASPIRIN」命中同一条；中文不受影响。
     * 空名一律不缓存——那会把"没听清药名"的调用全部塞进同一个键。
     */
    private String keyOf(String drugName) {
        if (drugName == null || drugName.trim().isEmpty()) {
            return null;
        }
        return PREFIX + drugName.trim().toLowerCase(Locale.ROOT);
    }
}
