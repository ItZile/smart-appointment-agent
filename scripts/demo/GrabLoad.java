import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ============================================================================
 *  抢号压测工具（JDK 自带 HttpClient，零第三方依赖）
 * ============================================================================
 *  用法：
 *    java GrabLoad <baseUrl> <scheduleId> <threads> [mode] [requestsPerThread]
 *
 *    mode: users（默认，每请求不同 userId，测吞吐/防超卖）
 *          same （所有请求同一 userId，测限流）
 *
 *  示例：
 *    # 50 线程 × 20 次 = 1000 请求，全部不同用户（压满吞吐）
 *    java GrabLoad http://127.0.0.1:8081 2 50 users 20
 *    # 10 并发同一用户（验证限流：应只放行 1 次）
 *    java GrabLoad http://127.0.0.1:8081 2 10 same
 *
 *  ★ 为什么每个请求用不同的 userId：限流是 1 秒 1 次/用户，
 *    如果并发里复用 userId，绝大多数请求会被 429 挡掉，测出来的不是抢号性能而是限流性能。
 * ============================================================================
 */
public class GrabLoad {

    public static void main(String[] args) throws Exception {
        String baseUrl = args.length > 0 ? args[0] : "http://127.0.0.1:8081";
        long scheduleId = Long.parseLong(args.length > 1 ? args[1] : "1");
        int threads = Integer.parseInt(args.length > 2 ? args[2] : "30");
        boolean sameUser = args.length > 3 && "same".equalsIgnoreCase(args[3]);
        int perThread = args.length > 4 ? Integer.parseInt(args[4]) : 1;
        int total = threads * perThread;
        long fixedUser = 5001L;

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .executor(Executors.newFixedThreadPool(Math.max(threads, 4)))
                .build();

        String body = "{\"scheduleId\":" + scheduleId + "}";
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);

        AtomicInteger success = new AtomicInteger();
        AtomicInteger soldOut = new AtomicInteger();
        AtomicInteger duplicate = new AtomicInteger();
        AtomicInteger rateLimited = new AtomicInteger();
        AtomicInteger other = new AtomicInteger();
        List<String> otherSamples = new CopyOnWriteArrayList<>();
        long[] latencies = new long[total];
        java.util.concurrent.atomic.AtomicInteger cursor = new java.util.concurrent.atomic.AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();

        System.out.println(">> " + baseUrl + " scheduleId=" + scheduleId
                + " 线程=" + threads + " 每线程=" + perThread + " 总请求=" + total
                + " 模式=" + (sameUser ? "同一用户(测限流)" : "不同用户(测吞吐/超卖)"));

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                try {
                    ready.countDown();
                    go.await();
                    for (int n = 0; n < perThread; n++) {
                        // ★ 每个请求一个独立 userId，避免被限流（same 模式除外）
                        long uid = sameUser ? fixedUser : (10001L + (long) idx * perThread + n);
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create(baseUrl + "/api/booking/grab"))
                                .timeout(Duration.ofSeconds(10))
                                .header("Content-Type", "application/json")
                                .header("X-User-Id", String.valueOf(uid))
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .build();
                        long t0 = System.nanoTime();
                        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                        latencies[cursor.getAndIncrement()] = (System.nanoTime() - t0) / 1_000_000;
                        String json = resp.body();
                        if (json.contains("\"code\":0")) success.incrementAndGet();
                        else if (json.contains("\"code\":1001")) soldOut.incrementAndGet();
                        else if (json.contains("\"code\":1002")) duplicate.incrementAndGet();
                        else if (json.contains("\"code\":429")) rateLimited.incrementAndGet();
                        else {
                            other.incrementAndGet();
                            if (otherSamples.size() < 3) otherSamples.add(json);
                        }
                    }
                } catch (Exception e) {
                    other.incrementAndGet();
                    if (otherSamples.size() < 3) otherSamples.add("EX:" + e.getMessage());
                }
            }));
        }

        ready.await();
        long start = System.nanoTime();
        go.countDown();
        for (Future<?> f : futures) f.get();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        pool.shutdownNow();

        int done = cursor.get();
        long[] valid = Arrays.copyOf(latencies, Math.max(done, 1));
        Arrays.sort(valid);

        System.out.println("\n===== 结果 =====");
        System.out.println("  成功(code=0)     : " + success.get());
        System.out.println("  约满(code=1001)  : " + soldOut.get());
        System.out.println("  重复(code=1002)  : " + duplicate.get());
        System.out.println("  限流(code=429)   : " + rateLimited.get());
        System.out.println("  其它/异常        : " + other.get());
        System.out.println("  完成请求数        : " + done);
        System.out.println("  总耗时           : " + elapsedMs + " ms");
        System.out.println("  吞吐(QPS)        : " + (elapsedMs > 0 ? (done * 1000L / elapsedMs) : 0));
        System.out.println("  延迟 P50/P95/P99 : "
                + pct(valid, 0.50) + " / " + pct(valid, 0.95) + " / " + pct(valid, 0.99) + " ms");
        System.out.println("  延迟 MAX          : " + valid[valid.length - 1] + " ms");
        if (!otherSamples.isEmpty()) {
            System.out.println("  异常样例: " + otherSamples);
        }
    }

    static long pct(long[] sorted, double p) {
        if (sorted.length == 0) return 0;
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(idx, sorted.length - 1))];
    }
}
