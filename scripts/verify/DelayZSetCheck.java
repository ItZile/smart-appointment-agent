import redis.clients.jedis.Jedis;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 *  ZSet 延时取消实测
 * ============================================================================
 *  验证 DelayTaskServiceImpl 依赖的三条 Redis 语义：
 *    ① 按 score 只取出【已到期】的 member（未到期的不该被提前取消）
 *    ② ZREM 的返回值可以当「抢占」用：同一 member 只有第一次删除返回 1
 *       → 多实例轮询时不会重复取消、重复归还库存
 *    ③ 取消后执行补偿脚本：库存归还 + 去重移除（与抢号共用同一脚本）
 *
 *  运行：
 *    java -Dstdout.encoding=UTF-8 -cp ".;jedis.jar;slf4j-api.jar" DelayZSetCheck ../../src/main/resources/lua
 * ============================================================================
 */
public class DelayZSetCheck {

    static final String ZSET = "demo2:test:delay";
    static final String STOCK = "demo2:test:stock:9";
    static final String DEDUP = "demo2:test:dedup:9";

    static Jedis jedis;
    static String rollbackScript;
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        String luaDir = args.length > 0 ? args[0] : "../../src/main/resources/lua";
        rollbackScript = Files.readString(Paths.get(luaDir, "grab_rollback.lua"));

        connect();
        if (jedis == null) { System.out.println("!! 无法连接 Redis"); return; }
        System.out.println(">> 已连接 Redis: " + jedis.ping());

        clean();
        try {
            caseOnlyExpired();
            caseClaimOnce();
            caseRollbackRestores();
        } finally {
            clean();
            jedis.close();
        }
        System.out.println("\n== 结果：通过 " + pass + "，失败 " + fail + " ==");
        if (fail > 0) System.exit(1);
    }

    /** ① 只取已到期 */
    static void caseOnlyExpired() {
        System.out.println("\n===== ① 只取出已到期任务 =====");
        long now = System.currentTimeMillis();
        // A 已过期 10s；B 还差 1 小时
        jedis.zadd(ZSET, now - 10_000, "A|9|100");
        jedis.zadd(ZSET, now + 3_600_000, "B|9|200");

        // ★ jedis 5+ 起 zrangeByScore 返回 List<String>（早期版本是 Set），别照抄旧教程
        List<String> due = jedis.zrangeByScore(ZSET, 0, now, 0, 100);
        check("到期集合只含 A（不含未到期的 B）", due.size() == 1 && due.contains("A|9|100"));

        // 全体按 score 升序：A 必须在 B 前面
        List<String> all = new java.util.ArrayList<>(jedis.zrange(ZSET, 0, -1));
        check("按 score 升序排序，A 在 B 之前", all.get(0).startsWith("A") && all.get(1).startsWith("B"));

        // 重复登记同一 member 只更新 score，不产生第二条
        jedis.zadd(ZSET, now - 5_000, "A|9|100");
        check("重复登记同一单不产生重复任务（zcard 仍为 2）", jedis.zcard(ZSET) == 2);
    }

    /** ② ZREM 抢占语义 */
    static void caseClaimOnce() {
        System.out.println("\n===== ② ZREM 当抢占：多实例只有一个能删成功 =====");
        long first = jedis.zrem(ZSET, "A|9|100");
        long second = jedis.zrem(ZSET, "A|9|100");
        check("第一次 ZREM 返回 1（我抢到了）", first == 1);
        check("第二次 ZREM 返回 0（别人已处理，跳过）", second == 0);
        check("member 已被移除", !jedis.zrange(ZSET, 0, -1).contains("A|9|100"));
    }

    /** ③ 补偿脚本归还库存 */
    static void caseRollbackRestores() {
        System.out.println("\n===== ③ 取消时归还库存（复用抢号补偿脚本）=====");
        jedis.set(STOCK, "0");
        jedis.sadd(DEDUP, "100");
        check("取消前库存 0", "0".equals(jedis.get(STOCK)));

        Object r = jedis.eval(rollbackScript, List.of(STOCK, DEDUP), List.of("100"));
        check("补偿脚本返回 1", ((Number) r).longValue() == 1);
        check("库存已归还为 1", "1".equals(jedis.get(STOCK)));
        check("去重标记已移除（用户可重新预约）", !jedis.sismember(DEDUP, "100"));

        // 重复补偿不应把库存越还越多
        jedis.eval(rollbackScript, List.of(STOCK, DEDUP), List.of("100"));
        check("重复补偿后库存仍为 1（幂等，不放大）", "1".equals(jedis.get(STOCK)));
    }

    static void check(String label, boolean ok) {
        if (ok) { pass++; System.out.println("   [通过] " + label); }
        else { fail++; System.out.println("   [失败] " + label); }
    }

    static void clean() {
        jedis.del(ZSET, STOCK, DEDUP);
    }

    static void connect() {
        String pwd = System.getenv("VERIFY_REDIS_PASSWORD");
        try {
            jedis = new Jedis("127.0.0.1", 6379);
            if (pwd != null && !pwd.isEmpty()) jedis.auth(pwd);
            jedis.ping();
        } catch (Exception e) {
            System.out.println("   Redis 连接失败: " + e.getMessage());
            jedis = null;
        }
    }
}
