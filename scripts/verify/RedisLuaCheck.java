import redis.clients.jedis.Jedis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * ============================================================================
 *  Redis Lua 抢号脚本实测
 * ============================================================================
 *  验证 grab.lua / grab_rollback.lua 的真实行为（不靠"看代码觉得对"）：
 *    ① 正常扣减
 *    ② 同一用户重复请求 → -1，且库存不被白扣
 *    ③ 库存耗尽 → 0
 *    ④ 库存 key 不存在（未预热）→ 0
 *    ⑤ 补偿脚本归还库存 + 清去重，且可重抢
 *    ⑥ 补偿脚本重复调用不会把库存越还越多（幂等）
 *    ⑦ 去重集合 TTL 已被设置
 *
 *  运行：
 *    先设 $env:VERIFY_DB_PASSWORD 无需；若 Redis 有密码则设 $env:VERIFY_REDIS_PASSWORD
 *    java -Dstdout.encoding=UTF-8 -cp ".;jedis.jar;slf4j-api.jar" RedisLuaCheck
 * ============================================================================
 */
public class RedisLuaCheck {

    static final String P = "demo2:test:lua:";      // 测试专用前缀，避免污染真实 key
    static final String STOCK = P + "stock:";
    static final String DEDUP = P + "dedup:";

    static Jedis jedis;
    static String grabScript;
    static String rollbackScript;
    static int pass = 0;
    static int fail = 0;

    public static void main(String[] args) throws Exception {
        String luaDir = args.length > 0 ? args[0] : "../../src/main/resources/lua";
        grabScript = Files.readString(Paths.get(luaDir, "grab.lua"));
        rollbackScript = Files.readString(Paths.get(luaDir, "grab_rollback.lua"));

        connect();
        if (jedis == null) {
            System.out.println("!! 无法连接 Redis，放弃实测");
            return;
        }
        System.out.println(">> 已连接 Redis: " + jedis.ping());
        System.out.println(">> 脚本目录: " + Paths.get(luaDir).toAbsolutePath().normalize());

        clean();
        try {
            caseBasic();
            caseDuplicate();
            caseSoldOut();
            caseNotPreheated();
            caseRollback();
            caseRollbackIdempotent();
            caseTtl();
        } finally {
            clean();
            jedis.close();
        }

        System.out.println("\n== 结果：通过 " + pass + " 项，失败 " + fail + " 项 ==");
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ① 正常扣减
    static void caseBasic() {
        System.out.println("\n===== ① 正常扣减 =====");
        setupStock(2);
        long r = grab(1001);
        check("用户 1001 首次抢号返回 1", r == 1);
        check("库存 2 → 1", stockOf() == 1);
        check("去重集合已记录用户", jedis.sismember(DEDUP + 1, "1001"));
    }

    // ② 重复请求：必须返回 -1，且不能白扣库存
    static void caseDuplicate() {
        System.out.println("\n===== ② 同一用户重复请求（关键：不能白扣库存）=====");
        long before = stockOf();
        long r = grab(1002);
        check("用户 1002 抢号返回 1", r == 1);
        long afterFirst = stockOf();

        long r2 = grab(1002);
        check("用户 1002 再次抢号返回 -1", r2 == -1);
        check("重复请求未扣库存（" + afterFirst + " → " + stockOf() + "）", stockOf() == afterFirst);
        System.out.println("   （" + before + " 是上一个用例的余量，这里只看「重复前后是否变化」）");
    }

    // ③ 库存耗尽
    static void caseSoldOut() {
        System.out.println("\n===== ③ 库存耗尽 =====");
        setupStock(1);
        grab(2001);
        check("最后 1 个号被抢到后库存为 0", stockOf() == 0);
        long r = grab(2002);
        check("无库存时新用户返回 0", r == 0);
        long r2 = grab(2001);
        check("无库存时已抢到的用户仍返回 -1（判重优先于判库存）", r2 == -1);
    }

    // ④ 未预热
    static void caseNotPreheated() {
        System.out.println("\n===== ④ 库存 key 不存在（未预热）=====");
        jedis.del(STOCK + 3);
        jedis.del(DEDUP + 3);
        long r = grab(3001, 3);
        check("未预热时返回 0（宁可少卖不可错卖）", r == 0);
    }

    // ⑤ 补偿
    static void caseRollback() {
        System.out.println("\n===== ⑤ 补偿：归还库存 + 可重抢 =====");
        setupStock(1, 4);
        grab(4001, 4);
        check("抢到后库存 0", stockOf(4) == 0);

        long rb = rollback(4001, 4);
        check("补偿脚本返回 1", rb == 1);
        check("库存已归还为 1", stockOf(4) == 1);
        check("去重集合已移除该用户", !jedis.sismember(DEDUP + 4, "4001"));

        long again = grab(4001, 4);
        check("同一用户补偿后可重新抢到（返回 1）", again == 1);
    }

    // ⑥ 补偿幂等：重复调用不能把库存越还越多
    static void caseRollbackIdempotent() {
        System.out.println("\n===== ⑥ 补偿幂等（防「补偿放大成超卖」）=====");
        setupStock(1, 5);
        grab(5001, 5);
        check("抢到后库存 0", stockOf(5) == 0);

        rollback(5001, 5);
        rollback(5001, 5);
        rollback(5001, 5);
        check("连续补偿 3 次后库存仍为 1（不是 3）", stockOf(5) == 1);
    }

    // ⑦ TTL
    static void caseTtl() {
        System.out.println("\n===== ⑦ 去重集合 TTL =====");
        setupStock(1, 6);
        grab(6001, 6);
        long ttl = jedis.ttl(DEDUP + 6);
        check("去重集合 TTL 已设置（>0，防止集合永久膨胀）ttl=" + ttl, ttl > 0);
    }

    // ---------- 工具 ----------
    static void setupStock(int n) {
        setupStock(n, 1);
    }

    static void setupStock(int n, long sid) {
        jedis.set(STOCK + sid, String.valueOf(n));
        jedis.del(DEDUP + sid);
    }

    static long stockOf() {
        return stockOf(1);
    }

    static long stockOf(long sid) {
        String v = jedis.get(STOCK + sid);
        return v == null ? -999 : Long.parseLong(v);
    }

    static long grab(long userId) {
        return grab(userId, 1);
    }

    static long grab(long userId, long sid) {
        Object r = jedis.eval(grabScript,
                List.of(STOCK + sid, DEDUP + sid),
                List.of(String.valueOf(userId), "259200"));
        return toLong(r);
    }

    static long rollback(long userId, long sid) {
        Object r = jedis.eval(rollbackScript,
                List.of(STOCK + sid, DEDUP + sid),
                List.of(String.valueOf(userId)));
        return toLong(r);
    }

    static long toLong(Object o) {
        return ((Number) o).longValue();
    }

    static void check(String label, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("   [通过] " + label);
        } else {
            fail++;
            System.out.println("   [失败] " + label);
        }
    }

    static void clean() {
        for (String k : jedis.keys(P + "*")) {
            jedis.del(k);
        }
    }

    static void connect() {
        String pwd = System.getenv("VERIFY_REDIS_PASSWORD");
        String host = System.getenv("VERIFY_REDIS_HOST");
        if (host == null || host.isEmpty()) host = "127.0.0.1";
        String portStr = System.getenv("VERIFY_REDIS_PORT");
        int port = (portStr == null || portStr.isEmpty()) ? 6379 : Integer.parseInt(portStr);
        try {
            jedis = new Jedis(host, port);
            if (pwd != null && !pwd.isEmpty()) {
                jedis.auth(pwd);
            }
            jedis.ping();
        } catch (Exception e) {
            System.out.println("   Redis 连接失败: " + e.getMessage());
            System.out.println("   提示：设 VERIFY_REDIS_PASSWORD / VERIFY_REDIS_HOST 后重试");
            jedis = null;
        }
    }
}
