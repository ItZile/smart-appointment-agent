package com.itzile.demo2.common.constant;

/**
 * Redis key 约定。
 *
 * <p>★ 统一在这里拼 key，不要在各处手写字符串：
 * 一旦某个地方拼错（如少了个冒号），Redis 不会报错，只会"看起来没库存"，
 * 排查成本极高。
 *
 * <p>命名规范：`业务域:用途:业务id`，冒号分层，便于 SCAN 与可视化工具分组。
 */
public final class RedisKeyConst {

    private RedisKeyConst() {
    }

    /**
     * 号源余量（String）。
     *
     * <p>★ 注意 `{}` 是 Redis Cluster 的 <b>hash tag</b>，不是装饰：
     * 同一个 Lua 脚本里传的多个 key 若落在不同 slot，集群会直接报
     * {@code CROSSSLOT Keys in request don't hash to the same slot}。
     * 用 `{scheduleId}` 把 stock 与 dedup 强行绑到同一 slot，脚本才能在集群模式下执行。
     */
    private static final String BOOKING_STOCK_FMT = "demo2:booking:{%d}:stock";

    /** 已抢到该排期的 userId 集合（Set），与 stock 同 slot */
    private static final String BOOKING_DEDUP_FMT = "demo2:booking:{%d}:dedup";

    /**
     * 去重集合 TTL：3 天。
     *
     * <p>★ 真实项目应"算到就诊日结束"，这里取常量是为了不在抢号热路径上多一次 DB 读；
     * 即使这里提前过期，DB 的 `uk_user_schedule` 唯一索引仍会兜住重复占号 —— 见 Phase 1 实测。
     */
    public static final long DEDUP_TTL_SECONDS = 3L * 24 * 3600;

    public static String stockKey(Long scheduleId) {
        return String.format(BOOKING_STOCK_FMT, scheduleId);
    }

    public static String dedupKey(Long scheduleId) {
        return String.format(BOOKING_DEDUP_FMT, scheduleId);
    }

    /**
     * 延时取消 ZSet（全局单 key，member = appointmentNo|scheduleId|userId，score = 到期时间戳）。
     *
     * <p>★ 这个 key 是潜在热点：所有排期的延时任务都写它。
     * 数据量大时应按 scheduleId 取模拆成 N 个 key（如 delay:0 ~ delay:7）分散写入压力。
     */
    private static final String DELAY_ZSET = "demo2:booking:delay";

    public static String delayZSetKey() {
        return DELAY_ZSET;
    }

    /** RAG 检索结果的 L2 缓存前缀 */
    private static final String RAG_CACHE_PREFIX = "demo2:rag:ctx:";

    /** 多轮对话记忆前缀 */
    private static final String CHAT_MEMORY_PREFIX = "demo2:chat:memory:";

    /**
     * RAG L2 缓存 key。
     *
     * <p>★ 为什么对 query 做哈希而不是直接拼原文：
     * 用户问题里可能有空格、换行、emoji，甚至几 KB 的长文本；
     * 直接做 key 会出现超长 key、不可读的转义，还可能撞上 Redis 的 key 长度限制。
     * 用 SHA-256 前 32 位十六进制，既固定长度又几乎不可能碰撞。
     *
     * <p>★ 为什么不直接用 {@code String.hashCode()}：int 只有 32 位，
     * 几万个问题就可能撞一次，撞了就会**把 A 问题的上下文回答给 B 问题** ——
     * 这种错误在医疗场景是事故，不是 bug。
     */
    public static String ragCacheKey(String normalizedQuery) {
        return RAG_CACHE_PREFIX + sha256Hex(normalizedQuery).substring(0, 32);
    }

    /** 多轮对话记忆 key（Redis List） */
    public static String chatMemoryKey(String conversationId) {
        return CHAT_MEMORY_PREFIX + conversationId;
    }

    /** 滑动窗口限流前缀 */
    private static final String RATE_LIMIT_PREFIX = "demo2:rl:";

    /**
     * 限流 key：{@code demo2:rl:{方法名}:{身份}}。
     *
     * <p>★ 按"接口 + 身份"两段拼：
     * 只按身份限流会让用户抢号被限后连查科室都查不了；
     * 只按接口限流则等于全局限流，一个人能把所有人挤掉。
     */
    public static String rateLimitKey(String name, String identity) {
        return RATE_LIMIT_PREFIX + name + ":" + identity;
    }

    private static String sha256Hex(String input) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            // SHA-256 是 JDK 必备算法，走到这里说明运行环境异常；退化为 hashCode 保证可用
            return Integer.toHexString(input.hashCode()) + "000000000000000000000000";
        }
    }
}
