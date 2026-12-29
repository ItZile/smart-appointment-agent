package com.itzile.demo2.config.demo;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.util.ArrayList;
import java.util.List;

/**
 * 【演示专用】假 Embedding 模型：不联网、不需要 API Key。
 *
 * <p>★ 存在的意义：本地没有向量模型 Key 时，仍然能把
 * 「切块 → 向量化 → 入库 → 相似度检索 → 缓存」整条链路跑通并演示。
 *
 * <p>★ 它不是随机向量，而是**字符 n-gram 哈希**：
 * 把文本按单字与相邻二字切成片段，各自哈希到固定维度的桶里累加，再做 L2 归一化。
 * 这样"挂号时间"与"门诊挂号时间为上午8点"会因为共享 bigram（"挂号"/"号时"）而余弦相似度更高，
 * 检索结果对人类来说是可解释的，演示时不会出现"问什么都召回同一段"的尴尬。
 *
 * <p>⛔ 只能用于 demo / 单测，绝不能进生产：它没有任何语义理解能力。
 */
public class MockEmbeddingModel implements EmbeddingModel {

    /** 向量维度。真实 bge-m3 是 1024 维，这里取小值只为演示 */
    public static final int DIM = 256;

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<String> inputs = request.getInstructions();
        List<Embedding> embeddings = new ArrayList<>(inputs.size());
        for (int i = 0; i < inputs.size(); i++) {
            embeddings.add(new Embedding(vectorize(inputs.get(i)), i));
        }
        return new EmbeddingResponse(embeddings);
    }

    @Override
    public float[] embed(Document document) {
        return vectorize(document.getText());
    }

    @Override
    public int dimensions() {
        return DIM;
    }

    /** 单字 + 二字 bigram 哈希累加，再 L2 归一化 */
    private float[] vectorize(String text) {
        float[] vec = new float[DIM];
        if (text == null || text.isBlank()) {
            return vec;
        }
        String s = text.replaceAll("\\s+", "");
        for (int i = 0; i < s.length(); i++) {
            hashInto(vec, String.valueOf(s.charAt(i)), 1.0f);
            if (i + 1 < s.length()) {
                hashInto(vec, s.substring(i, i + 2), 1.5f);   // bigram 权重略高，语义更稳
            }
        }
        // L2 归一化：让余弦相似度等价于点积，便于阈值判断
        double norm = 0;
        for (float v : vec) {
            norm += (double) v * v;
        }
        norm = Math.sqrt(norm);
        if (norm > 0) {
            for (int i = 0; i < DIM; i++) {
                vec[i] = (float) (vec[i] / norm);
            }
        }
        return vec;
    }

    private void hashInto(float[] vec, String token, float weight) {
        int h = token.hashCode();
        // 双重哈希降低碰撞集中度
        int idx = Math.floorMod(h ^ (h >>> 16), DIM);
        vec[idx] += weight;
    }
}
