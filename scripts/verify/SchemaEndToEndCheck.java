import java.sql.*;
import java.nio.file.*;
import java.util.*;

/**
 * 端到端执行 schema.sql，验证：
 *  1) 脚本能否在真实 MySQL 8.0.46 上完整执行（含 CHECK 约束、生成列、ON DUPLICATE KEY）
 *  2) 建表后 uk_phone / uk_user_schedule 是否真的拦得住重复【活跃】行（防止我再次写错）
 *  3) 是否可重复执行（幂等）
 */
public class SchemaEndToEndCheck {

    static final String DB = "smart_appointment_verify";
    static Connection conn;

    public static void main(String[] args) throws Exception {
        connect();
        if (conn == null) { System.out.println("!! 无法连接"); return; }
        System.out.println(">> MySQL " + conn.getMetaData().getDatabaseProductVersion());

        // schema.sql 里写了 CREATE DATABASE smart_appointment，这里把库名换掉，避免污染真实库
        String raw = Files.readString(Paths.get("F:\\projects\\demo2\\src\\main\\resources\\sql\\schema.sql"),
                java.nio.charset.StandardCharsets.UTF_8);
        String sql = raw.replace("`smart_appointment`", "`" + DB + "`")
                .replace("smart_appointment;", DB + ";");

        System.out.println("\n===== 第 1 次执行 schema.sql =====");
        boolean ok1 = runScript(sql);
        System.out.println(ok1 ? "   [成功] 全脚本执行通过" : "   [失败] 见上方报错");

        System.out.println("\n===== 第 2 次执行（验证可重复执行）=====");
        boolean ok2 = runScript(sql);
        System.out.println(ok2 ? "   [成功] 可重复执行（幂等）" : "   [失败] 脚本不幂等，见上方报错");

        System.out.println("\n===== 验证唯一约束真的拦得住活跃行 =====");
        useDb();
        checkUserPhone();
        checkUserSchedule();
        checkCheckConstraint();
        checkSeedData();

        System.out.println("\n===== 清理 =====");
        execRaw("DROP DATABASE IF EXISTS " + DB);
        System.out.println("   已删除测试库 " + DB);
        System.out.println("\n== 全部完成 ==");
    }

    static void checkUserPhone() throws SQLException {
        System.out.println("\n-- uk_phone(phone, deleted_at) --");
        probe("1 插入活跃用户 13800000000", "INSERT INTO t_user(username,password_hash,real_name,phone)"
                + " VALUES('u1','x','张三','13800000000')");
        probe("2 重复活跃手机号（期望【拦截】）", "INSERT INTO t_user(username,password_hash,real_name,phone)"
                + " VALUES('u2','x','李四','13800000000')");
        probe("3 软删后重新注册（期望成功）",
                "UPDATE t_user SET deleted_at=NOW(3) WHERE username='u1'");
        probe("4 重新注册同手机号（期望成功）", "INSERT INTO t_user(username,password_hash,real_name,phone)"
                + " VALUES('u3','x','王五','13800000000')");
        System.out.println("   活跃行数（期望 1）= " + scalar("SELECT COUNT(*) FROM t_user WHERE phone='13800000000'"
                + " AND deleted_at='1970-01-01 00:00:00.000'"));
    }

    static void checkUserSchedule() throws SQLException {
        System.out.println("\n-- uk_user_schedule(user_id, schedule_id, deleted_at) --");
        // 先造一条排期
        insertSchedule();
        probe("1 用户 1 约排期 1（期望成功）", appt(1, "APP001", "1", 1));
        probe("2 换幂等键重复占号（期望【拦截】=靠 uk_user_schedule 兜住）",
                appt(1, "APP002", "2", 1));
        probe("3 取消该预约", "UPDATE t_appointment SET deleted_at=NOW(3), status=3 WHERE user_id=1");
        probe("4 取消后重新约同一排期（期望成功）", appt(1, "APP003", "3", 1));
        probe("5 另一用户约同一排期（期望成功，不能误杀）", appt(2, "APP004", "4", 1));
        System.out.println("   用户1 活跃预约数（期望 1）= " + scalar("SELECT COUNT(*) FROM t_appointment"
                + " WHERE user_id=1 AND deleted_at='1970-01-01 00:00:00.000'"));
    }

    static String appt(int uid, String no, String idem, int sid) {
        return "INSERT INTO t_appointment(appointment_no,user_id,schedule_id,doctor_id,department_id,"
                + "doctor_name,department_name,visit_date,slot_start,amount,idempotency_key)"
                + " VALUES('" + no + "'," + uid + "," + sid + ",10,1,'张三','内科','2026-11-01',"
                + "'2026-11-01 09:00:00.000',50.00,'" + idem + "')";
    }

    static void insertSchedule() throws SQLException {
        execRaw("INSERT INTO t_doctor(department_id,doctor_code,doctor_name) VALUES(1,'D1','张三')");
        execRaw("INSERT INTO t_schedule(doctor_id,department_id,work_date,time_period,slot_start,slot_end,"
                + "total_slots,booked_slots,price) VALUES(10,1,'2026-11-01',1,"
                + "'2026-11-01 09:00:00.000','2026-11-01 09:30:00.000',5,0,50.00)");
        System.out.println("   已造 1 条排期，已约 0/5");
    }

    static void checkCheckConstraint() throws SQLException {
        System.out.println("\n-- ck_schedule_slots (booked_slots <= total_slots) --");
        probe("把已约数改成超过总号源（期望【拦截】= CHECK 生效）",
                "UPDATE t_schedule SET booked_slots=99 WHERE id=1");
    }

    static void checkSeedData() throws SQLException {
        System.out.println("\n-- 初始化数据 --");
        System.out.println("   科室数 = " + scalar("SELECT COUNT(*) FROM t_department"));
        System.out.println("   医生数 = " + scalar("SELECT COUNT(*) FROM t_doctor"));
        System.out.println("   （第 2 次执行后应与第 1 次相同，说明 ON DUPLICATE KEY UPDATE 生效）");
    }

    // ---------- 基础设施 ----------
    static boolean runScript(String sql) {
        StringBuilder errs = new StringBuilder();
        int okCount = 0, errCount = 0;
        for (String stmt : splitStatements(sql)) {
            String s = stmt.trim();
            if (s.isEmpty()) continue;
            try (Statement st = conn.createStatement()) {
                st.execute(s);
                okCount++;
            } catch (SQLException e) {
                errCount++;
                String head = s.replaceAll("\\s+", " ");
                if (head.length() > 90) head = head.substring(0, 90) + "...";
                errs.append("   errno=").append(e.getErrorCode()).append(" [").append(head).append("] ")
                        .append(e.getMessage()).append("\n");
            }
        }
        System.out.println("   执行成功 " + okCount + " 条，失败 " + errCount + " 条");
        if (errs.length() > 0) System.out.println(errs);
        return errCount == 0;
    }

    /** 按分号切分，跳过注释行与引号内的分号（本脚本无存储过程，简单切分足够） */
    static List<String> splitStatements(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        for (String line : sql.split("\n")) {
            String t = line.trim();
            // 跳过纯注释行
            if (t.startsWith("--") || t.isEmpty()) continue;
            for (char c : line.toCharArray()) {
                if (c == '\'') inSingle = !inSingle;
                if (c == ';' && !inSingle) {
                    out.add(cur.toString());
                    cur.setLength(0);
                } else {
                    cur.append(c);
                }
            }
            cur.append('\n');
        }
        if (cur.toString().trim().length() > 0) out.add(cur.toString());
        return out;
    }

    static void probe(String label, String sql) {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate(sql);
            System.out.println("   [成功] " + label);
        } catch (SQLException e) {
            System.out.println("   [拦截] " + label + " → errno=" + e.getErrorCode());
        }
    }

    static void execRaw(String sql) throws SQLException {
        try (Statement st = conn.createStatement()) { st.execute(sql); }
    }

    static int scalar(String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next(); return rs.getInt(1);
        }
    }

    static void useDb() throws SQLException {
        try (Statement st = conn.createStatement()) { st.execute("USE " + DB); }
    }

    // ★ 不硬编码密码：用 $env:VERIFY_DB_PASSWORD 传入（用户名默认 root）
    static void connect() {
        String user = System.getenv("VERIFY_DB_USER");
        if (user == null || user.isEmpty()) user = "root";
        String pwd = System.getenv("VERIFY_DB_PASSWORD");
        if (pwd == null) pwd = "";
        try {
            conn = DriverManager.getConnection(
                    "jdbc:mysql://127.0.0.1:3306/?useSSL=false&allowPublicKeyRetrieval=true"
                            + "&serverTimezone=Asia/Shanghai&connectTimeout=3000&socketTimeout=30000", user, pwd);
            System.out.println(">> 连接成功 user=" + user);
        } catch (SQLException e) {
            System.out.println("   连接失败: " + e.getMessage());
            System.out.println("   提示：设 VERIFY_DB_PASSWORD 环境变量后重试");
        }
    }
}
