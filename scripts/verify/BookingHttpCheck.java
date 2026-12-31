import com.fasterxml.jackson.databind.*;
import com.itzile.demo2.Demo2Application;
import com.itzile.demo2.common.constant.RedisKeyConst;
import com.itzile.demo2.infra.mq.AppointmentEvent;
import com.itzile.demo2.infra.security.JwtTokenProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import jakarta.servlet.Filter;
import java.nio.file.*;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** 只在新建的本机测试库和独立 Redis 中运行。 */
public class BookingHttpCheck {
    static final int USERS=200, SLOTS=20;
    static final AtomicInteger running=new AtomicInteger(), serverPeak=new AtomicInteger();
    final List<String> samples=new ArrayList<>(List.of("round,user,code,start_us,end_us"));
    final List<String> summary=new ArrayList<>(List.of(
            "round,requests,peak_client,held,sold_out,other,start_spread_ms,elapsed_ms,qps,p50_ms,p95_ms,p99_ms,peak_server"));
    final ObjectMapper json=new ObjectMapper();
    final HttpClient client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build();
    final ExecutorService pool=Executors.newFixedThreadPool(USERS);
    final JdbcTemplate db;
    final StringRedisTemplate redis;
    final JwtTokenProvider tokens;
    final KafkaListenerEndpointRegistry listeners;
    final String base;

    public static void main(String[] args) throws Exception {
        var broker=new EmbeddedKafkaKraftBroker(1,3,AppointmentEvent.TOPIC,AppointmentEvent.TOPIC+".DLT");
        broker.afterPropertiesSet();
        var app=new SpringApplication(Demo2Application.class);
        app.addInitializers(c -> {
            Filter filter=(req,res,chain)->{
                serverPeak.accumulateAndGet(running.incrementAndGet(),Math::max);
                try { chain.doFilter(req,res); } finally { running.decrementAndGet(); }
            };
            var registration=new FilterRegistrationBean<>(filter);
            registration.setName("testConcurrency");
            registration.addUrlPatterns("/api/booking/grab");
            c.getBeanFactory().registerSingleton("testConcurrency",registration);
        });
        try (var context=(ServletWebServerApplicationContext) app.run(
                "--spring.profiles.active=demo","--server.address=127.0.0.1","--server.port=0",
                "--spring.datasource.url=jdbc:mysql://127.0.0.1:"+port("DEMO2_TEST_PORT")
                    +"/demo2_http_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai",
                "--spring.datasource.username=root","--spring.datasource.password="+env("DEMO2_TEST_PASSWORD"),
                "--spring.data.redis.host=127.0.0.1","--spring.data.redis.port="+port("DEMO2_TEST_REDIS_PORT"),
                "--spring.data.redis.password="+env("DEMO2_TEST_REDIS_PASSWORD"),
                "--demo2.jwt.secret="+UUID.randomUUID()+UUID.randomUUID(),
                "--demo2.security.trust-header-identity=false","--demo2.jwt.dev-token-enabled=false",
                "--demo2.booking.admission=READ_FIRST","--demo2.booking.confirm-timeout-minutes=15",
                "--demo2.booking.async-side-effects-enabled=true","--demo2.booking.outbox.enabled=true",
                "--spring.kafka.bootstrap-servers="+broker.getBrokersAsString(),"--spring.kafka.listener.auto-startup=true",
                "--logging.level.root=WARN","--logging.level.com.itzile.demo2=WARN")) {
            var check=new BookingHttpCheck(context);
            try { check.run(); } finally { check.pool.shutdownNow(); }
        } finally { broker.destroy(); }
    }

    static String env(String name) { return Objects.requireNonNull(System.getenv(name),name); }
    static int port(String name) { return Integer.parseInt(env(name)); }

    BookingHttpCheck(ServletWebServerApplicationContext ctx) {
        base="http://127.0.0.1:"+ctx.getWebServer().getPort()+"/api/booking";
        db=ctx.getBean(JdbcTemplate.class);
        redis=ctx.getBean(StringRedisTemplate.class);
        tokens=ctx.getBean(JwtTokenProvider.class);
        listeners=ctx.getBean(KafkaListenerEndpointRegistry.class);
    }
    static void require(boolean ok,String msg) {
        if (!ok) throw new AssertionError(msg);
    }
    static void until(BooleanSupplier done,String msg) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);
        while (!done.getAsBoolean()) {
            require(System.nanoTime()<end,msg);
            Thread.sleep(100);
        }
    }
    int count(String sql,Object... args) {return db.queryForObject(sql,Integer.class,args);}
    void setup(int sid) {
        db.update("""
            INSERT INTO t_schedule(id,doctor_id,department_id,work_date,time_period,slot_start,slot_end,total_slots)
            VALUES(?,1,1,CURDATE()+INTERVAL 1 DAY,1,CURDATE()+INTERVAL 1 DAY+INTERVAL ? MINUTE,
                   CURDATE()+INTERVAL 1 DAY+INTERVAL ? MINUTE,?)
            """,sid,sid,sid+1,SLOTS);
    }
    HttpRequest.Builder request(String path,long user) {
        return HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(20))
                .header("Authorization","Bearer "+tokens.issue(user,"USER"));
    }
    HttpRequest grab(int sid,long uid) {
        return request("/grab",uid).header("Content-Type","application/json")
                .header("Idempotency-Key","http-"+sid+"-"+uid)
                .POST(HttpRequest.BodyPublishers.ofString("{\"scheduleId\":"+sid+"}")).build();
    }
    JsonNode send(HttpRequest req) throws Exception {
        var resp=client.send(req,HttpResponse.BodyHandlers.ofString());
        require(resp.statusCode()==200,"HTTP "+resp.statusCode());
        return json.readTree(resp.body());
    }
    JsonNode expect(HttpRequest req,int code) throws Exception {
        var resp=send(req);
        require(resp.path("code").asInt(-1)==code,"expected "+code+" got "+resp);
        return resp.path("data");
    }

    void run() throws Exception {
        for (var table:List.of("t_schedule","t_appointment","t_outbox_event","t_appointment_notice"))
            require(count("SELECT COUNT(*) FROM "+table)==0,"requires empty "+table);
        require(!redis.hasKey(RedisKeyConst.delayZSetKey()),"requires isolated Redis");
        setup(1);
        expect(HttpRequest.newBuilder(URI.create(base+"/grab")).header("X-User-Id","123")
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString("{\"scheduleId\":1}")).build(),401);
        var date=db.queryForObject("SELECT work_date FROM t_schedule WHERE id=1",String.class);
        var directory=expect(HttpRequest.newBuilder(URI.create(base).resolve("/api/clinic/doctors?date="+date))
                .timeout(Duration.ofSeconds(10)).GET().build(),0);
        String version=null;
        for(var row:directory) {
            if(row.path("scheduleId").asLong()==1) version=row.path("previewVersion").asText();
        }
        require(version!=null && version.matches("[0-9a-f]{64}"),"missing web preview");
        var payload=json.createObjectNode().put("scheduleId",1).put("previewVersion",version);
        var req=request("/grab",123).header("Content-Type","application/json")
                .header("Idempotency-Key","http-1-123")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build();
        String no=expect(req,0).get("appointmentNo").asText();
        expect(req,429);
        require(redis.hasKey(RedisKeyConst.rateLimitKey("bookingGrab","u:123")),"limiter not active");
        // 首次成功后页面未收到响应，重试期间排期调价，仍应返回原订单和原成交价格。
        db.update("UPDATE t_schedule SET price=15 WHERE id=1");
        try {
            until(()->!redis.hasKey(RedisKeyConst.rateLimitKey("bookingGrab","u:123")),"rate limit did not expire");
            var replay=expect(req,0);
            require(replay.path("replayed").asBoolean() && no.equals(replay.path("appointmentNo").asText()),
                    "web retry did not recover original order");
            require(count("SELECT booked_slots FROM t_schedule WHERE id=1")==1
                    && count("SELECT COUNT(*) FROM t_appointment WHERE appointment_no=? AND amount=0",no)==1
                    && count("SELECT COUNT(*) FROM t_outbox_event")==1,"web retry changed stock, price or events");
        } finally {
            db.update("UPDATE t_schedule SET price=0 WHERE id=1");
        }
        System.out.println("CHECK web preview replay after price change booked=1 orders=1 events=1 PASS");
        expect(request("/appointments/"+no,124).build(),1005);
        require(expect(request("/appointments/"+no+"/confirm",123).POST(HttpRequest.BodyPublishers.noBody()).build(),0)
                .get("status").asText().equals("CONFIRMED"),"confirm");
        expect(request("/appointments/"+no+"/cancel",123).POST(HttpRequest.BodyPublishers.noBody()).build(),0);
        until(()->count("SELECT COUNT(*) FROM t_appointment_notice WHERE appointment_no=?",no)==3,"notice");
        require(count("SELECT booked_slots FROM t_schedule WHERE id=1")==0,"cancel did not release");
        System.out.println("CHECK auth=401 rate=429 owner=1005 confirm_cancel=ok");
        for(int i=0;i<=3;i++) burst(i);
        faults();
        until(()->count("SELECT COUNT(*) FROM t_outbox_event WHERE status=1")==117
                && count("SELECT COUNT(*) FROM t_appointment_notice")==117,"final delivery");
        require(count("SELECT COUNT(*) FROM t_outbox_event")==117,"unexpected events");
        System.out.printf("CHECK final events=%d sent=%d receipts=%d%n",count("SELECT COUNT(*) FROM t_outbox_event"),
                count("SELECT COUNT(*) FROM t_outbox_event WHERE status=1"),count("SELECT COUNT(*) FROM t_appointment_notice"));
        Path dir=Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")),"booking-http-");
        Files.write(dir.resolve("http-rounds.csv"),summary);
        Files.write(dir.resolve("http-requests.csv"),samples);
        System.out.println("CHECK reports="+dir);
    }

    record Sample(long uid,int code,String no,long start,long end) {}
    void burst(int round) throws Exception {
        int sid=10+round;
        setup(sid);
        var start=new CountDownLatch(1);
        var ready=new CountDownLatch(USERS);
        var futures=new ArrayList<Future<Sample>>();
        var inFlight=new AtomicInteger();
        var peak=new AtomicInteger();
        for(int i=0;i<USERS;i++) {
            long uid=sid*1000L+i;
            var req=grab(sid,uid);
            futures.add(pool.submit(()->{
                ready.countDown();
                start.await();
                long begin=System.nanoTime();
                peak.accumulateAndGet(inFlight.incrementAndGet(),Math::max);
                try {
                    HttpResponse<String> response;
                    try { response=client.send(req,HttpResponse.BodyHandlers.ofString()); }
                    finally { inFlight.decrementAndGet(); }
                    long end=System.nanoTime();
                    var body=json.readTree(response.body());
                    int code=response.statusCode()==200?body.path("code").asInt(-1):-1;
                    return new Sample(uid,code,body.path("data").path("appointmentNo").asText(),begin,end);
                } catch(Exception e) {
                    System.err.println("request error "+e.getClass().getSimpleName());
                    return new Sample(uid,-1,"",begin,System.nanoTime());
                }
            }));
        }
        require(ready.await(20,TimeUnit.SECONDS),"client barrier");
        serverPeak.set(0);
        start.countDown();
        List<Sample> all=new ArrayList<>();
        for(var future:futures) all.add(future.get(30,TimeUnit.SECONDS));
        var lat=all.stream().mapToLong(s->s.end()-s.start()).sorted().toArray();
        var winners=all.stream().filter(s->s.code()==0).toList();
        long sold=all.stream().filter(s->s.code()==1001).count();
        int held=winners.size();
        long begin=all.stream().mapToLong(Sample::start).min().orElseThrow();
        long end=all.stream().mapToLong(Sample::end).max().orElseThrow();
        long spread=all.stream().mapToLong(Sample::start).max().orElseThrow()-begin;
        String line=String.format(Locale.ROOT,"%d,%d,%d,%d,%d,%d,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%d",
                round,USERS,peak.get(),held,sold,USERS-held-sold,spread/1e6,(end-begin)/1e6,
                USERS*1e9/(end-begin),lat[99]/1e6,lat[189]/1e6,lat[197]/1e6,serverPeak.get());
        System.out.println("BURST "+line);
        summary.add(line);
        for(var s:all) samples.add(round+","+s.uid()+","+s.code()+","+(s.start()-begin)/1000+","+(s.end()-begin)/1000);
        require(serverPeak.get()>0,"missing servlet samples");
        require(held==20 && sold==180,"unexpected codes "+all.stream().map(Sample::code).distinct().toList());
        require(count("SELECT booked_slots FROM t_schedule WHERE id=?",sid)==20,"stock");
        require(count("SELECT COUNT(*) FROM t_appointment WHERE schedule_id=?",sid)==20,"orders");
        for(var win:winners) {
            require(count("SELECT COUNT(*) FROM t_appointment WHERE appointment_no=? AND user_id=? AND schedule_id=? AND status=6",
                    win.no(),win.uid(),sid)==1,"winner mismatch");
            require(redis.opsForZSet().score(RedisKeyConst.delayZSetKey(),win.no()+"|"+sid+"|"+win.uid())!=null,"missing zset");
        }
        until(()->count("""
                SELECT COUNT(*) FROM t_appointment a JOIN t_outbox_event e ON a.appointment_no=e.aggregate_id
                JOIN t_appointment_notice n ON n.event_id=e.event_id AND n.user_id=a.user_id
                WHERE a.schedule_id=? AND e.status=1 AND e.event_type='HELD' AND n.visible=1
                """,sid)==20,"delivery");
        System.out.printf("CHECK round=%d db=20 orders=20 zset=20 sent=20 notices=20 lagMs=%.2f%n",
                round,(System.nanoTime()-end)/1e6);
        if(round==3) recycle(sid,winners);
    }

    void recycle(int sid,List<Sample> winners) throws Exception {
        for(var w:winners.subList(0,8)) {
            expect(request("/appointments/"+w.no()+"/confirm",w.uid())
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),0);
        }
        require(db.update("UPDATE t_appointment SET confirm_deadline=NOW(3) WHERE schedule_id=? AND status=6",sid)==12,
                "pending before expiry");
        until(()->count("SELECT booked_slots FROM t_schedule WHERE id=?",sid)==8,"expiry stock");
        require(count("SELECT COUNT(*) FROM t_appointment WHERE schedule_id=? AND status=5",sid)==12,"expired");
        for(int j=0;j<12;j++) expect(grab(sid,88000+j),0);
        expect(grab(sid,88999),1001);
        require(count("SELECT booked_slots FROM t_schedule WHERE id=?",sid)==20,"refill");
        require(count("SELECT COUNT(*) FROM t_appointment WHERE schedule_id=? AND status=1",sid)==8,"confirmed");
        require(count("SELECT COUNT(*) FROM t_appointment WHERE schedule_id=? AND status=6",sid)==12,"refill pending");
        until(()->count("SELECT COUNT(*) FROM t_appointment_notice")==115,"refill notices");
        System.out.println("CHECK confirmed=8 expired=12 refilled=12 booked=20 extra=1001");
    }

    void faults() throws Exception {
        setup(20);
        listeners.stop();
        String no=expect(grab(20,77001),0).get("appointmentNo").asText();
        until(()->count("SELECT COUNT(*) FROM t_outbox_event WHERE aggregate_id=? AND status=1",no)==1,"send while stopped");
        require(count("SELECT COUNT(*) FROM t_appointment_notice WHERE appointment_no=?",no)==0,"consumer not stopped");
        listeners.start();
        until(()->count("SELECT COUNT(*) FROM t_appointment_notice WHERE appointment_no=?",no)==1,"restart consumption");
        require(redis.opsForZSet().remove(RedisKeyConst.delayZSetKey(),no+"|20|77001")==1L,"missing reminder");
        db.update("UPDATE t_appointment SET confirm_deadline=NOW(3) WHERE appointment_no=?",no);
        until(()->count("SELECT COUNT(*) FROM t_appointment_notice WHERE appointment_no=? AND event_type='EXPIRED'",no)==1,"recover lost task");
        require(count("SELECT booked_slots FROM t_schedule WHERE id=20")==0,"inventory leak");
        require(expect(request("/appointments/"+no,77001).build(),0).get("status").asText().equals("EXPIRED"),"status");
        db.execute("CREATE TRIGGER fail_outbox BEFORE INSERT ON t_outbox_event FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test rollback'");
        try { expect(grab(20,77002),500); } finally { db.execute("DROP TRIGGER fail_outbox"); }
        require(count("SELECT booked_slots FROM t_schedule WHERE id=20")==0,"rollback stock");
        require(count("SELECT COUNT(*) FROM t_appointment WHERE user_id=77002")==0,"rollback order");
        until(()->count("SELECT COUNT(*) FROM t_outbox_event WHERE status<>1")==0,"pending events");
        require(count("SELECT COUNT(*) FROM t_appointment_notice")==117,"notice count");
        System.out.println("CHECK consumer_restart=ok lost_zset=ok outbox_rollback=ok");
    }
}
