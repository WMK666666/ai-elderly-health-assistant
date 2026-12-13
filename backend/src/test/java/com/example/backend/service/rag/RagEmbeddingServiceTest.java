package com.example.backend.service.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 问题向量缓存的边界测试。
 * <p>
 * 守两件事：<b>同一句话不重复算</b>（这正是缓存存在的理由），
 * 以及<b>缓存有上限</b>（否则「问过多少个不同问题就永久占多少内存」，长期跑会把容器撑爆）。
 */
class RagEmbeddingServiceTest {

    /** 走本地哈希方案，不碰网络，跑得快也不花钱 */
    private RagEmbeddingService localService() {
        RagEmbeddingService service = new RagEmbeddingService(new RestTemplate(), new ObjectMapper());
        ReflectionTestUtils.setField(service, "provider", "local-hash-fallback");
        return service;
    }

    @Test
    void 同一句话第二次直接命中缓存() {
        RagEmbeddingService service = localService();

        float[] first = service.embed("高血压平时要注意什么");
        float[] second = service.embed("  高血压平时要注意什么  "); // 首尾空白应被归一

        assertSame(first, second, "命中的应当是同一个数组，说明没有重新计算");
        assertEquals(1, service.cache.size());
    }

    @Test
    void 超过上限时淘汰最久未用的那条() {
        RagEmbeddingService service = localService();

        // 先放一条"老问题"，之后不再问它
        service.embed("老问题");
        assertTrue(service.cache.containsKey("老问题"));

        // 灌到刚好满上限：此时老问题仍在（还没超）
        for (int i = 0; i < RagEmbeddingService.MAX_CACHED_QUERIES - 1; i++) {
            service.embed("问题" + i);
        }
        assertEquals(RagEmbeddingService.MAX_CACHED_QUERIES, service.cache.size());
        assertTrue(service.cache.containsKey("老问题"), "刚好满的时候不该淘汰任何一条");

        // 再多一条：最久未用的"老问题"应当被顶掉
        service.embed("又一条新问题");
        assertEquals(RagEmbeddingService.MAX_CACHED_QUERIES, service.cache.size(), "条数不允许越界");
        assertFalse(service.cache.containsKey("老问题"), "最久未问的那条应被淘汰");
        assertTrue(service.cache.containsKey("又一条新问题"), "新写入的必须留着");
    }

    /**
     * 被访问过的条目要重新变"新"，否则热点问题会被误淘汰。
     */
    @Test
    void 访问过的条目不按写入时间淘汰() {
        RagEmbeddingService service = localService();

        service.embed("热点问题");
        for (int i = 0; i < RagEmbeddingService.MAX_CACHED_QUERIES - 1; i++) {
            service.embed("问题" + i);
        }
        // 再问一次热点问题 —— 它应当被移到队尾
        service.embed("热点问题");

        service.embed("挤掉一条");
        assertTrue(service.cache.containsKey("热点问题"), "刚被问过的热点问题不该被淘汰");
        assertNull(service.cache.get("问题0"), "该淘汰的是最久没被问的那条");
    }
}
