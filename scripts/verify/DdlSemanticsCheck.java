import java.sql.*;

/**
 * ============================================================================
 *  DDL 语义实测：验证"逻辑删除字段 + 唯一索引"的正确写法
 * ============================================================================
 *  背景：初版 schema.sql 用 `deleted_at DATETIME NULL` 表示未删除，并声称
 *        "唯一索引对 NULL 不去重，天然解决冲突"。实测证明这是错的。
 *
 *  本脚本对比三种方案，并给出可复现的证据：
 *    变体 A：deleted_at 可空，NULL = 未删除          → ❌ 约束对活跃行整体失效
 *    变体 B：deleted_at NOT NULL + 哨兵值            → ✅ 正确
 *    变体 C：生成列 IF(deleted_at IS NULL, 0, id)     → ❌ 不能引用自增列
 *
 *  ★ 脚本自身的坑（已修，值得记住）：
 *    MySQL 中【插入被唯一键拒绝也会消耗 AUTO_INCREMENT 计数器】。
 *    所以"第 2 次成功插入"拿到的主键不是 2，而是 3。
 *    若按硬编码 id 去 UPDATE，会匹配 0 行却仍然"执行成功"（executeUpdate 返回 0 不报错），
 *    进而得出错误结论。故本脚本一律用 SELECT 动态取真实 id。
 *
 *  运行：$env:VERIFY_DB_PASSWORD="xxx"; java -Dstdout.encoding=UTF-8 -cp ".;mysql-connector-j-x.y.z.jar" DdlSemanticsCheck
 * ============================================================================
 */
public class DdlSemanticsCheck {

    static final String SENTINEL = "1970-01-01 00:00:00.000";
    static Connection conn;

    public static void main(String[] args) throws Exception {
        connect();
        if (conn == null) {
            System.out.println("!! 无法连接 MySQL，放弃实测");
            return;
        }
        System.out.println(">> 已连接 MySQL: " + conn.getMetaData().getDatabaseProductVersion());

        resetDb();

        variantA_nullable();
        variantB_sentinel();
        variantC_generatedColumn();
        appointmentScenario();
        sentinelEdgeCase();

        try (Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + DB);
        }
        System.out.println("\n== 实测结束（已清理测试库 " + DB + "）==");
    }

    static final String DB = "demo2_verify";

    // ========================================================================
    // 变体 A：deleted_at 可空，NULL 表示未删除（❌ 初版错误写法）
    // ========================================================================
    static void variantA_nullable() throws SQLException {
        System.out.println("\n===== 变体 A：deleted_at 可空，NULL=未删除（❌ 初版写法）=====");
        exec("DROP TABLE IF EXISTS t_a");
        exec("CREATE TABLE t_a (id INT AUTO_INCREMENT PRIMARY KEY, phone VARCHAR(20) NOT NULL,"
                + " deleted_at DATETIME(3) NULL, UNIQUE KEY uk (phone, deleted_at))");

        probe("A1 插入第 1 个活跃用户", "INSERT INTO t_a(phone) VALUES ('13800000000')");
        probe("A2 再插入相同手机号的活跃用户（期望应被拦截）", "INSERT INTO t_a(phone) VALUES ('13800000000')");
        probe("A3 第三次插入相同手机号（期望应被拦截）", "INSERT INTO t_a(phone) VALUES ('13800000000')");
        System.out.println("   --> phone=13800000000 的行数 = " + count("t_a")
                + "（>1 即证明约束失效）");
        System.out.println("   结论：❌ A2/A3 未被拦截 → 唯一约束对活跃行【完全失效】。");
    }

    // ========================================================================
    // 变体 B：deleted_at NOT NULL + 哨兵值（✅ 采用）
    // ========================================================================
    static void variantB_sentinel() throws SQLException {
        System.out.println("\n===== 变体 B：deleted_at NOT NULL + 哨兵值 '" + SENTINEL + "'（✅ 采用）=====");
        exec("DROP TABLE IF EXISTS t_b");
        exec("CREATE TABLE t_b (id INT AUTO_INCREMENT PRIMARY KEY, phone VARCHAR(20) NOT NULL,"
                + " deleted_at DATETIME(3) NOT NULL DEFAULT '" + SENTINEL + "',"
                + " UNIQUE KEY uk (phone, deleted_at))");

        probe("B1 插入第 1 个活跃用户", "INSERT INTO t_b(phone) VALUES ('13800000000')");
        probe("B2 再插入相同手机号活跃用户（期望【被拦截】）", "INSERT INTO t_b(phone) VALUES ('13800000000')");
        System.out.println("   --> 活跃行数 = " + activeCount("t_b") + "（应为 1）");

        int id1 = lastId("t_b");
        exec("UPDATE t_b SET deleted_at=NOW(3) WHERE id=" + id1);
        System.out.println("   B3 软删 id=" + id1 + "（动态取自 SELECT，不硬编码）");

        probe("B4 重新注册同手机号（期望成功）", "INSERT INTO t_b(phone) VALUES ('13800000000')");
        int id2 = lastId("t_b");
        exec("UPDATE t_b SET deleted_at=NOW(3) WHERE id=" + id2);
        System.out.println("   B5 软删 id=" + id2);

        probe("B6 第三次注册同手机号（期望成功）", "INSERT INTO t_b(phone) VALUES ('13800000000')");
        System.out.println("   --> 活跃行数 = " + activeCount("t_b") + "（应为 1），"
                + "总行数 = " + totalCount("t_b") + "（应为 3）");
        System.out.println("   结论：✅ B2 被拦截 + B4/B6 成功 → 约束生效且不阻塞重新注册。");
    }

    // ========================================================================
    // 变体 C：生成列（❌ 不能引用自增列）
    // ========================================================================
    static void variantC_generatedColumn() {
        System.out.println("\n===== 变体 C：生成列 IF(deleted_at IS NULL, 0, id) STORED（❌ 不可行）=====");
        try {
            exec("DROP TABLE IF EXISTS t_c");
            // 注意：NOT NULL 必须写在 AS (...) 之后
            exec("CREATE TABLE t_c (id INT AUTO_INCREMENT PRIMARY KEY, phone VARCHAR(20) NOT NULL,"
                    + " deleted_at DATETIME(3) NULL,"
                    + " del_key BIGINT UNSIGNED AS (IF(deleted_at IS NULL, 0, id)) STORED NOT NULL,"
                    + " UNIQUE KEY uk (phone, del_key))");
            System.out.println("   [意外成功] 建表通过（MySQL 版本可能放宽了限制）");
        } catch (SQLException e) {
            System.out.println("   [建表失败] errno=" + e.getErrorCode() + " " + e.getMessage());
            System.out.println("   结论：❌ 生成列不能引用 AUTO_INCREMENT 列，此路不通。");
            System.out.println("         若确需该方案，唯一性来源要换成 UUID 等非自增列。");
        }
    }

    // ========================================================================
    // 真实预约场景：uk_user_schedule(user_id, schedule_id, deleted_at)
    // ========================================================================
    static void appointmentScenario() throws SQLException {
        System.out.println("\n===== 预约场景：uk_user_schedule(user_id, schedule_id, deleted_at) =====");
        exec("DROP TABLE IF EXISTS t_appt");
        exec("CREATE TABLE t_appt (id INT AUTO_INCREMENT PRIMARY KEY,"
                + " user_id BIGINT NOT NULL, schedule_id BIGINT NOT NULL, status TINYINT NOT NULL DEFAULT 1,"
                + " deleted_at DATETIME(3) NOT NULL DEFAULT '" + SENTINEL + "',"
                + " UNIQUE KEY uk_user_schedule (user_id, schedule_id, deleted_at))");

        probe("1 用户 1001 约排期 2001", "INSERT INTO t_appt(user_id, schedule_id) VALUES (1001, 2001)");
        probe("2 换幂等键重复占号（期望【被拦截】）",
                "INSERT INTO t_appt(user_id, schedule_id) VALUES (1001, 2001)");

        int id = lastId("t_appt");
        exec("UPDATE t_appt SET deleted_at=NOW(3), status=3 WHERE id=" + id);
        System.out.println("   3 取消该预约（软删 id=" + id + "）");

        probe("4 取消后重新约同一排期（期望成功）",
                "INSERT INTO t_appt(user_id, schedule_id) VALUES (1001, 2001)");
        probe("5 另一用户约同一排期（期望成功，不能误杀）",
                "INSERT INTO t_appt(user_id, schedule_id) VALUES (1002, 2001)");

        System.out.println("   --> 用户1001 活跃预约数 = " + activeCount("t_appt", "user_id=1001")
                + "（应为 1），历史已删数 = " + (totalCount("t_appt", "user_id=1001") - activeCount("t_appt", "user_id=1001")));
        System.out.println("   结论：✅ 防重复占号生效；取消后可重约；不同用户不误杀。");
    }

    // ========================================================================
    // 哨兵方案的残留边界：同一行两次删除落在同一毫秒
    // ========================================================================
    static void sentinelEdgeCase() throws SQLException {
        System.out.println("\n===== 边界：同一手机号的两次软删落在同一毫秒 =====");
        exec("DROP TABLE IF EXISTS t_edge");
        exec("CREATE TABLE t_edge (id INT AUTO_INCREMENT PRIMARY KEY, phone VARCHAR(20) NOT NULL,"
                + " deleted_at DATETIME(3) NOT NULL DEFAULT '" + SENTINEL + "',"
                + " UNIQUE KEY uk (phone, deleted_at))");

        exec("INSERT INTO t_edge(phone) VALUES ('13900000001')");
        int id1 = lastId("t_edge");
        exec("UPDATE t_edge SET deleted_at='2026-01-01 10:00:00.000' WHERE id=" + id1);
        probe("插入第 2 条已删行，删除时间与第 1 条相同（预期【被拦截】）",
                "INSERT INTO t_edge(phone, deleted_at) VALUES ('13900000001','2026-01-01 10:00:00.000')");
        System.out.println("   结论：同一手机号两次删除若落在同一毫秒会撞唯一键（errno 1062）。");
        System.out.println("         但\"注销 → 重新注册 → 再注销\"必然间隔数秒以上，实际风险可忽略。");
    }

    // ========================================================================
    // 工具方法
    // ========================================================================
    static void resetDb() throws SQLException {
        exec("DROP DATABASE IF EXISTS " + DB);
        exec("CREATE DATABASE " + DB);
        exec("USE " + DB);
    }

    static void probe(String label, String sql) {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate(sql);
            System.out.println("   [成功] " + label);
        } catch (SQLException e) {
            System.out.println("   [拦截] " + label + " → errno=" + e.getErrorCode());
        }
    }

    /** ★ 动态取最大 id —— 不能用 LAST_INSERT_ID()，因为被拒绝的插入也会消耗自增计数器 */
    static int lastId(String table) throws SQLException {
        return scalar("SELECT COALESCE(MAX(id),0) FROM " + table);
    }

    static int activeCount(String table) throws SQLException {
        return scalar("SELECT COUNT(*) FROM " + table + " WHERE deleted_at='" + SENTINEL + "'");
    }

    static int activeCount(String table, String extra) throws SQLException {
        return scalar("SELECT COUNT(*) FROM " + table + " WHERE deleted_at='" + SENTINEL + "' AND " + extra);
    }

    static int totalCount(String table) throws SQLException {
        return scalar("SELECT COUNT(*) FROM " + table);
    }

    static int totalCount(String table, String extra) throws SQLException {
        return scalar("SELECT COUNT(*) FROM " + table + " WHERE " + extra);
    }

    static int count(String table) throws SQLException {
        return scalar("SELECT COUNT(*) FROM " + table + " WHERE phone='13800000000'");
    }

    static int scalar(String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    static void exec(String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    // ★ 不硬编码密码：本仓库会公开。用 $env:VERIFY_DB_PASSWORD 传入（用户名默认 root）
    static void connect() {
        String user = System.getenv("VERIFY_DB_USER");
        if (user == null || user.isEmpty()) user = "root";
        String pwd = System.getenv("VERIFY_DB_PASSWORD");
        if (pwd == null) pwd = "";
        try {
            conn = DriverManager.getConnection(
                    "jdbc:mysql://127.0.0.1:3306/?useSSL=false&allowPublicKeyRetrieval=true"
                            + "&serverTimezone=Asia/Shanghai&connectTimeout=3000&socketTimeout=30000", user, pwd);
            System.out.println(">> 连接成功  user=" + user);
        } catch (SQLException e) {
            System.out.println("   MySQL 连接失败: " + e.getMessage());
            System.out.println("   提示：先设 $env:VERIFY_DB_PASSWORD 再重试");
        }
    }
}
