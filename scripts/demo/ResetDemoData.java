import redis.clients.jedis.Jedis;
import java.sql.*;

/**
 * ============================================================================
 *  演示/压测前的数据重置
 * ============================================================================
 *  用法：
 *    java -cp ".;mysql-connector-j.jar;jedis.jar" ResetDemoData <scheduleId> <totalSlots>
 *    java -cp ... ResetDemoData 2 200000     # 放 20 万号，用于吞吐压测
 *    java -cp ... ResetDemoData 1 10         # 只放 10 号，用于防超卖验证
 *
 *  做的事：
 *    1) 清空 t_appointment
 *    2) 把指定排期的 total_slots 设为 totalSlots、booked_slots 归零
 *    3) 清理 Redis 里所有 demo2: 前缀的键（库存/去重/延时队列/限流/缓存/记忆）
 *
 *  ★ 为什么必须清 Redis：去重集合会记住上一轮的 userId，
 *    不清就会出现"同一批用户全部返回重复请求"的假象。
 * ============================================================================
 */
public class ResetDemoData {

    static final String DB_URL = "jdbc:mysql://127.0.0.1:3306/smart_appointment"
            + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";

    public static void main(String[] args) throws Exception {
        long scheduleId = args.length > 0 ? Long.parseLong(args[0]) : 2L;
        int totalSlots = args.length > 1 ? Integer.parseInt(args[1]) : 200_000;

        String dbPwd = env("VERIFY_DB_PASSWORD", "1234");
        String dbUser = env("VERIFY_DB_USER", "root");

        try (Connection c = DriverManager.getConnection(DB_URL, dbUser, dbPwd);
             Statement st = c.createStatement()) {
            st.executeUpdate("DELETE FROM t_appointment");
            st.executeUpdate("UPDATE t_schedule SET total_slots=" + totalSlots
                    + ", booked_slots=0 WHERE id=" + scheduleId);
            try (ResultSet rs = st.executeQuery(
                    "SELECT id,total_slots,booked_slots FROM t_schedule WHERE id=" + scheduleId)) {
                if (rs.next()) {
                    System.out.println(">> MySQL 已重置 scheduleId=" + rs.getLong(1)
                            + " total=" + rs.getInt(2) + " booked=" + rs.getInt(3));
                } else {
                    System.out.println("!! 排期不存在 scheduleId=" + scheduleId);
                }
            }
        }

        try (Jedis jedis = new Jedis(env("VERIFY_REDIS_HOST", "127.0.0.1"),
                Integer.parseInt(env("VERIFY_REDIS_PORT", "6379")))) {
            String rp = System.getenv("VERIFY_REDIS_PASSWORD");
            if (rp != null && !rp.isEmpty()) {
                jedis.auth(rp);
            }
            java.util.Set<String> keys = jedis.keys("demo2:*");
            if (keys != null && !keys.isEmpty()) {
                jedis.del(keys.toArray(new String[0]));
                System.out.println(">> Redis 已清理 demo2:* 共 " + keys.size() + " 个 key");
            } else {
                System.out.println(">> Redis 无 demo2:* 残留");
            }
        }

        System.out.println(">> 重置完成，别忘了调用 /api/booking/admin/preheat/{id} 预热号源");
    }

    static String env(String k, String d) {
        String v = System.getenv(k);
        return (v == null || v.isEmpty()) ? d : v;
    }
}
