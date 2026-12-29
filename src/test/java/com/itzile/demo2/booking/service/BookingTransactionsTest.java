package com.itzile.demo2.booking.service;

import com.itzile.demo2.booking.domain.AppointmentStatus;
import com.itzile.demo2.booking.controller.BookingController;
import com.itzile.demo2.common.exception.GlobalExceptionHandler;
import com.itzile.demo2.infra.security.LoginUser;
import com.itzile.demo2.infra.security.UserContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import com.itzile.demo2.booking.mapper.AppointmentMapper;
import com.itzile.demo2.booking.mapper.ScheduleMapper;
import com.itzile.demo2.infra.mq.mapper.OutboxMapper;
import com.itzile.demo2.infra.mq.NoticeWriter;
import com.itzile.demo2.booking.service.impl.BookingTransactions;
import com.itzile.demo2.booking.service.impl.DelayTaskServiceImpl;
import com.itzile.demo2.booking.service.impl.SlotAdmission;
import com.itzile.demo2.booking.task.StockAuditTask;
import com.itzile.demo2.common.constant.RedisKeyConst;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import com.itzile.demo2.booking.service.impl.BookingServiceImpl;
import com.itzile.demo2.booking.dto.GrabResult;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.config.properties.BookingProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.util.ArrayList;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** 仅在导入 schema.sql 的全新本地 demo2_phase2_test 库上运行。 */
@EnabledIfEnvironmentVariable(named = "DEMO2_TEST_PORT", matches = "[0-9]+")
class BookingTransactionsTest {
    @EnableTransactionManagement
    static class TxConfig {}

    @Test
    void atomicHoldAndExpiry() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + System.getenv("DEMO2_TEST_PORT")
                + "/demo2_phase2_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai",
                "root", System.getenv("DEMO2_TEST_PASSWORD"));
        var db = new JdbcTemplate(ds);
        for (var table : new String[]{"t_schedule","t_appointment","t_outbox_event"}) {
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        var sessions = new SqlSessionTemplate(factory.getObject());
        sessions.getConfiguration().addMapper(ScheduleMapper.class);
        sessions.getConfiguration().addMapper(AppointmentMapper.class);
        sessions.getConfiguration().addMapper(OutboxMapper.class);
        var orders = sessions.getMapper(AppointmentMapper.class);
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(TxConfig.class, BookingTransactions.class, BookingProperties.class);
            ctx.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(ds));
            ctx.registerBean(ScheduleMapper.class, () -> sessions.getMapper(ScheduleMapper.class));
            ctx.registerBean(AppointmentMapper.class, () -> orders);
            ctx.registerBean(OutboxMapper.class, () -> sessions.getMapper(OutboxMapper.class));
            ctx.register(NoticeWriter.class);
            ctx.refresh();
            var tx = ctx.getBean(BookingTransactions.class);
            db.update("""
                    INSERT INTO t_schedule(id,doctor_id,department_id,work_date,time_period,slot_start,slot_end,total_slots)
                    VALUES(1,999,1,CURDATE()+INTERVAL 1 DAY,1,NOW()+INTERVAL 1 DAY,NOW()+INTERVAL 25 HOUR,20)
                    """);
            assertThrows(IllegalStateException.class, () -> tx.hold(1L,1L,"missing",1));
            checkCounts(db,0,0,0);
            db.update("UPDATE t_schedule SET doctor_id=1 WHERE id=1");

            db.execute("CREATE TRIGGER fail_event BEFORE INSERT ON t_outbox_event FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test'");
            try {
                assertThrows(DataAccessException.class, () -> tx.hold(1L,1L,"rollback",1));
                checkCounts(db,0,0,0);
            } finally {
                db.execute("DROP TRIGGER fail_event");
            }

            var pool = Executors.newFixedThreadPool(24);
            try {
                var tasks = new ArrayList<Callable<Boolean>>();
                for (long i = 1; i <= 200; i++) {
                    long uid = i;
                    tasks.add(() -> {
                        try {
                            var held = tx.hold(uid,1L,"key",1);
                            assertEquals(AppointmentStatus.PENDING, held.status());
                            assertEquals(held.serverTime().plusMinutes(15), held.confirmDeadline());
                            return true;
                        } catch (BizException e) {
                            assertEquals(ResultCode.SOLD_OUT, e.getResultCode());
                            return false;
                        }
                    });
                }
                int held = 0;
                for (var result : pool.invokeAll(tasks)) if (result.get()) held++;
                assertEquals(20, held);
            } finally {
                pool.shutdownNow();
            }
            checkCounts(db,20,20,20);
            long uid = db.queryForObject("SELECT MIN(user_id) FROM t_appointment", Long.class);
            var first = orders.findRequest(uid,"key");
            String no = first.appointmentNo();
            assertEquals(no, tx.hold(uid,1L,"key",1).appointmentNo());
            assertEquals(ResultCode.DUPLICATE_REQUEST,
                    assertThrows(BizException.class, () -> tx.hold(uid,1L,"other",1)).getResultCode());
            assertFalse(tx.expire(no,1L,uid));
            db.update("UPDATE t_appointment SET confirm_deadline=NOW(3) WHERE appointment_no=?",no);
            assertEquals(no, orders.overdue(10).get(0).appointmentNo());
            assertTrue(tx.expire(no,1L,uid));
            assertFalse(tx.expire(no,1L,uid));
            checkCounts(db,19,20,21);
            assertNotEquals(no, tx.hold(uid,1L,"new",3).appointmentNo());
            assertFalse(tx.expire(no,1L,uid));
            checkCounts(db,20,21,22);
            var props = new BookingProperties();
            props.setAsyncSideEffectsEnabled(false);
            var service = new BookingServiceImpl(null, ctx.getBean(ScheduleMapper.class), tx, null, props);
            assertEquals(AppointmentStatus.EXPIRED, service.grab(uid,1L,"KEY",1).status());
            assertEquals(no, service.lookup(uid,"key").appointmentNo());
            assertNull(service.lookup(900L,"key"));
            assertEquals(ResultCode.PARAM_ERROR, assertThrows(BizException.class,
                    () -> service.grab(900L,1L," ",1)).getResultCode());
            checkCounts(db,20,21,22);
            verifyConcurrentRequests(db, service);
            verifyLifecycle(db, service, tx);
            verifyExpiryRecovery(db, service, tx, orders, ctx.getBean(ScheduleMapper.class));
            OutboxChecks.verify(db,ctx);
        }
    }

    private void verifyExpiryRecovery(JdbcTemplate db, BookingService service, BookingTransactions tx,
                                      AppointmentMapper orders, ScheduleMapper schedules) throws Exception {
        var unavailable = new StringRedisTemplate() {
            @Override public ZSetOperations<String,String> opsForZSet() {
                throw new IllegalStateException("simulated Redis outage");
            }
        };
        var worker = new DelayTaskServiceImpl(unavailable,orders,tx,new SlotAdmission(unavailable,schedules,new BookingProperties()));
        int initial = booked(db);
        String bad = service.grab(980L,2L,"bad",1).appointmentNo();
        String good = service.grab(981L,2L,"good",1).appointmentNo();
        db.update("UPDATE t_appointment SET confirm_deadline=NOW(3) WHERE appointment_no IN (?,?)",bad,good);
        db.execute("CREATE TRIGGER reject_expiry BEFORE INSERT ON t_outbox_event FOR EACH ROW BEGIN "
                + "IF NEW.aggregate_id='" + bad + "' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test'; END IF; END");
        try {
            assertEquals(0,worker.pollAndCancel(1));
            assertEquals(1,orders.failures(bad));
            assertEquals(1,worker.pollAndCancel(1));
            assertEquals(AppointmentStatus.EXPIRED, service.detail(981L,good).status());
            assertEquals(initial+1,booked(db));
            for (int i=2;i<=6;i++) {
                db.update("UPDATE t_appointment SET expiry_retry_at=NOW(3) WHERE appointment_no=?",bad);
                assertEquals(0,worker.pollAndCancel(1));
                assertEquals(i,orders.failures(bad));
            }
            assertEquals(1,events(db,bad));
            assertEquals(1,schedules.auditStock(1,1).get(0).exhausted());
            db.update("UPDATE t_appointment SET expiry_retry_at=NOW(3) WHERE appointment_no=?",bad);
            assertTrue(orders.overdue(1).isEmpty());
        } finally {
            db.execute("DROP TRIGGER reject_expiry");
        }
        db.update("UPDATE t_appointment SET expiry_failures=0,expiry_retry_at=NULL WHERE appointment_no=?",bad);
        assertEquals(1,orders.claimExpiry(bad,"abandoned"));
        assertEquals(0,worker.pollAndCancel(1));
        db.update("UPDATE t_appointment SET expiry_retry_at=NOW(3) WHERE appointment_no=?",bad);
        assertEquals(1,orders.claimExpiry(bad,"replacement"));
        assertFalse(tx.expireClaimed(bad,2L,980L,"abandoned"));
        assertEquals(0,orders.failExpiry(bad,"abandoned"));
        db.update("UPDATE t_appointment SET expiry_retry_at=NOW(3) WHERE appointment_no=?",bad);
        var pool = Executors.newFixedThreadPool(8);
        try {
            var start = new CyclicBarrier(8);
            var jobs = new ArrayList<Callable<Integer>>();
            for (int i=0;i<8;i++) jobs.add(() -> {
                var instance = new DelayTaskServiceImpl(unavailable,orders,tx,new SlotAdmission(unavailable,schedules,new BookingProperties()));
                start.await(10,TimeUnit.SECONDS);
                return instance.pollAndCancel(1);
            });
            int total = 0;
            for (var f : pool.invokeAll(jobs)) total += f.get();
            assertEquals(1,total);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(initial,booked(db));
        assertEquals(2,events(db,bad));
        db.update("UPDATE t_schedule SET booked_slots=booked_slots+1 WHERE id=2");
        var audit = schedules.auditStock(1,1).get(0);
        assertEquals(initial,audit.occupied());
        assertEquals(initial+1,audit.booked());
        new StockAuditTask(schedules).audit();
        assertEquals(initial+1,booked(db));
        db.update("UPDATE t_schedule SET booked_slots=booked_slots-1 WHERE id=2");

        String port = System.getenv("DEMO2_TEST_REDIS_PORT");
        if (port == null) return;
        var config = new RedisStandaloneConfiguration("127.0.0.1",Integer.parseInt(port));
        config.setPassword(System.getenv("DEMO2_TEST_REDIS_PASSWORD"));
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(factory);
            var online = new DelayTaskServiceImpl(redis,orders,tx,new SlotAdmission(redis,schedules,new BookingProperties()));
            String key = RedisKeyConst.delayZSetKey();
            assertFalse(redis.hasKey(key), "requires an isolated empty Redis instance");
            String no = service.grab(982L,2L,"redis",1).appointmentNo();
            db.update("UPDATE t_appointment SET confirm_deadline=NOW(3) WHERE appointment_no=?",no);
            redis.opsForZSet().add(key,"malformed",1);
            online.scheduleCancel(no,2L,982L,java.time.Duration.ZERO);
            assertEquals(1,online.pollAndCancel(10));
            assertFalse(redis.hasKey(key));
            assertEquals(initial,booked(db));
            assertEquals(2,events(db,no));
        } finally {
            factory.destroy();
        }
    }

    private void verifyLifecycle(JdbcTemplate db, BookingService service, BookingTransactions tx) throws Exception {
        long uid = 950L;
        int initial = booked(db);
        String no = service.grab(uid,2L,"first",1).appointmentNo();
        var mvc = MockMvcBuilders.standaloneSetup(new BookingController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String url = "/api/booking/appointments/" + no;
        try {
            mvc.perform(get(url)).andExpect(jsonPath("$.code").value(401));
            UserContext.set(new LoginUser(951L,"USER","test"));
            mvc.perform(get(url)).andExpect(jsonPath("$.code").value(1005));
            mvc.perform(post(url+"/confirm")).andExpect(jsonPath("$.code").value(1005));
            mvc.perform(post(url+"/cancel")).andExpect(jsonPath("$.code").value(1005));
            UserContext.set(new LoginUser(uid,"USER","test"));
            mvc.perform(get(url)).andExpect(jsonPath("$.data.canConfirm").value(true));
            for (int i = 0; i < 2; i++) {
                mvc.perform(post(url+"/confirm")).andExpect(jsonPath("$.code").value(0))
                        .andExpect(jsonPath("$.data.status").value("CONFIRMED"))
                        .andExpect(jsonPath("$.data.confirmedAt").exists());
            }
            assertFalse(tx.expire(no,2L,uid));
            assertEquals(initial+1, booked(db));
            db.execute("CREATE TRIGGER fail_cancel BEFORE INSERT ON t_outbox_event FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test'");
            try {
                assertThrows(DataAccessException.class, () -> service.cancel(uid,no));
                assertEquals(AppointmentStatus.CONFIRMED, service.detail(uid,no).status());
                assertEquals(initial+1, booked(db));
            } finally {
                db.execute("DROP TRIGGER fail_cancel");
            }
            for (int i = 0; i < 2; i++) {
                mvc.perform(post(url+"/cancel")).andExpect(jsonPath("$.code").value(0))
                        .andExpect(jsonPath("$.data.status").value("CANCELLED"));
            }
            mvc.perform(post(url+"/confirm")).andExpect(jsonPath("$.code").value(1006))
                    .andExpect(jsonPath("$.data.status").value("CANCELLED"));
            assertEquals(3, events(db,no));
            assertEquals(initial, booked(db));
            String next = service.grab(uid,2L,"next",1).appointmentNo();
            assertNotEquals(no,next);
            assertEquals(AppointmentStatus.CANCELLED,service.grab(uid,2L,"first",1).status());
            assertFalse(tx.expire(no,2L,uid));
            assertEquals(initial+1, booked(db));
            assertEquals(AppointmentStatus.CANCELLED,service.cancel(uid,next).status());
            assertEquals(initial, booked(db));
        } finally {
            UserContext.clear();
        }
        var pool = Executors.newFixedThreadPool(12);
        try {
            for (boolean due : new boolean[]{false,true}) {
                var key = "race-" + due;
                String order = service.grab(uid,2L,key,1).appointmentNo();
                if (due) db.update("UPDATE t_appointment SET confirm_deadline=NOW(3) WHERE appointment_no=?",order);
                var start = new CyclicBarrier(12);
                var tasks = new ArrayList<Callable<Void>>();
                for (int i=0; i<12; i++) {
                    boolean confirm = i%2==0;
                    tasks.add(() -> {
                        start.await(10,TimeUnit.SECONDS);
                        if (confirm) service.confirm(uid,order);
                        else tx.expire(order,2L,uid);
                        return null;
                    });
                }
                for (var f : pool.invokeAll(tasks)) f.get();
                assertEquals(due ? AppointmentStatus.EXPIRED : AppointmentStatus.CONFIRMED,
                        service.detail(uid,order).status());
                assertEquals(2, events(db,order));
                assertEquals(initial+(due ? 0 : 1),booked(db));
                if (!due) {
                    var cancellations = new ArrayList<Callable<AppointmentStatus>>();
                    for (int i=0; i<12; i++) cancellations.add(() -> {
                        start.await(10,TimeUnit.SECONDS);
                        return service.cancel(uid,order).status();
                    });
                    for (var f : pool.invokeAll(cancellations)) assertEquals(AppointmentStatus.CANCELLED,f.get());
                    assertEquals(3,events(db,order));
                }
                assertEquals(initial,booked(db));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private int booked(JdbcTemplate db) {
        return db.queryForObject("SELECT booked_slots FROM t_schedule WHERE id=2",Integer.class);
    }

    private int events(JdbcTemplate db, String no) {
        return db.queryForObject("SELECT COUNT(*) FROM t_outbox_event WHERE aggregate_id=?",Integer.class,no);
    }

    private void verifyConcurrentRequests(JdbcTemplate db, BookingServiceImpl service) throws Exception {
        for (int i = 2; i <= 3; i++) {
            db.update("""
                    INSERT INTO t_schedule(id,doctor_id,department_id,work_date,time_period,slot_start,slot_end,total_slots)
                    VALUES(?,1,1,CURDATE()+INTERVAL ? DAY,1,NOW()+INTERVAL ? DAY,NOW()+INTERVAL ? DAY,20)
                    """, i,i,i,i+1);
        }
        var pool = Executors.newFixedThreadPool(12);
        try {
            var start = new CyclicBarrier(12);
            var tasks = new ArrayList<Callable<GrabResult>>();
            for (int i = 0; i < 12; i++) {
                tasks.add(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return service.grab(901L,2L,"retry",1);
                });
            }
            int created = 0;
            var numbers = new java.util.HashSet<String>();
            for (var future : pool.invokeAll(tasks)) {
                var result = future.get();
                if (!result.replayed()) created++;
                numbers.add(result.appointmentNo());
            }
            assertEquals(1, created);
            assertEquals(1, numbers.size());
            assertEquals(11, race(pool, service, 902L, false));
            assertEquals(11, race(pool, service, 903L, true));
            assertEquals(3, db.queryForObject("SELECT SUM(booked_slots) FROM t_schedule WHERE id>1", Integer.class));
            assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM t_appointment WHERE schedule_id>1", Integer.class));
            assertEquals(25, db.queryForObject("SELECT COUNT(*) FROM t_outbox_event", Integer.class));
        } finally {
            pool.shutdownNow();
        }
    }

    private int race(ExecutorService pool, BookingServiceImpl service, long user, boolean crossSlot) throws Exception {
        var start = new CyclicBarrier(12);
        var tasks = new ArrayList<Callable<Boolean>>();
        for (int i = 0; i < 12; i++) {
            long sid = crossSlot ? 2L + i % 2 : 2L;
            String key = crossSlot ? "shared" : "distinct-" + i;
            tasks.add(() -> {
                start.await(10, TimeUnit.SECONDS);
                try {
                    return service.grab(user,sid,key,1).replayed();
                } catch (BizException ex) {
                    assertEquals(crossSlot ? ResultCode.REQUEST_KEY_CONFLICT : ResultCode.DUPLICATE_REQUEST,
                            ex.getResultCode());
                    return true;
                }
            });
        }
        int notCreated = 0;
        for (var future : pool.invokeAll(tasks)) if (future.get()) notCreated++;
        if (crossSlot) {
            var winner = service.lookup(user,"shared");
            assertEquals(ResultCode.REQUEST_KEY_CONFLICT, assertThrows(BizException.class,
                    () -> service.grab(user,5L-winner.scheduleId(),"shared",1)).getResultCode());
        }
        return notCreated;
    }

    private void checkCounts(JdbcTemplate db, int booked, int orders, int events) {
        assertEquals(booked, db.queryForObject("SELECT booked_slots FROM t_schedule WHERE id=1", Integer.class));
        assertEquals(orders, db.queryForObject("SELECT COUNT(*) FROM t_appointment", Integer.class));
        assertEquals(events, db.queryForObject("SELECT COUNT(*) FROM t_outbox_event", Integer.class));
    }
}
