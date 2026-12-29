import redis.clients.jedis.Jedis;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

/**
 * ============================================================================
 *  限流算法实测：滑动窗口(ZSet) vs 固定窗口(INCR+EXPIRE)
 * ============================================================================
 *  验证三件事：
 *    ① sliding_window.lua 的基本功能：窗口内第 2 次请求被拒，并返回等待毫秒数
 *    ② 不同 userId 互不影响（限流维度正确）
 *    ③ ★ 关键差异：**窗口边界处的双倍放行** —— 固定窗口会放行 2 倍流量，滑动窗口不会
 *
 *  运行：
 *    java -cp ".;jedis.jar;slf4j-api.jar" RateLimitWindowCheck ../../src/main/resources/lua
 * ============================================================================
 */
public class RateLimitWindowCheck {

    static final String P = "demo2:test:rl:";
    static Jedis jedis;
    static String slidingScript;
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        String luaDir = args.length > 0 ? args[0] : "../../src/main/resources/lua";
        slidingScript = Files.readString(Paths.get(luaDir, "sliding_window.lua"));

        if (!connect()) {
            return;
        }
        clean();
        try {
            caseBasic();
            caseDifferentUsers();
            caseBoundaryBurst();
            caseRecoverAfterWindow();
        } finally {
            clean();
            jedis.close();
        }
        System.out.println("\n== 结果：通过 " + pass + "，失败 " + fail + " ==");
        if (fail > 0) System.exit(1);
    }

    /** ① 基本功能：limit=1 / 1000ms */
    static void caseBasic() {
        System.out.println("\n===== ① 滑动窗口基本功能（limit=1，window=1000ms）=====");
        String key = P + "basic:u:1";
        jedis.del(key);

        long r1 = sliding(key, 1000, 1);
        check("第 1 次请求 → 放行（返回 0，实际 " + r1 + "）", r1 == 0);

        long r2 = sliding(key, 1000, 1);
        check("第 2 次请求 → 拒绝（返回 >0，实际 " + r2 + "）", r2 > 0);
        check("返回的等待时间合理（0 < wait <= 1000，实际 " + r2 + "）", r2 > 0 && r2 <= 1000);
        System.out.println("         （前端可直接用它做倒计时提示）");
    }

    /** ② 不同 userId 互不影响 */
    static void caseDifferentUsers() {
        System.out.println("\n===== ② 限流维度：不同 userId 互不影响 =====");
        String k1 = P + "dim:u:1001";
        String k2 = P + "dim:u:1002";
        jedis.del(k1, k2);
        check("用户 1001 第 1 次放行", sliding(k1, 1000, 1) == 0);
        check("用户 1002 第 1 次也放行（不被 1001 影响）", sliding(k2, 1000, 1) == 0);
        check("用户 1001 第 2 次仍被拒", sliding(k1, 1000, 1) > 0);
    }

    /**
     * ③ 核心差异：边界双倍放行
     *
     * <p>做法：window=400ms、limit=1。
     * 在"固定窗口"快到边界时发 1 次，然后跨过边界再发 1 次：
     * 固定窗口认为这是两个窗口 → 都放行（这就是"1 秒内被放行 2 次"）；
     * 滑动窗口认为第 1 次还在 400ms 窗口内 → 第 2 次拒绝。
     */
    static void caseBoundaryBurst() {
        System.out.println("\n===== ③ 关键差异：窗口边界双倍放行（window=400ms，limit=1）=====");
        long window = 400;

        String fixedKey = P + "burst:fixed";
        String slideKey = P + "burst:slide";
        jedis.del(fixedKey, slideKey);

        // 对齐到"当前固定窗口剩余约 60ms"的位置
        align(window, 60);

        // 固定窗口：第 1 次（本窗口内）
        boolean f1 = fixedWindow(window, 1);
        // 滑动窗口：第 1 次（同一时刻）
        boolean s1 = sliding(slideKey, window, 1) == 0;
        check("边界前：固定窗口放行", f1);
        check("边界前：滑动窗口放行", s1);

        // 睡过窗口边界（60ms + 余量）
        sleep(100);
        System.out.println("         （已跨过固定窗口边界）");

        // 固定窗口：第 2 次（新窗口，计数归零 → 放行）
        boolean f2 = fixedWindow(window, 1);
        // 滑动窗口：第 2 次（第 1 次仍在 400ms 内 → 拒绝）
        long s2wait = sliding(slideKey, window, 1);

        check("★ 固定窗口：边界后仍放行（共 2 次，突破 limit=1）", f2);
        check("★ 滑动窗口：边界后拒绝（返回等待 " + s2wait + "ms）", s2wait > 0);

        if (f2 && s2wait > 0) {
            System.out.println("         结论：固定窗口在边界附近放行了 2 倍流量，"
                    + "滑动窗口严格保证任意 400ms 内 <= 1 次。");
        }
    }

    /** ④ 窗口滑过后自动恢复 */
    static void caseRecoverAfterWindow() {
        System.out.println("\n===== ④ 超过窗口后自动恢复 =====");
        String key = P + "recover:u:9";
        jedis.del(key);
        check("第 1 次放行", sliding(key, 300, 1) == 0);
        check("第 2 次拒绝", sliding(key, 300, 1) > 0);
        sleep(420);
        check("等待 > 300ms 后再次放行（无需人工清理）", sliding(key, 300, 1) == 0);
    }

    // ======================= 两种算法实现 =======================

    /** 滑动窗口：走真实的 sliding_window.lua */
    static long sliding(String key, long windowMs, int limit) {
        long now = System.currentTimeMillis();
        String member = now + ":" + Math.abs(key.hashCode() % 1000) + ":" + System.nanoTime();
        Object r = jedis.eval(slidingScript, List.of(key),
                List.of(String.valueOf(now), String.valueOf(windowMs),
                        String.valueOf(limit), member));
        return ((Number) r).longValue();
    }

    /**
     * 固定窗口：按"自然窗口分桶"+ INCR。
     * key 里带上窗口编号，天然实现"到点归零"，这也是生产上最常见的固定窗口写法。
     */
    static boolean fixedWindow(long windowMs, int limit) {
        long now = System.currentTimeMillis();
        long bucket = now / windowMs;
        String key = P + "fixed:" + bucket;
        long expireAt = (bucket + 1) * windowMs;
        Long c = jedis.incr(key);
        if (c == 1) {
            jedis.pexpireAt(key, expireAt);
        }
        return c <= limit;
    }

    /** 睡到 (now % windowMs) 落在 [targetFromEnd] 之后，即窗口快结束的位置 */
    static void align(long windowMs, long remainingMs) {
        while (true) {
            long now = System.currentTimeMillis();
            long posInWindow = now % windowMs;
            long remaining = windowMs - posInWindow;
            if (remaining <= remainingMs) {
                break;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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

    static boolean connect() {
        try {
            jedis = new Jedis("127.0.0.1", 6379);
            String pwd = System.getenv("VERIFY_REDIS_PASSWORD");
            if (pwd != null && !pwd.isEmpty()) jedis.auth(pwd);
            System.out.println(">> 已连接 Redis: " + jedis.ping());
            return true;
        } catch (Exception e) {
            System.out.println("!! 连接 Redis 失败: " + e.getMessage());
            return false;
        }
    }
}
