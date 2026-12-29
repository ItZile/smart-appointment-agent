import java.sql.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * ============================================================================
 *  DB 原子扣减实测：并发下是否真的不超卖
 * ============================================================================
 *  验证 ScheduleMapper.decreaseStock 的那条 SQL：
 *
 *      UPDATE t_schedule SET booked_slots = booked_slots + 1
 *       WHERE id = ? AND status = 1 AND booked_slots < total_slots
 *
 *  做法：total_slots = 10，用 50 个线程【同时】执行这条 UPDATE，统计 affected==1 的次数。
 *
 *  期望：
 *    · 成功次数恰好 = 10（不多不少）
 *    · booked_slots 恰好 = 10（没有超卖，也没有少卖）
 *
 *  ★ 若这里出现 >10，就说明"单条 UPDATE 防超卖"是假的，必须回头改设计。
 *
 *  运行：$env:VERIFY_DB_PASSWORD="xxx"; java -cp ".;mysql-connector-j.jar" GrabDbCheck
 * ============================================================================
 */
public class GrabDbCheck {

    static final String DB = "demo2_grab_verify";
    static final int TOTAL_SLOTS = 10;
    static final int THREADS = 50;

    public static void main(String[] args) throws Exception {
        String pwd = env("VERIFY_DB_PASSWORD", "");
        String user = env("VERIFY_DB_USER", "root");
        String url = "jdbc:mysql://127.0.0.1:3306/?useSSL=false&allowPublicKeyRetrieval=true"
                + "&serverTimezone=Asia/Shanghai";

        // ---------- 1. 建库建表 ----------
        try (Connection c = DriverManager.getConnection(url, user, pwd)) {
            System.out.println(">> 已连接 MySQL: " + c.getMetaData().getDatabaseProductVersion());
            try (Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + DB);
                st.execute("CREATE DATABASE " + DB);
            }
            String raw = Files.readString(
                    Paths.get("../../src/main/resources/sql/schema.sql"),
                    java.nio.charset.StandardCharsets.UTF_8);
            String sql = raw.replace("`smart_appointment`", "`" + DB + "`")
                    .replace("smart_appointment;", DB + ";");
            int ok = 0, bad = 0;
            for (String s : split(sql)) {
                if (s.isBlank()) continue;
                try (Statement st = c.createStatement()) {
                    st.execute(s);
                    ok++;
                } catch (SQLException e) {
                    bad++;
                    System.out.println("   建表语句失败: " + e.getMessage());
                }
            }
            System.out.println(">> schema.sql 执行: 成功 " + ok + " 失败 " + bad);

            try (Statement st = c.createStatement()) {
                st.execute("USE " + DB);
                st.execute("INSERT INTO t_doctor(department_id,doctor_code,doctor_name)"
                        + " VALUES(1,'DOCX','并发测试医生')");
                st.execute("INSERT INTO t_schedule(doctor_id,department_id,work_date,time_period,"
                        + "slot_start,slot_end,total_slots,booked_slots,price) VALUES"
                        + "(1,1,'2030-01-01',1,'2030-01-01 09:00:00.000','2030-01-01 09:30:00.000',"
                        + TOTAL_SLOTS + ",0,50.00)");
            }
        }

        long scheduleId = queryLong(user, pwd, "SELECT id FROM t_schedule LIMIT 1");
        System.out.println(">> 排期 id=" + scheduleId + "，总号源=" + TOTAL_SLOTS
                + "，并发线程=" + THREADS);

        // ---------- 2. 50 线程同时抢 ----------
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        String updateSql = "UPDATE t_schedule SET booked_slots = booked_slots + 1"
                + " WHERE id = ? AND status = 1 AND booked_slots < total_slots";

        // ★ 数据库必须写在 URL 的路径段里（jdbc:mysql://host:port/db?params）。
        //   用 &database=xxx 参数名是无效的 —— 实测会报 "No database selected"。
        final String threadUrl = "jdbc:mysql://127.0.0.1:3306/" + DB
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";

        for (int i = 0; i < THREADS; i++) {
            final long sid = scheduleId;
            futures.add(pool.submit(() -> {
                // ★ countDown 必须在拿连接之前：否则某个线程连接失败就永远到不了 0，
                //   主线程在 ready.await() 上死等 —— 我第一次跑就是这么把 JVM 挂住的。
                ready.countDown();
                go.await();                       // 所有线程在同一起跑线
                try (Connection c = DriverManager.getConnection(threadUrl, user, pwd);
                     PreparedStatement ps = c.prepareStatement(updateSql)) {
                    ps.setLong(1, sid);
                    return ps.executeUpdate();    // 1 = 抢到，0 = 没号
                }
            }));
        }

        ready.await();
        long t0 = System.nanoTime();
        go.countDown();                               // 发令枪

        int success = 0;
        int zero = 0;
        int error = 0;
        try {
            for (Future<Integer> f : futures) {
                try {
                    int affected = f.get();
                    if (affected == 1) success++;
                    else zero++;
                } catch (ExecutionException ee) {
                    // 单线程异常不能吞掉整个用例，计数后继续
                    error++;
                    System.out.println("   线程异常: " + ee.getCause());
                }
            }
        } finally {
            pool.shutdownNow();   // ★ 必须 finally 关池，否则异常路径下 JVM 不退出
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;

        long booked = queryLong(user, pwd,
                "SELECT booked_slots FROM t_schedule WHERE id=" + scheduleId);

        // ---------- 3. 判定 ----------
        System.out.println("\n===== 结果 =====");
        System.out.println("   affected==1（抢到） : " + success);
        System.out.println("   affected==0（没号） : " + zero);
        System.out.println("   异常线程            : " + error);
        System.out.println("   t_schedule.booked_slots : " + booked);
        System.out.println("   总耗时 : " + ms + " ms");

        int fail = 0;
        fail += check("成功次数恰好等于总号源 " + TOTAL_SLOTS + "（不超卖）", success == TOTAL_SLOTS);
        fail += check("没有少卖（booked_slots == " + TOTAL_SLOTS + "）", booked == TOTAL_SLOTS);
        fail += check("booked_slots 未超过 total_slots", booked <= TOTAL_SLOTS);
        fail += check("无异常线程", error == 0);
        fail += check("成功 + 没号 + 异常 == 总线程数", success + zero + error == THREADS);

        // ---------- 4. 清理 ----------
        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + DB);
        }
        System.out.println("\n== 已清理测试库 " + DB + " ；失败项 " + fail + " ==");
        if (fail > 0) System.exit(1);
    }

    static int check(String label, boolean ok) {
        System.out.println((ok ? "   [通过] " : "   [失败] ") + label);
        return ok ? 0 : 1;
    }

    static long queryLong(String user, String pwd, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                "jdbc:mysql://127.0.0.1:3306/" + DB + "?useSSL=false&allowPublicKeyRetrieval=true"
                        + "&serverTimezone=Asia/Shanghai", user, pwd);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static List<String> split(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inStr = false;
        for (String line : sql.split("\n")) {
            String t = line.trim();
            if (t.startsWith("--") || t.isEmpty()) continue;
            for (char ch : line.toCharArray()) {
                if (ch == '\'') inStr = !inStr;
                if (ch == ';' && !inStr) {
                    out.add(cur.toString());
                    cur.setLength(0);
                } else {
                    cur.append(ch);
                }
            }
            cur.append('\n');
        }
        if (!cur.toString().isBlank()) out.add(cur.toString());
        return out;
    }

    static String env(String k, String def) {
        String v = System.getenv(k);
        return (v == null) ? def : v;
    }
}
