package com.itzile.demo2.knowledge.dto;

import java.util.List;

/**
 * RAG 检索结果。
 *
 * <p>★ 为什么要包一层对象而不是直接返回 {@code List<Document>}：
 * <ol>
 *   <li>{@code Document} 带着向量与一堆 metadata，序列化进 Redis 又大又脆；</li>
 *   <li>缓存只需要"拼好的上下文 + 来源"，不需要原始向量；</li>
 *   <li>空结果也要能被缓存（防穿透），需要一个能表达"检索过但没有命中"的对象。</li>
 * </ol>
 *
 * @param query      原始查询（用于排查）
 * @param context    已拼接好的上下文文本
 * @param docCodes   命中的文档编号，便于溯源与合规审计
 * @param chunkCount 命中切片数；0 表示"检索过但没命中"
 */
public record RetrievedContext(String query, String context, List<String> docCodes, int chunkCount) {

    public boolean isEmpty() {
        return chunkCount <= 0 || context == null || context.isBlank();
    }

    public static RetrievedContext empty(String query) {
        return new RetrievedContext(query, "", List.of(), 0);
    }
}
