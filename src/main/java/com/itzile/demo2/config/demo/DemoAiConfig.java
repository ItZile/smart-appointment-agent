package com.itzile.demo2.config.demo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

/**
 * 【演示专用】AI 组件装配：用假 Embedding + 内存向量库，替代「Redis Stack + 真实向量模型」。
 *
 * <p>★ 为什么要单独一个 profile，而不是改默认配置：
 * 生产走 Redis Stack（HNSW 索引、可持久化、可横向扩展），演示走内存版（零依赖）。
 * <b>两者共用同一份 RagService / KnowledgeIngestService 代码</b> ——
 * 这正是"面向 VectorStore 接口编程"的价值：换掉底层实现，上层一行不用改。
 *
 * <p>★ 内存向量库的局限（演示时要主动说明）：
 * 进程重启即丢、不能多实例共享、不能持久化，数据量大时线性扫描会慢。
 */
@Slf4j
@Configuration
@Profile("demo")
public class DemoAiConfig {

    /**
     * ★ 标 {@code @Primary}：OpenAI 的自动配置也会注册一个 EmbeddingModel，
     * 若不标 primary，注入点会出现多个候选而启动失败。
     */
    @Bean
    @Primary
    public EmbeddingModel embeddingModel() {
        log.warn("【DEMO 模式】使用 MockEmbeddingModel（字符 n-gram 哈希），不调用任何外部向量服务");
        return new MockEmbeddingModel();
    }

    /**
     * ★ 标 {@code @Primary}：演示模式下如果 OpenAI/Redis 的 VectorStore 也被创建，
     * 注入点会出现多个候选而启动失败。标 primary 保证解析唯一。
     */
    @Bean
    @Primary
    public VectorStore vectorStore(EmbeddingModel embeddingModel) {
        log.warn("【DEMO 模式】使用 SimpleVectorStore（进程内内存向量库），数据重启即丢");
        return SimpleVectorStore.builder(embeddingModel).build();
    }
}
