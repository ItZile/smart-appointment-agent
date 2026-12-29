package com.itzile.demo2.knowledge.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库灌库：切块 → 向量化 → 写入 Redis Stack。
 *
 * <p>★ 这一步的成本必须算清楚：**每个 chunk 都要调一次 Embedding 接口**。
 * 一份 20 页的文档切 300 块，就是 300 次（或按批量接口算）embedding 调用。
 * 所以入库必须是**离线/异步的运营动作**，绝不能挂在用户请求链路上。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeIngestService {

    private final VectorStore vectorStore;

    /**
     * 切块器参数（这里的分工，面试常被追问）：
     * <ul>
     *   <li>{@code chunkSize=400}：单块目标 token 数。太小语义被切碎、太大召回不准还费 token。</li>
     *   <li>{@code minChunkSizeChars=100}：小于这个字符数的碎片不单独成块，避免产生"嗯""好的"这种噪声块。</li>
     *   <li>{@code keepSeparator=true}：保留分隔符，避免把一句话从中间劈开。</li>
     * </ul>
     */
    private static final TokenTextSplitter SPLITTER = TokenTextSplitter.builder()
            .withChunkSize(400)
            .withMinChunkSizeChars(100)
            .withMinChunkLengthToEmbed(20)
            .withMaxNumChunks(5_000)
            .withKeepSeparator(true)
            .build();

    /**
     * 灌入一篇文档。
     *
     * @param docCode 稳定业务键（对应 t_knowledge_doc.doc_code）。
     *                ★ 一定要用业务键做 metadata，而不是数据库自增 id：
     *                换库/迁环境后 id 会变，而向量里的 metadata 不会跟着变。
     * @param docType 文档类型（就诊须知/科室介绍/医保政策/FAQ），用于检索时按类型过滤
     * @return 实际写入的切片数
     */
    public int ingest(String docCode, String title, String docType, String content) {
        if (content == null || content.isBlank()) {
            log.warn("灌库跳过：内容为空 docCode={}", docCode);
            return 0;
        }

        Document raw = new Document(content, new HashMap<>(Map.of(
                "docCode", docCode,
                "title", title,
                "docType", docType)));

        List<Document> chunks = SPLITTER.apply(List.of(raw));
        if (chunks.isEmpty()) {
            log.warn("灌库跳过：切块结果为空 docCode={}", docCode);
            return 0;
        }

        List<Document> enriched = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            Document c = chunks.get(i);
            Map<String, Object> meta = new HashMap<>(c.getMetadata());
            // ★ 切块器会丢掉部分父文档 metadata，必须在这里补回去，
            //   否则检索出来无法回溯是哪篇文档、第几块。
            meta.put("docCode", docCode);
            meta.put("title", title);
            meta.put("docType", docType);
            meta.put("chunkNo", i);
            enriched.add(new Document(c.getText(), meta));
        }

        vectorStore.add(enriched);
        log.info("知识入库完成 docCode={} 切片数={}", docCode, enriched.size());
        return enriched.size();
    }

    /**
     * 删除某文档的全部切片（重新灌库前必须先删，否则新旧切片会同时被召回）。
     *
     * <p>★ 这是 RAG 运维最容易漏的一步：只做 add 不做 delete，
     * 改一版文档后检索结果里会同时出现新旧两版内容，模型给出的答案自相矛盾。
     */
    public void deleteByDoc(String docCode) {
        vectorStore.delete(new FilterExpressionBuilder().eq("docCode", docCode).build());
        log.info("已删除文档切片 docCode={}", docCode);
    }
}
