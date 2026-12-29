import com.itzile.demo2.booking.mapper.*;
import com.itzile.demo2.booking.service.impl.*;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.config.properties.BookingProperties;
import com.itzile.demo2.config.properties.BookingProperties.Admission;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.zaxxer.hikari.*;
import org.mybatis.spring.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class GrabComparison {
    @EnableTransactionManagement static class TxConfig {}
    static final int WORKERS=32, REQUESTS=400, SLOTS=20;
    static long sid=100;

    public static void main(String[] args) throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:mysql://127.0.0.1:"+Integer.parseInt(System.getenv("DEMO2_TEST_PORT"))
                +"/demo2_phase2_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai");
        cfg.setUsername("root");
        cfg.setPassword(System.getenv("DEMO2_TEST_PASSWORD"));
        cfg.setMaximumPoolSize(20);
        try (var ds = new HikariDataSource(cfg); var ctx = new AnnotationConfigApplicationContext()) {
            var db = new JdbcTemplate(ds);
            check(db.queryForObject("SELECT COUNT(*) FROM t_schedule",Integer.class)==0);
            var factory = new SqlSessionFactoryBean();
            factory.setDataSource(ds);
            var sessions = new SqlSessionTemplate(factory.getObject());
            sessions.getConfiguration().addMapper(ScheduleMapper.class);
            sessions.getConfiguration().addMapper(AppointmentMapper.class);
            ctx.register(TxConfig.class,BookingTransactions.class,BookingProperties.class);
            ctx.registerBean(DataSourceTransactionManager.class,()->new DataSourceTransactionManager(ds));
            ctx.registerBean(ScheduleMapper.class,()->sessions.getMapper(ScheduleMapper.class));
            ctx.registerBean(AppointmentMapper.class,()->sessions.getMapper(AppointmentMapper.class));
            ctx.refresh();
            var props=ctx.getBean(BookingProperties.class);
            props.setAsyncSideEffectsEnabled(false);
            var schedules=ctx.getBean(ScheduleMapper.class);
            var tx=ctx.getBean(BookingTransactions.class);
            var pool=Executors.newFixedThreadPool(WORKERS);
            var conf=new RedisStandaloneConfiguration("127.0.0.1",Integer.parseInt(System.getenv("DEMO2_TEST_REDIS_PORT")));
            conf.setPassword(System.getenv("DEMO2_TEST_REDIS_PASSWORD"));
            var factoryRedis=new LettuceConnectionFactory(conf);
            factoryRedis.afterPropertiesSet();
            try {
                var redis=new StringRedisTemplate(factoryRedis);
                var gate=new SlotAdmission(redis,schedules,props);
                var service=new BookingServiceImpl(gate,schedules,tx,null,props);
                props.setAdmission(Admission.LUA);
                verify(db,redis,service,schedules,tx,props,ctx.getBean(AppointmentMapper.class),gate);
                var modes=Admission.values();
                for(int i=0;i<=6;i++) {
                    for(int j=0;j<modes.length;j++) {
                        var mode=modes[(i+j)%modes.length];
                        props.setAdmission(mode);
                        run(db,service,pool,mode.name(),i);
                    }
                }
            } finally {
                pool.shutdownNow();
                factoryRedis.destroy();
            }
        }
    }

    static void verify(JdbcTemplate db,StringRedisTemplate redis,BookingServiceImpl service,
                       ScheduleMapper schedules,BookingTransactions tx,BookingProperties props,
                       AppointmentMapper orders,SlotAdmission gate) {
        long id=setup(db);
        String hash="demo2:booking:{"+id+"}:admission";
        check(!redis.hasKey(hash));
        var first=service.grab(1L,id,"first",1);
        check("19".equals(redis.opsForHash().get(hash,"left")));
        service.preheat(id);
        check(service.grab(1L,id,"first",1).replayed());
        try {
            service.grab(1L,id,"other",1);
            throw new AssertionError();
        } catch(BizException ex) { check(ex.getResultCode()==ResultCode.DUPLICATE_REQUEST); }
        service.cancel(1L,first.appointmentNo());
        service.cancel(1L,first.appointmentNo());
        check("20".equals(redis.opsForHash().get(hash,"left")));
        var next=service.grab(1L,id,"new",1);
        service.cancel(1L,first.appointmentNo());
        check("19".equals(redis.opsForHash().get(hash,"left")));
        db.update("UPDATE t_appointment SET confirm_deadline=NOW(3) WHERE appointment_no=?",next.appointmentNo());
        check(new DelayTaskServiceImpl(redis,orders,tx,gate).pollAndCancel(5)==1);
        check("20".equals(redis.opsForHash().get(hash,"left")));
        db.update("UPDATE t_schedule SET status=2 WHERE id=?",id);
        try {
            service.grab(2L,id,"closed",1);
            throw new AssertionError();
        } catch(BizException ex) { check(ex.getResultCode()==ResultCode.SOLD_OUT); }
        check("20".equals(redis.opsForHash().get(hash,"left")));
        db.update("UPDATE t_schedule SET status=1,doctor_id=999 WHERE id=?",id);
        try {
            service.grab(2L,id,"broken",1);
            throw new AssertionError();
        } catch(IllegalStateException ex) { check(!redis.hasKey(hash)); }
        db.update("UPDATE t_schedule SET doctor_id=1 WHERE id=?",id);
        check(schedules.remaining(id)==20);
        service.preheat(id);
        redis.opsForHash().put(hash,"left","0");
        check(!service.grab(3L,id,"stale",1).replayed());
        var unavailable=new StringRedisTemplate() {
            @Override public <T> T execute(org.springframework.data.redis.core.script.RedisScript<T> script,
                                          List<String> keys,Object... args) {
                throw new org.springframework.data.redis.RedisConnectionFailureException("simulated outage");
            }
        };
        var offline=new BookingServiceImpl(new SlotAdmission(unavailable,schedules,props),
                schedules,tx,null,props);
        check(!offline.grab(4L,id,"offline",1).replayed());
        check(schedules.remaining(id)==18);
        System.out.println("GATE replay, rollback, expiry, rebooking, stale snapshot and fallback passed");
    }

    static long setup(JdbcTemplate db) {
        long id=++sid;
        db.update("""
                INSERT INTO t_schedule(id,doctor_id,department_id,work_date,time_period,slot_start,slot_end,total_slots)
                VALUES(?,1,1,CURDATE()+INTERVAL 1 DAY,1,CURDATE()+INTERVAL 1 DAY+INTERVAL ? MINUTE,
                       CURDATE()+INTERVAL 1 DAY+INTERVAL ? MINUTE,?)
                """,id,id,id+1,SLOTS);
        return id;
    }

    static void run(JdbcTemplate db,BookingServiceImpl service,ExecutorService pool,String mode,int round)
            throws Exception {
        long id=setup(db);
        var cursor=new AtomicInteger();
        var held=new AtomicInteger();
        var sold=new AtomicInteger();
        long[] latency=new long[REQUESTS];
        var start=new CountDownLatch(1);
        var ready=new CountDownLatch(WORKERS);
        var futures=new ArrayList<Future<?>>();
        for(int t=0;t<WORKERS;t++) futures.add(pool.submit(()->{
            ready.countDown();
            start.await();
            for(int i;(i=cursor.getAndIncrement())<REQUESTS;) {
                long before=System.nanoTime();
                try {
                    check(!service.grab(10000L+i,id,"request-"+id+"-"+i,1).replayed());
                    held.incrementAndGet();
                } catch(BizException e) {
                    if(e.getResultCode()!=ResultCode.SOLD_OUT) throw e;
                    sold.incrementAndGet();
                }
                latency[i]=System.nanoTime()-before;
            }
            return null;
        }));
        ready.await();
        long begin=System.nanoTime();
        start.countDown();
        for(var f:futures) f.get(60,TimeUnit.SECONDS);
        double seconds=(System.nanoTime()-begin)/1e9;
        Arrays.sort(latency);
        check(held.get()==SLOTS && sold.get()==REQUESTS-SLOTS);
        check(db.queryForObject("SELECT booked_slots FROM t_schedule WHERE id=?",Integer.class,id)==SLOTS);
        check(db.queryForObject("SELECT COUNT(*) FROM t_appointment WHERE schedule_id=? AND status=6",Integer.class,id)==SLOTS);
        check(db.queryForObject("SELECT COUNT(*) FROM t_outbox_event e JOIN t_appointment a ON e.aggregate_id=a.appointment_no WHERE a.schedule_id=? AND e.event_type='HELD'",Integer.class,id)==SLOTS);
        System.out.printf(Locale.ROOT,"BENCH %s round=%d held=%d sold=%d QPS=%.1f P95=%.2f P99=%.2f%n",
            mode,round,held.get(),sold.get(),REQUESTS/seconds,latency[REQUESTS*95/100-1]/1e6,latency[REQUESTS*99/100-1]/1e6);
    }
    static void check(boolean ok) { if(!ok) throw new AssertionError(); }
}
