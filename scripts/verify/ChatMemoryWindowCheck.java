import com.fasterxml.jackson.databind.ObjectMapper;
import com.itzile.demo2.agent.memory.RedisChatMemory;
import com.itzile.demo2.common.constant.RedisKeyConst;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 *  RedisChatMemory 滑动窗口实测（直接实例化真实类，不测副本）
 * ============================================================================
 *  验证：
 *    ① 8 轮对话后只保留最近 5 轮（10 条消息）
 *    ② 返回顺序是"旧 → 新"的时间顺序（Redis 里是反的，必须还原）
 *    ③ 保留的是【最近】的 5 轮，而不是最早的 5 轮
 *    ④ TTL 已设置
 *    ⑤ clear 生效
 *
 *  运行：java -cp ".;target/classes;<mvn 依赖 classpath>" ChatMemoryWindowCheck
 * ============================================================================
 */
public class ChatMemoryWindowCheck {

    static int pass = 0, fail = 0;
    static final String CONV = "verify-conv-001";

    public static void main(String[] args) {
        String host = env("VERIFY_REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(env("VERIFY_REDIS_PORT", "6379"));
        String pwd = System.getenv("VERIFY_REDIS_PASSWORD");

        LettuceConnectionFactory factory = new LettuceConnectionFactory(host, port);
        if (pwd != null && !pwd.isEmpty()) {
            factory.setPassword(pwd);
        }
        factory.afterPropertiesSet();

        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();

        String pong;
        try {
            pong = redis.getConnectionFactory().getConnection().ping();
        } catch (Exception e) {
            System.out.println("!! 无法连接 Redis: " + e.getMessage());
            factory.destroy();
            return;
        }
        System.out.println(">> 已连接 Redis: " + pong);
        System.out.println(">> 窗口上限 = " + RedisChatMemory.MAX_MESSAGES + " 条（5 轮 × 2）");

        RedisChatMemory memory = new RedisChatMemory(redis, new ObjectMapper());
        String key = RedisKeyConst.chatMemoryKey(CONV);

        redis.delete(key);

        try {
            // 写入 8 轮
            for (int round = 1; round <= 8; round++) {
                memory.add(CONV, List.of(new UserMessage("问题" + round),
                        new AssistantMessage("回答" + round)));
            }
            System.out.println(">> 已写入 8 轮（16 条），Redis 中实际条数 = " + redis.opsForList().size(key));

            // ① 只保留 10 条
            check("LTRIM 生效：Redis 中只剩 " + RedisChatMemory.MAX_MESSAGES + " 条（实际 "
                    + redis.opsForList().size(key) + "）", redis.opsForList().size(key) == 10);

            List<Message> window = memory.get(CONV);
            check("get 返回 10 条（实际 " + window.size() + "）", window.size() == 10);

            // ② 顺序必须是 问题4..回答8
            List<String> expected = new ArrayList<>();
            for (int round = 4; round <= 8; round++) {
                expected.add("问题" + round);
                expected.add("回答" + round);
            }
            List<String> actual = window.stream().map(Message::getText).toList();
            check("保留的是【最近 5 轮】且按时间正序", actual.equals(expected));
            System.out.println("   期望: " + expected);
            System.out.println("   实际: " + actual);

            // ③ 第一条应该是"问题4"，证明窗口在向前滑动而不是钉死最早内容
            check("窗口首条 = 问题4（不是问题1）",
                    !window.isEmpty() && "问题4".equals(window.get(0).getText()));
            // ④ 最后一条是最新一轮的回答
            check("窗口末条 = 回答8", "回答8".equals(window.get(window.size() - 1).getText()));

            // ⑤ TTL
            Long ttl = redis.getExpire(key);
            check("TTL 已设置（>0，实际 " + ttl + "s）", ttl != null && ttl > 0);

            // ⑥ 消息类型被正确还原
            check("类型还原正确（第1条 USER）", window.get(0).getMessageType().name().equals("USER"));
            check("类型还原正确（第2条 ASSISTANT）", window.get(1).getMessageType().name().equals("ASSISTANT"));

            // ⑦ clear
            memory.clear(CONV);
            check("clear 后为空", memory.get(CONV).isEmpty());

            // ⑧ 不存在的会话
            check("不存在的会话返回空列表（不抛异常）",
                    memory.get("not-exist-conv").isEmpty());

        } finally {
            redis.delete(key);
            factory.destroy();
        }

        System.out.println("\n== 结果：通过 " + pass + "，失败 " + fail + " ==");
        if (fail > 0) {
            System.exit(1);
        }
    }

    static void check(String label, boolean ok) {
        if (ok) { pass++; System.out.println("   [通过] " + label); }
        else { fail++; System.out.println("   [失败] " + label); }
    }

    static String env(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isEmpty()) ? def : v;
    }
}
