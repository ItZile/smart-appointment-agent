package com.itzile.demo2.agent.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.itzile.demo2.agent.dto.VisitDraft;
import com.itzile.demo2.agent.dto.ChatReply;
import com.itzile.demo2.booking.dto.ScheduleCandidate;
import com.fasterxml.jackson.core.type.TypeReference;
import com.itzile.demo2.common.constant.RedisKeyConst;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 基于 Redis List 的多轮对话记忆（滑动窗口）。
 *
 * <p>★ 为什么必须做窗口裁剪：
 * 大模型的输入 token 是**线性计费**的，而且上下文越长越容易"忘了中间、只记住开头结尾"
 * （lost in the middle）。一个不裁剪的会话，第 30 轮时每问一句都要为前 29 轮付钱。
 * 保留最近 5 轮是"够用且便宜"的经验值。
 *
 * <p>★ 存储结构选择：
 * <pre>
 *   key   = demo2:chat:memory:{conversationId}
 *   type  = List，LPUSH 写入（新消息在头部，天然 O(1)）
 *   trim  = LTRIM 0 9  → 只保留最近 10 条 = 5 轮（user + assistant 各算 1 条）
 * </pre>
 * 用 List 而不是 ZSet/Hash：会话记忆只需要"按时间顺序取最近 N 条"，
 * List + LTRIM 是 O(1) 头插 + O(1) 裁剪，比 ZSet 更省空间。
 */
@Slf4j
@Component
public class RedisChatMemory implements ChatMemory {

    /** 保留轮数 */
    private static final int MAX_ROUNDS = 5;
    /** 一条 user + 一条 assistant 算一轮，故保留条数 = 轮数 × 2 */
    public static final int MAX_MESSAGES = MAX_ROUNDS * 2;

    /** 会话空闲过期时间：防止 Redis 里堆满"只聊了一句就再也没回来"的会话 */
    private static final Duration TTL = Duration.ofHours(2);

    // 同一轮的用户消息和回复一起写入，防止并发请求的两组消息交错。
    private static final DefaultRedisScript<Long> APPEND = new DefaultRedisScript<>("""
            redis.call('LPUSH', KEYS[1], unpack(ARGV, 3))
            redis.call('LTRIM', KEYS[1], 0, tonumber(ARGV[1])-1)
            redis.call('EXPIRE', KEYS[1], ARGV[2])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    // 最新助手消息同时携带草稿和唯一版本。比较快照头后再提交，避免慢请求覆盖新条件。
    private static final DefaultRedisScript<Long> COMMIT = new DefaultRedisScript<>("""
            if (redis.call('LINDEX', KEYS[1], 0) or '') ~= ARGV[1] then return 0 end
            redis.call('LPUSH', KEYS[1], ARGV[2], ARGV[3])
            redis.call('LTRIM', KEYS[1], 0, tonumber(ARGV[4])-1)
            redis.call('EXPIRE', KEYS[1], ARGV[5])
            return 1
            """, Long.class);

    public record Snapshot(String head, List<Message> messages, VisitDraft draft) {}

    public Snapshot snapshot(String scope) throws JsonProcessingException {
        var raw = redis.opsForList().range(RedisKeyConst.chatMemoryKey(scope), 0, MAX_MESSAGES - 1);
        if (raw == null || raw.isEmpty()) return new Snapshot("", List.of(), VisitDraft.EMPTY);
        String head = raw.get(0);
        var node = objectMapper.readTree(head).get("draft");
        var draft = node == null ? VisitDraft.EMPTY : objectMapper.treeToValue(node, VisitDraft.class);
        return new Snapshot(head, ordered(raw), draft);
    }

    public record Offer(String id, List<ScheduleCandidate> rows, long expiresAt) {}
    public record Selection(ScheduleCandidate schedule, String token, String requestKey, long expiresAt) {}

    public boolean commit(String scope, Snapshot before, String input, ChatReply reply)
            throws JsonProcessingException {
        String user = objectMapper.writeValueAsString(Map.of("t", "USER", "c", input));
        Map<String,Object> data = new HashMap<>();
        data.put("t", "ASSISTANT");
        data.put("c", reply.answer());
        data.put("draft", reply.draft());
        data.put("version", java.util.UUID.randomUUID().toString());
        if (reply.offerId() != null) {
            data.put("offer", new Offer(reply.offerId(), reply.schedules(),
                    System.currentTimeMillis() + Duration.ofMinutes(5).toMillis()));
        }
        String assistant = objectMapper.writeValueAsString(data);
        return Long.valueOf(1).equals(redis.execute(COMMIT, List.of(RedisKeyConst.chatMemoryKey(scope)),
                before.head(), user, assistant, Integer.toString(MAX_MESSAGES), Long.toString(TTL.toSeconds())));
    }

    // 只允许选择最新一轮候选。LSET 保留原 TTL，也使仍在生成中的旧对话无法覆盖选择。
    private static final DefaultRedisScript<Long> SELECT = new DefaultRedisScript<>("""
            if redis.call('LINDEX', KEYS[1], 0) ~= ARGV[1] then return 0 end
            redis.call('LSET', KEYS[1], 0, ARGV[2])
            return 1
            """, Long.class);

    public String latest(String scope) {
        return redis.opsForList().index(RedisKeyConst.chatMemoryKey(scope), 0);
    }

    public boolean select(String scope, String head, Selection selection) throws JsonProcessingException {
        // 直接序列化强类型选择，避免金额经中间树节点丢失小数位。
        Map<String,Object> updated = objectMapper.readValue(head, new TypeReference<>() {});
        updated.put("selection", selection);
        return Long.valueOf(1).equals(redis.execute(SELECT, List.of(RedisKeyConst.chatMemoryKey(scope)),
                head, objectMapper.writeValueAsString(updated)));
    }

    public void resetAgent(String scope) {
        redis.delete(RedisKeyConst.chatMemoryKey(scope));
    }
    private final ObjectMapper objectMapper;

    public RedisChatMemory(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    @Override
    public void add(String conversationId, List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        String key = RedisKeyConst.chatMemoryKey(conversationId);
        try {
            List<String> args = new ArrayList<>();
            args.add(Integer.toString(MAX_MESSAGES));
            args.add(Long.toString(TTL.toSeconds()));
            for (Message message : messages) {
                String payload = serialize(message);
                if (payload != null) {
                    args.add(payload);
                }
            }
            if (args.size() > 2) redis.execute(APPEND, List.of(key), args.toArray());
        } catch (Exception e) {
            // ★ 记忆是"锦上添花"：Redis 挂了可以丢记忆，但不能让对话失败
            log.error("写入对话记忆失败 conversationId={}", conversationId, e);
        }
    }

    @Override
    public List<Message> get(String conversationId) {
        String key = RedisKeyConst.chatMemoryKey(conversationId);
        try {
            List<String> raw = redis.opsForList().range(key, 0, MAX_MESSAGES - 1);
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }
            return ordered(raw);
        } catch (Exception e) {
            log.error("读取对话记忆失败，本次按无记忆处理 conversationId={}", conversationId, e);
            return List.of();
        }
    }

    private List<Message> ordered(List<String> raw) {
            List<Message> ordered = new ArrayList<>(raw.size());
            for (int i = raw.size() - 1; i >= 0; i--) {
                Message m = deserialize(raw.get(i));
                if (m != null) {
                    ordered.add(m);
                }
            }
            return ordered;
    }

    @Override
    public void clear(String conversationId) {
        try {
            redis.delete(RedisKeyConst.chatMemoryKey(conversationId));
        } catch (Exception e) {
            log.warn("清除对话记忆失败 conversationId={}", conversationId, e);
        }
    }

    /**
     * 序列化。
     *
     * <p>★ 刻意不用 Jackson 直接序列化 {@code Message} 接口：
     * 它是多态类型（UserMessage/AssistantMessage/ToolResponseMessage…），
     * 直接序列化需要配置类型信息，且框架版本变化极易导致反序列化失败。
     * 只存"类型 + 文本"这种稳定结构，反而更可靠。
     *
     * <p>★ 代价要说明：**工具调用（toolCalls）与多模态内容不会进记忆**。
     * 对"导诊对话"这种以自然语言为主的场景足够；若要回放工具调用链，需改用
     * Spring AI 官方的 chat-memory-repository 实现。
     */
    private String serialize(Message message) {
        try {
            MessageType type = message.getMessageType();
            // SYSTEM 消息由系统提示词每轮重新注入，不需要存
            if (type == MessageType.SYSTEM || type == MessageType.TOOL) {
                return null;
            }
            Map<String, String> payload = new HashMap<>(2);
            payload.put("t", type.name());
            payload.put("c", message.getText());
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            log.warn("消息序列化失败，跳过该条：{}", e.getMessage());
            return null;
        }
    }

    private Message deserialize(String json) {
        try {
            Map<?, ?> payload = objectMapper.readValue(json, Map.class);
            String type = String.valueOf(payload.get("t"));
            String text = String.valueOf(payload.get("c"));
            return switch (MessageType.valueOf(type)) {
                case USER -> new UserMessage(text);
                case ASSISTANT -> new AssistantMessage(text);
                case SYSTEM -> new SystemMessage(text);
                default -> null;
            };
        } catch (Exception e) {
            log.warn("消息反序列化失败，跳过该条：{}", e.getMessage());
            return null;
        }
    }
}
