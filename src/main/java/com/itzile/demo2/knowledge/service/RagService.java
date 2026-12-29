package com.itzile.demo2.knowledge.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.itzile.demo2.common.constant.RedisKeyConst;
import com.itzile.demo2.knowledge.dto.RetrievedContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * RAG 检索服务：Caffeine(L1) → Redis(L2) → 向量库(L3)。
 *
 * <p>★ 为什么检索结果值得做三级缓存：
 * 导诊问题高度重复（"挂号几点开始""医保怎么报销"），
 * 而向量检索要调用 Embedding 接口 + 向量相似度计算，是整条链路里最贵的一步。
 * L1 命中是纳秒级、L2 是亚毫秒级，都能把这一步整段省掉。
 *
 * <p>★ 三级缓存各自的一致性策略必须不同，这才是"多级缓存"的难点：
 * <ul>
 *   <li>L1 Caffeine：进程内，**无法跨实例失效** → 只能靠 1 分钟短 TTL 兜；</li>
 *   <li>L2 Redis：跨实例共享，可主动 delete → 10 分钟 TTL + 写时删除；</li>
 *   <li>L3 向量库：真相来源，不做"缓存"。</li>
 * </ul>
 */
@Slf4j
@Service
public class RagService {

    /**
     * 召回条数。★ 不是越大越好：太多会引入噪声、拉低准确率，还白烧 token。
     *
     * <p>★ 这两个参数必须可配置，不能写死成常量：
     * 阈值高度依赖**具体 embedding 模型**的分数分布（bge-m3 的 0.7 与 Mock 向量的 0.7 完全不是一回事），
     * 而且换模型/换语料都要重新调。写死等于每次调参都要改代码重新发版。
     */
    private final int topK;
    private final double similarityThreshold;

    private static final Duration L2_TTL = Duration.ofMinutes(10);
    /** 空结果的缓存时间要短：只为挡住"同一句乱码被反复追问"的穿透 */
    private static final Duration L2_TTL_EMPTY = Duration.ofSeconds(30);

    private final VectorStore vectorStore;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Cache<String, RetrievedContext> ragCache;

    private final Counter l1Hit;
    private final Counter l2Hit;
    private final Counter l3Miss;

    public RagService(VectorStore vectorStore,
                      StringRedisTemplate redis,
                      ObjectMapper objectMapper,
                      Cache<String, RetrievedContext> ragCache,
                      MeterRegistry meterRegistry,
                      @Value("${demo2.rag.top-k:5}") int topK,
                      @Value("${demo2.rag.similarity-threshold:0.70}") double similarityThreshold) {
        this.vectorStore = vectorStore;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.ragCache = ragCache;
        this.topK = topK;
        this.similarityThreshold = similarityThreshold;
        this.l1Hit = Counter.builder("rag.cache.hit").tag("level", "l1").register(meterRegistry);
        this.l2Hit = Counter.builder("rag.cache.hit").tag("level", "l2").register(meterRegistry);
        this.l3Miss = Counter.builder("rag.cache.miss").tag("level", "l3").register(meterRegistry);
        log.info("RAG 检索参数：topK={} similarityThreshold={}", topK, similarityThreshold);
    }

    /**
     * 检索（三级缓存）。
     *
     * @param query 用户问题
     * @return 永不返回 null；未命中时返回 {@link RetrievedContext#empty(String)}
     */
    public RetrievedContext retrieve(String query) {
        if (query == null || query.isBlank()) {
            return RetrievedContext.empty("");
        }
        String key = normalize(query);

        // ---- L1：Caffeine，纳秒级，进程内 ----
        RetrievedContext l1 = ragCache.getIfPresent(key);
        if (l1 != null) {
            l1Hit.increment();
            return l1;
        }

        // ---- L2：Redis，亚毫秒级，跨实例 ----
        RetrievedContext l2 = readL2(key);
        if (l2 != null) {
            l2Hit.increment();
            ragCache.put(key, l2);          // 回填 L1，下次同实例直接命中
            return l2;
        }

        // ---- L3：向量库，真正花时间的地方 ----
        RetrievedContext fresh = searchVectorStore(query);
        l3Miss.increment();
        writeL2(key, fresh);
        ragCache.put(key, fresh);
        return fresh;
    }

    /**
     * 把检索结果拼成 Prompt 上下文。
     *
     * <p>★ 拼接时最重要的是**约束**而不是资料本身：
     * 只给资料不给"不许编造"的指令，模型在资料不足时会顺着常识编 ——
     * 这在医疗场景是不可接受的。
     */
    public String buildPromptContext(RetrievedContext ctx) {
        if (ctx == null || ctx.isEmpty()) {
            return """
                    【知识库】
                    本次未检索到相关资料。
                    请基于常识谨慎回答；涉及具体号源、价格、医保政策时，必须说明"请以医院官方信息为准"，不要编造具体数字。
                    """;
        }
        return """
                【知识库检索结果】以下是与用户问题最相关的院内资料，请严格据此回答：
                %s

                【回答约束】
                1) 只依据上述资料作答；资料中没有的内容，明确说"资料里没有提到"，不要编造。
                2) 不要出现"资料1"这类编号，用自然语言表述。
                3) 涉及具体就诊安排时，引导用户使用预约能力。
                """.formatted(ctx.context());
    }

    // ======================= L3：向量检索 =======================

    private RetrievedContext searchVectorStore(String query) {
        try {
            List<Document> docs = vectorStore.similaritySearch(
                    SearchRequest.builder()
                            .query(query)
                            .topK(topK)
                            .similarityThreshold(similarityThreshold)
                            .build());

            if (docs == null || docs.isEmpty()) {
                // ★ 空结果也要正常返回：让它被缓存 30 秒，挡住同一句无效提问的反复穿透
                return RetrievedContext.empty(query);
            }

            StringBuilder sb = new StringBuilder();
            List<String> docCodes = new ArrayList<>(docs.size());
            int i = 1;
            for (Document doc : docs) {
                String docCode = String.valueOf(doc.getMetadata().getOrDefault("docCode", "unknown"));
                docCodes.add(docCode);
                sb.append("【资料").append(i++).append("｜").append(docCode).append("】\n")
                        .append(doc.getText()).append("\n\n");
            }
            return new RetrievedContext(query, sb.toString().trim(), docCodes, docs.size());

        } catch (Exception e) {
            // ★ RAG 是"增强"，不是"必需"：向量库挂了也要让对话继续，
            //   退化成"没有知识库上下文"的回答，而不是把整个 Agent 打挂。
            log.error("向量检索失败，本次降级为无检索上下文 query={}", query, e);
            return RetrievedContext.empty(query);
        }
    }

    // ======================= L2：Redis =======================

    private RetrievedContext readL2(String key) {
        try {
            String json = redis.opsForValue().get(RedisKeyConst.ragCacheKey(key));
            return json == null ? null : objectMapper.readValue(json, RetrievedContext.class);
        } catch (Exception e) {
            // Redis 异常不能影响主流程：当作未命中，继续走 L3
            log.warn("读取 RAG L2 缓存失败，跳过 L2：{}", e.getMessage());
            return null;
        }
    }

    private void writeL2(String key, RetrievedContext ctx) {
        try {
            String json = objectMapper.writeValueAsString(ctx);
            Duration ttl = ctx.isEmpty() ? L2_TTL_EMPTY : jitter(L2_TTL);
            redis.opsForValue().set(RedisKeyConst.ragCacheKey(key), json, ttl);
        } catch (Exception e) {
            log.warn("写入 RAG L2 缓存失败，忽略：{}", e.getMessage());
        }
    }

    /**
     * TTL 加随机抖动。
     *
     * <p>★ 不加抖动的话，同一秒写入的一批 key 会在同一秒集体过期，
     * 瞬间全部打到 L3 向量库 —— 这就是**缓存雪崩**。
     */
    private Duration jitter(Duration base) {
        long extra = ThreadLocalRandom.current().nextLong(0, Math.max(base.getSeconds() / 5, 1) + 1);
        return base.plusSeconds(extra);
    }

    /**
     * 归一化：大小写、首尾与连续空白。让"腰疼 "与"腰疼"共用同一份缓存。
     *
     * <p>★★ 终检修复：**绝不在这里截断**。
     * 原实现把 query 截到 200 字符后再参与 key 计算，于是
     * "前 200 字相同、后面不同"的**两个不同问题会命中同一份缓存**，
     * 把 A 问题的检索结果当成 B 问题的上下文返回给用户 —— 静默答非所问，且极难发现。
     * key 已经用 SHA-256 定长，完全不需要截断。
     */
    private String normalize(String query) {
        return query.trim().replaceAll("\\s+", " ").toLowerCase();
    }

    /** 供运维/排查用：L1 命中率等统计 */
    public String cacheStats() {
        var s = ragCache.stats();
        return "L1 命中率=" + String.format("%.2f%%", s.hitRate() * 100)
                + " 请求=" + s.requestCount()
                + " 命中=" + s.hitCount()
                + " 淘汰=" + s.evictionCount();
    }
}
