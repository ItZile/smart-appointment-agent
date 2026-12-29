package com.itzile.demo2.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.itzile.demo2.knowledge.dto.RetrievedContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * L1 本地缓存配置（Caffeine）。
 *
 * <p>★ 为什么 TTL 只给 1 分钟：
 * Caffeine 是**进程内**缓存，多实例之间天然不共享 —— 一台机器上更新了知识库，
 * 另一台机器的 L1 完全不知情，且**没有任何办法主动失效它**。
 * 所以 L1 的正确用法是：<b>容忍短暂不一致，用极短 TTL 把不一致窗口压到可接受范围</b>。
 *
 * <p>★ 反面教材：把知识库检索结果的 TTL 设成 1 小时，然后发现"改了文档 AI 还按老的答"，
 * 运维只能重启所有实例 —— 这就是"用缓存换性能"没算清代价。
 */
@Configuration
public class CaffeineCacheConfig {

    /** 单实例最大条目数：检索结果不大，5000 条足够挡住热查询 */
    public static final long RAG_CACHE_MAX_SIZE = 5_000L;

    /** ★ L1 一致性容忍窗口：1 分钟 */
    public static final Duration RAG_CACHE_TTL = Duration.ofMinutes(1);

    /**
     * 空结果的 L1 TTL：30 秒，与 L2 保持一致。
     *
     * <p>★ 终检修复：原来所有条目共用 1 分钟。
     * 但"没检索到"是个**很可能马上变真**的结论（知识库正被灌入、或用户换了个措辞），
     * 让它和正常结果一样缓存 1 分钟，会放大"刚灌完库却查不到"的错觉。
     * 空结果只用于挡穿透，理应用更短的 TTL。
     */
    public static final Duration RAG_CACHE_EMPTY_TTL = Duration.ofSeconds(30);

    /**
     * RAG 检索结果缓存。
     *
     * <p>{@code recordStats()} 不是可选项：不记统计就无法回答
     * "缓存到底有没有用、命中率多少" —— 没有命中率数据的多级缓存等于没做。
     *
     * <p>★ 用 {@code expireAfter(Expiry)} 而不是 {@code expireAfterWrite}：
     * 后者只能给所有条目一个统一 TTL，而"空结果"和"正常结果"需要不同的过期时间。
     */
    @Bean("ragCache")
    public Cache<String, RetrievedContext> ragCache() {
        return Caffeine.newBuilder()
                .maximumSize(RAG_CACHE_MAX_SIZE)
                .expireAfter(new Expiry<String, RetrievedContext>() {
                    @Override
                    public long expireAfterCreate(String key, RetrievedContext value, long currentTime) {
                        Duration ttl = (value == null || value.isEmpty())
                                ? RAG_CACHE_EMPTY_TTL : RAG_CACHE_TTL;
                        return ttl.toNanos();
                    }

                    @Override
                    public long expireAfterUpdate(String key, RetrievedContext value,
                                                  long currentTime, long currentDuration) {
                        return expireAfterCreate(key, value, currentTime);
                    }

                    @Override
                    public long expireAfterRead(String key, RetrievedContext value,
                                                long currentTime, long currentDuration) {
                        // 读不续期：否则热点 key 永不失效，一致性窗口被无限拉长
                        return currentDuration;
                    }
                })
                .recordStats()
                .build();
    }
}
