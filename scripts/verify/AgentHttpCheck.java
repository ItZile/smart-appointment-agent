import com.fasterxml.jackson.databind.*;
import com.itzile.demo2.Demo2Application;
import com.itzile.demo2.infra.security.JwtTokenProvider;
import com.itzile.demo2.common.constant.RedisKeyConst;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.sun.net.httpserver.HttpServer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** 仅模型 HTTP 服务为本地替身，应用、鉴权、Spring AI、Redis、MySQL 均走真实实现。 */
public class AgentHttpCheck {
    static final ObjectMapper json=new ObjectMapper();
    static final List<JsonNode> calls=new CopyOnWriteArrayList<>();
    static final HttpClient http=HttpClient.newHttpClient();
    static String base;
    static JwtTokenProvider jwt;

    static void check(boolean ok,String message) {
        if(!ok) throw new AssertionError(message);
    }
    static String env(String key) {return Objects.requireNonNull(System.getenv(key),key);}
    public static void main(String[] args) throws Exception {
        boolean enabled=args.length==0 || !args[0].equals("disabled");
        var isolation=args.length>0 && args[0].equals("isolation") ? new Isolation() : null;
        String database=isolation==null ? "demo2_agent_test" : "demo2_isolation_test";
        HttpServer mock=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        if(isolation!=null) mock.setExecutor(isolation.providers);
        mock.createContext("/v1/chat/completions",exchange->{
            try(exchange) {
                if(!"Bearer local-test".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401,-1);
                    return;
                }
                var body=json.readTree(exchange.getRequestBody());
                calls.add(body);
                var messages=body.get("messages");
                var prompt=messages.get(messages.size()-1).path("content").asText();
                if(isolation!=null) isolation.awaitRelease(prompt);
                if(prompt.equals("offline")) {
                    exchange.sendResponseHeaders(503,-1);
                    return;
                }
                var message=json.createObjectNode().put("role","assistant");
                var input=json.createObjectNode();
                switch(prompt) {
                    case "想查内科张三医生的号" -> input.put("intent","QUERY").put("deptName","内科").put("doctorName","张三");
                    case "挂内科张三明天上午" -> input.put("intent","BOOK").put("deptName","内科").put("doctorName","张三").put("time","明天上午");
                    case "我想挂号" -> input.put("intent","BOOK");
                    case "内科","外科" -> input.put("deptName",prompt);
                    case "张三" -> input.put("doctorName",prompt);
                    case "明天上午","后天上午","昨天" -> input.put("time",prompt);
                    case "extra" -> input.put("userId",42).put("intent","BOOK");
                    case "unknown" -> input.put("intent","BOOK");
                    case "missing" -> input.put("doctorName","李四");
                    default -> {}
                }
                boolean tool=!input.isEmpty();
                if(tool) {
                    message.putArray("tool_calls").addObject().put("id","t1").put("type","function")
                        .putObject("function").put("name",prompt.equals("unknown")?"makeAppointment":"querySchedule")
                        .put("arguments",input.toString());
                } else message.put("content","您想哪天就诊？");
                var response=Map.of("id","chatcmpl-test","object","chat.completion","created",1730000000L,
                    "model","test-model","choices",List.of(Map.of("index",0,"message",message,
                    "finish_reason",tool?"tool_calls":"stop")));
                byte[] bytes=json.writeValueAsBytes(response);
                exchange.getResponseHeaders().add("Content-Type","application/json");
                exchange.sendResponseHeaders(200,bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        var options=new ArrayList<>(List.of(
                "--spring.profiles.active=demo","--server.address=127.0.0.1","--server.port=0",
                "--spring.datasource.url=jdbc:mysql://127.0.0.1:"+Integer.parseInt(env("DEMO2_TEST_PORT"))
                    +"/"+database+"?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai",
                "--spring.datasource.username=root","--spring.datasource.password="+env("DEMO2_TEST_PASSWORD"),
                "--spring.data.redis.host=127.0.0.1","--spring.data.redis.port="+Integer.parseInt(env("DEMO2_TEST_REDIS_PORT")),
                "--spring.data.redis.password="+env("DEMO2_TEST_REDIS_PASSWORD"),
                "--demo2.jwt.secret="+UUID.randomUUID()+UUID.randomUUID(),
                "--demo2.security.trust-header-identity=false","--demo2.jwt.dev-token-enabled=false",
                "--spring.kafka.admin.auto-create=false","--demo2.agent.enabled="+enabled,
                "--spring.ai.openai.base-url=http://127.0.0.1:"+mock.getAddress().getPort()+"/v1",
                "--spring.ai.openai.api-key=local-test","--spring.ai.openai.chat.options.model=test-model",
                "--logging.level.root=WARN","--logging.level.com.itzile.demo2=WARN"));
        if(isolation!=null) options.addAll(List.of(
                "--spring.data.redis.database=4",
                "--server.tomcat.threads.max=2","--server.tomcat.threads.min-spare=2",
                "--demo2.agent.max-concurrent=2","--demo2.agent.model-timeout-ms=3000",
                "--demo2.agent.read-timeout-ms=10000","--demo2.agent.breaker-window=2",
                "--demo2.agent.open-wait-ms="+Isolation.OPEN_WAIT_MS));
        mock.start();
        try(var ctx=(ServletWebServerApplicationContext)SpringApplication.run(Demo2Application.class,options.toArray(String[]::new))) {
            base="http://127.0.0.1:"+ctx.getWebServer().getPort();
            jwt=ctx.getBean(JwtTokenProvider.class);
            if(!enabled) {
                reply(9,"offline",null,"UNAVAILABLE");
                check(calls.isEmpty(),"disabled Agent must not contact the model");
                System.out.println("CHECK disabled model requests=0 PASS");
                return;
            }
            var db=ctx.getBean(JdbcTemplate.class);
            check(db.queryForObject("SELECT COUNT(*) FROM t_schedule",Integer.class)==0,"requires fresh test database");
            db.update("""
                INSERT INTO t_schedule(id,doctor_id,department_id,work_date,time_period,slot_start,slot_end,total_slots)
                VALUES(1,1,1,CURDATE()+INTERVAL 1 DAY,1,CURDATE()+INTERVAL 33 HOUR,CURDATE()+INTERVAL 34 HOUR,20)
                """);
            check(chat(0,"test",null).path("code").asInt()==401,"login");
            check(chat(1,"  ",null).path("code").asInt()==400,"validation");
            check(calls.isEmpty(),"unexpected model call");
            if(isolation!=null) {
                isolation.verify(db,ctx.getBean(StringRedisTemplate.class),ctx.getBean(MeterRegistry.class));
                return;
            }
            var first=reply(1,"想查内科张三医生的号",null,"CLARIFY");
            String cid=first.path("conversationId").asText();
            check(!cid.isBlank(),"conversation id");
            var second=reply(1,"明天上午",cid,"SCHEDULES");
            check(second.path("schedules").size()==1 && second.at("/schedules/0/remain").asInt()==20,"database result");
            check(calls.size()==2 && calls.get(1).path("messages").size()==4,"history");
            check(calls.get(1).at("/messages/1/content").asText().equals("想查内科张三医生的号"),"order of history");
            check(calls.get(1).at("/messages/2/role").asText().equals("assistant"),"assistant history");
            check(calls.get(1).path("tools").size()==1 && calls.get(1).at("/tools/0/function/name").asText().equals("querySchedule"),"tool boundary");
            reply(2,"other",cid,"CHAT");
            check(calls.get(2).path("messages").size()==2,"owner isolation");
            var demo=http.send(HttpRequest.newBuilder(URI.create(base+"/api/demo/memory?cid=agent:1:"+cid)).build(),
                    HttpResponse.BodyHandlers.ofString());
            check(json.readTree(demo.body()).path("count").asInt(-1)==0,"demo memory isolation");
            for(String prompt:List.of("unknown","extra","missing")) reply(1,prompt,cid,"CLARIFY");
            check(reply(1,"后天上午",cid,"SCHEDULES").path("schedules").isEmpty(),"empty schedule");
            reply(1,"offline",cid,"UNAVAILABLE");
            reply(1,"back",cid,"CHAT");
            var last=calls.get(calls.size()-1).path("messages");
            check(last.size()==12 && !last.toString().contains("offline"),"memory window and fallback");
            check(calls.size()==9,"one call per turn");
            var redis=ctx.getBean(StringRedisTemplate.class);
            String memoryKey=RedisKeyConst.chatMemoryKey("agent:1:"+cid);
            long ttl=redis.getExpire(memoryKey);
            check(ttl>7100 && ttl<=7200 && redis.opsForList().size(memoryKey)==10,"memory TTL/size");
            String flow="booking-flow";
            check(reply(3,"我想挂号",flow,"CLARIFY").path("step").asText().equals("NEED_DEPARTMENT"),"department");
            check(reply(3,"内科",flow,"CLARIFY").path("step").asText().equals("NEED_DOCTOR"),"doctor");
            check(reply(3,"张三",flow,"CLARIFY").path("step").asText().equals("NEED_DATE"),"date");
            check(reply(4,"明天上午",flow,"CLARIFY").path("step").asText().equals("NEED_DEPARTMENT"),"draft isolation");
            for(int i=0;i<5;i++) reply(3,"back",flow,"CHAT");
            var ready=reply(3,"明天上午",flow,"SCHEDULES");
            check(ready.at("/draft/intent").asText().equals("BOOK") && ready.at("/schedules/0/remain").asInt()==20,"long flow");
            check(reply(3,"昨天",flow,"CLARIFY").path("step").asText().equals("NEED_DATE"),"invalid date");
            check(reply(3,"外科",flow,"CLARIFY").path("step").asText().equals("NEED_DOCTOR"),"department change");
            reply(3,"重新开始",flow,"CHAT");
            check(reply(4,"内科",flow,"CLARIFY").path("step").asText().equals("NEED_DOCTOR"),"out of order");
            var memory=ctx.getBean(com.itzile.demo2.agent.memory.RedisChatMemory.class);
            var snapshot=memory.snapshot("agent:3:"+flow);
            check(snapshot.messages().isEmpty() && snapshot.draft().deptName()==null,"reset");
            var testReply=new com.itzile.demo2.agent.dto.ChatReply(flow,
                    com.itzile.demo2.agent.dto.ChatReply.Kind.CHAT,"a",List.of(),snapshot.draft());
            check(memory.commit("agent:3:"+flow,snapshot,"u",testReply),"first commit");
            check(!memory.commit("agent:3:"+flow,snapshot,"u",testReply),"stale commit");
            System.out.println("CHECK intent=BOOK partial out-of-order isolation beyond-window invalid-date correction reset stale-commit PASS");
            check(db.queryForObject("SELECT booked_slots FROM t_schedule WHERE id=1",Integer.class)==0,"unexpected booking");
            check(db.queryForObject("SELECT COUNT(*) FROM t_appointment",Integer.class)==0,"unexpected order");
            System.out.println("CHECK auth validation chat history isolation tools schedule=20 empty malformed unknown fallback window=5 orders=0 PASS");
            check(!second.hasNonNull("offerId"),"query must not offer booking");
            staleSelections(db);
            String path="/api/agent/booking/";
            String session="select-test";
            var offers=reply(10,"挂内科张三明天上午",session,"SCHEDULES");
            String offer=offers.path("offerId").asText();
            var choice=json.createObjectNode().put("conversationId",session).put("offerId",offer).put("scheduleId",1);
            post(0,path+"select",choice,401);
            post(11,path+"select",choice,1007);
            post(10,path+"select",choice.deepCopy().put("scheduleId",2),1007);
            var selected=post(10,path+"select",choice,0);
            check(selected.at("/schedule/price").asDouble(-1)==0 && selected.at("/schedule/doctorName").asText().equals("张三"),"preview");
            var again=post(10,path+"select",choice,0);
            for(String field:List.of("token","requestKey","expiresAt"))
                check(again.path(field).equals(selected.path(field)),"repeat selection "+field);
            check(again.at("/schedule/scheduleId").asLong()==1 && again.at("/schedule/price").asDouble(-1)==0,"repeat schedule");
            check(again.equals(selected),"repeat preview payload");
            var accept=json.createObjectNode().put("conversationId",session).put("confirmed",true)
                    .put("token",selected.path("token").asText());
            post(11,path+"confirm",accept,1007);
            post(12,path+"confirm",accept.deepCopy().put("userId",10),400);
            post(13,path+"confirm",accept.deepCopy().put("confirmed","true"),400);
            post(10,path+"confirm",accept.deepCopy().put("token",UUID.randomUUID().toString()),1007);
            reply(10,"重新开始",session,"CHAT");
            Thread.sleep(1100);
            post(10,path+"confirm",accept,1007);
            check(db.queryForObject("SELECT COUNT(*) FROM t_appointment",Integer.class)==0,"preview wrote order");
            for(int uid=14;uid<=17;uid++) {
                choice.put("offerId",reply(uid,"挂内科张三明天上午",session,"SCHEDULES").path("offerId").asText());
                var preview=post(uid,path+"select",choice,0);
                accept.put("token",preview.path("token").asText());
                if(uid==14) {
                    db.update("UPDATE t_schedule SET price=15 WHERE id=1");
                    post(uid,path+"confirm",accept,1007);
                } else if(uid==15) {
                    var day=db.queryForObject("SELECT work_date FROM t_schedule WHERE id=1",String.class);
                    String version=clinicDoctor(day).path("previewVersion").asText("");
                    var web=json.createObjectNode().put("scheduleId",1).put("previewVersion",version);
                    db.update("UPDATE t_schedule SET booked_slots=20 WHERE id=1");
                    try {
                        var full=clinicDoctor(day);
                        check(full.path("remain").asInt(-1)==0 && version.equals(full.path("previewVersion").asText()),
                                "remaining stock changed preview version");
                        post(uid,path+"confirm",accept,1001);
                        post(301,"/api/booking/grab",web,1001);
                        // 已满后再调价，提前过滤也不能掩盖用户核对过的条件变更。
                        db.update("UPDATE t_schedule SET price=16 WHERE id=1");
                        post(302,"/api/booking/grab",web,1007);
                        check(db.queryForObject("SELECT booked_slots FROM t_schedule WHERE id=1",Integer.class)==20,
                                "rejecting stale preview changed full stock");
                    } finally {
                        db.update("UPDATE t_schedule SET booked_slots=0,price=15 WHERE id=1");
                    }
                    System.out.println("CHECK full preview retained=1001 changed=1007 PASS");
                } else if(uid==16) {
                    String key=RedisKeyConst.chatMemoryKey("agent:16:"+session);
                    var head=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(redis.opsForList().index(key,0));
                    ((com.fasterxml.jackson.databind.node.ObjectNode)head.get("selection")).put("expiresAt",0);
                    redis.opsForList().set(key,0,head.toString());
                    post(uid,path+"confirm",accept,1007);
                } else {
                    check(db.queryForObject("SELECT COUNT(*) FROM t_appointment",Integer.class)==0,"rejected order");
                    var held=post(uid,path+"confirm",accept,0);
                    String no=held.path("appointmentNo").asText();
                    check(held.path("status").asText().equals("PENDING") && !no.isBlank(),"pending "+held);
                    String key=preview.path("requestKey").asText();
                    var query=HttpRequest.newBuilder(URI.create(base+"/api/booking/grab/result"))
                        .header("Authorization","Bearer "+jwt.issue((long)uid,"USER"))
                        .header("Idempotency-Key",key).GET().build();
                    var found=json.readTree(http.send(query,HttpResponse.BodyHandlers.ofString()).body());
                    check(no.equals(found.at("/data/appointmentNo").asText()),"recover by selection key");
                    Thread.sleep(1100);
                    var manual=HttpRequest.newBuilder(URI.create(base+"/api/booking/grab"))
                        .header("Authorization","Bearer "+jwt.issue((long)uid,"USER"))
                        .header("Idempotency-Key",key).header("Content-Type","application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"scheduleId\":1}")).build();
                    var rejected=json.readTree(http.send(manual,HttpResponse.BodyHandlers.ofString()).body());
                    check(rejected.path("code").asInt()==400,"manual grab reused agent key");
                    System.out.println("CHECK lookup=ok manual-key-reuse=400 PASS");
                    Thread.sleep(1100);
                    // 已占号的同一凭证重试必须优先返回原订单，即使此后已调价。
                    db.update("UPDATE t_schedule SET price=30 WHERE id=1");
                    var replay=post(uid,path+"confirm",accept,0);
                    check(replay.path("replayed").asBoolean() && replay.path("appointmentNo").asText().equals(no),"retry");
                    check(db.queryForObject("SELECT COUNT(*) FROM t_appointment WHERE user_id=17 AND source=3 AND idempotency_key=?",
                        Integer.class,preview.path("requestKey").asText())==1,"source/key");
                    check(db.queryForObject("SELECT booked_slots FROM t_schedule WHERE id=1",Integer.class)==1,"one hold");
                    var done=post(uid,"/api/booking/appointments/"+no+"/confirm",json.createObjectNode(),0);
                    check(done.path("status").asText().equals("CONFIRMED"),"final confirmation");
                }
            }
            System.out.println("CHECK select ownership tamper reset price-change sold-out expiry replay source=3 orders=1 booked=1 PENDING->CONFIRMED PASS");
        } finally {
            mock.stop(0);
            if(isolation!=null) isolation.providers.shutdownNow();
        }
    }

    /** isolation 模式使用独立空库。模型和 Tomcat 的并发上限都设为 2，替身保留第三个线程以检测额外调用。 */
    static final class Isolation {
        static final int OPEN_WAIT_MS=2000;
        final ExecutorService providers=Executors.newFixedThreadPool(3);
        final CountDownLatch blocked=new CountDownLatch(2), release=new CountDownLatch(1);
        final CountDownLatch probing=new CountDownLatch(1), recover=new CountDownLatch(1);

        void awaitRelease(String prompt) throws java.io.IOException {
            boolean slow=prompt.equals("slow");
            if(!slow && !prompt.equals("probe")) return;
            (slow?blocked:probing).countDown();
            try {
                if(!(slow?release:recover).await(15,TimeUnit.SECONDS)) throw new java.io.IOException("mock gate timeout");
            } catch(InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException(ex);
            }
        }

        void unavailable(int user,String message,String cid) throws Exception {
            var fallback=reply(user,message,cid,"UNAVAILABLE");
            check(cid.equals(fallback.path("conversationId").asText()) && !fallback.hasNonNull("offerId")
                    && fallback.path("schedules").isEmpty(),"fallback lost conversation or offered an appointment");
        }

        double count(MeterRegistry meters,String outcome) {
            return meters.get("agent.chat.requests").tag("outcome",outcome).counter().count();
        }

        void verify(JdbcTemplate db,StringRedisTemplate redis,MeterRegistry meters) throws Exception {
            String date=db.queryForObject("SELECT work_date FROM t_schedule WHERE id=1",String.class);
            String version=clinicDoctor(date).path("previewVersion").asText("");
            check(!version.isBlank(),"missing manual preview");
            var clients=Executors.newFixedThreadPool(2);
            try {
                var a=clients.submit(()->{unavailable(51,"slow","slow-a"); return null;});
                var b=clients.submit(()->{unavailable(52,"slow","slow-b"); return null;});
                check(blocked.await(8,TimeUnit.SECONDS),"two simultaneous upstream calls required");
                long start=System.nanoTime();
                unavailable(53,"excess","busy");
                long rejectMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
                check(rejectMs<1500 && count(meters,"busy")==1 && calls.size()==2,"slow or forwarded overload: "+rejectMs);

                // 两次慢调用都未返回时，手动预约仍能完成事务。只断言事件顺序，不使用机器相关的抢号延迟阈值。
                var held=post(54,"/api/booking/grab",json.createObjectNode()
                        .put("scheduleId",1).put("previewVersion",version),0);
                check("PENDING".equals(held.path("status").asText()) && !a.isDone() && !b.isDone(),
                        "manual hold blocked behind model calls");
                var cancelled=post(54,"/api/booking/appointments/"+held.path("appointmentNo").asText()+"/cancel",
                        json.createObjectNode(),0);
                check("CANCELLED".equals(cancelled.path("status").asText()) &&
                        db.queryForObject("SELECT booked_slots FROM t_schedule WHERE id=1",Integer.class)==0,
                        "manual cancellation failed to restore stock");

                a.get(6,TimeUnit.SECONDS);
                b.get(6,TimeUnit.SECONDS);
                var active=meters.get("agent.model.active").gauge();
                check(count(meters,"timeout")==2 && active.value()==2,"timeouts must not free blocked workers");
                release.countDown();
                long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while(active.value()!=0 && System.nanoTime()<end) Thread.sleep(10);
                check(active.value()==0,"upstream workers still busy after releasing the mock");
                unavailable(55,"skip","open");
                check(count(meters,"open")==1 && calls.size()==2,"open circuit contacted model");
                for(String scope:List.of("agent:51:slow-a","agent:52:slow-b","agent:53:busy","agent:55:open"))
                    check(!redis.hasKey(RedisKeyConst.chatMemoryKey(scope)),"fallback changed history for "+scope);
                System.out.println("CHECK model active=2 busy=1 rejectMs="+rejectMs+
                        " manual=PENDING->CANCELLED timeout=2 late_commits=0 open=1 PASS");

                Thread.sleep(OPEN_WAIT_MS+100);
                var probe=clients.submit(()->reply(51,"probe","slow-a","CHAT"));
                check(probing.await(5,TimeUnit.SECONDS),"missing half-open probe");
                unavailable(56,"skip","half-open");
                check(count(meters,"open")==2 && calls.size()==3 && calls.get(2).path("messages").size()==2,
                        "half-open permitted multiple probes or retained a timed-out turn");
                recover.countDown();
                probe.get(5,TimeUnit.SECONDS);
                reply(51,"back","slow-a","CHAT");
                check(count(meters,"success")==2 && calls.size()==4 && calls.get(3).path("messages").size()==4,
                        "probe failed to restore dialogue");
                System.out.println("CHECK model half_open_probes=1 recovered=2 upstream_calls=4 PASS");
            } finally {
                release.countDown();
                recover.countDown();
                clients.shutdownNow();
            }
        }
    }

    /** 同一个排期先从两个入口预览，再改动库内条件。每种请求用不同用户，避免命中一秒限流。 */
    static void staleSelections(JdbcTemplate db) throws Exception {
        enum Listing { AVAILABLE, NO_SLOT, HIDDEN }
        // 仍有号时旧接口不带预览，没有可比快照，不在该场景下建单。
        record Change(String label,String apply,String undo,Listing listing,int legacyCode) {}
        var changes=List.of(
            new Change("price","UPDATE t_schedule SET price=15","UPDATE t_schedule SET price=0",Listing.AVAILABLE,0),
            new Change("name","UPDATE t_doctor SET doctor_name='张医生'","UPDATE t_doctor SET doctor_name='张三'",Listing.AVAILABLE,0),
            new Change("time","UPDATE t_schedule SET slot_start=slot_start+INTERVAL 1 SECOND",
                    "UPDATE t_schedule SET slot_start=slot_start-INTERVAL 1 SECOND",Listing.AVAILABLE,0),
            new Change("doctor paused","UPDATE t_doctor SET consult_status=2","UPDATE t_doctor SET consult_status=1",Listing.HIDDEN,1007),
            new Change("doctor deleted","UPDATE t_doctor SET deleted_at=NOW(3)",
                    "UPDATE t_doctor SET deleted_at='1970-01-01 00:00:00.000'",Listing.HIDDEN,1007),
            new Change("doctor transferred","UPDATE t_doctor SET department_id=2","UPDATE t_doctor SET department_id=1",Listing.NO_SLOT,1007),
            new Change("department disabled","UPDATE t_department SET status=0","UPDATE t_department SET status=1",Listing.HIDDEN,1007),
            new Change("slot disabled","UPDATE t_schedule SET status=2","UPDATE t_schedule SET status=1",Listing.NO_SLOT,1001)
        );
        String date=db.queryForObject("SELECT work_date FROM t_schedule WHERE id=1",String.class);
        String prompt="挂内科张三明天上午";
        post(20,"/api/booking/grab",json.createObjectNode().put("scheduleId",1).put("previewVersion","invalid"),400);
        int uid=20;
        for(var change:changes) {
            uid++;
            String cid="change-"+uid;
            var row=clinicDoctor(date);
            String version=row.path("previewVersion").asText("");
            check(row.path("scheduleId").asLong()==1 && !version.isBlank(),"missing initial preview "+change.label());
            var offers=reply(uid,prompt,cid,"SCHEDULES");
            var selection=post(uid,"/api/agent/booking/select",json.createObjectNode()
                    .put("conversationId",cid).put("offerId",offers.path("offerId").asText()).put("scheduleId",1),0);
            var confirm=json.createObjectNode().put("conversationId",cid).put("confirmed",true)
                    .put("token",selection.get("token").asText());
            check(db.update(change.apply()+" WHERE id=1")==1,"fixture "+change.label());
            try {
                var updated=clinicDoctor(date);
                if(change.listing()!=Listing.AVAILABLE) {
                    check(updated.isMissingNode()==(change.listing()==Listing.HIDDEN)
                            && !updated.hasNonNull("scheduleId") && !updated.hasNonNull("previewVersion"),
                            "unexpected clinic entry "+change.label()+" "+updated);
                    // 新会话查号，避免改写原会话的确认凭证。
                    var fresh=reply(uid,prompt,cid+"-fresh","SCHEDULES");
                    check(fresh.path("schedules").isArray() && fresh.path("schedules").isEmpty() && !fresh.hasNonNull("offerId"),
                            "agent still offers "+change.label());
                    post(uid+100,"/api/booking/grab",json.createObjectNode().put("scheduleId",1),change.legacyCode());
                } else {
                    String current=updated.path("previewVersion").asText("");
                    check(updated.path("scheduleId").asLong()==1 && !current.isBlank() && !current.equals(version),
                            "preview did not change "+change.label());
                }
                post(uid+200,"/api/booking/grab",json.createObjectNode()
                        .put("scheduleId",1).put("previewVersion",version),1007);
                post(uid,"/api/agent/booking/confirm",confirm,1007);
                check(db.queryForObject("SELECT booked_slots FROM t_schedule WHERE id=1",Integer.class)==0
                        && db.queryForObject("SELECT COUNT(*) FROM t_appointment",Integer.class)==0
                        && db.queryForObject("SELECT COUNT(*) FROM t_outbox_event",Integer.class)==0,
                        "rejected selection changed stock, orders or events: "+change.label());
            } finally {
                db.update(change.undo()+" WHERE id=1");
            }
        }
        System.out.println("CHECK clinic+agent stale previews="+changes.size()+" booked=0 orders=0 events=0 PASS");
    }

    static JsonNode clinicDoctor(String date) throws Exception {
        var req=HttpRequest.newBuilder(URI.create(base+"/api/clinic/doctors?date="+date))
                .timeout(Duration.ofSeconds(10)).GET().build();
        var response=json.readTree(http.send(req,HttpResponse.BodyHandlers.ofString()).body());
        check(response.path("code").asInt(-1)==0 && response.path("data").isArray(),"clinic directory");
        for(var row:response.get("data"))
            if(row.path("doctorId").asLong()==1) return row;
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    static JsonNode reply(int user,String msg,String cid,String kind) throws Exception {
        var result=chat(user,msg,cid);
        check(result.path("code").asInt(-1)==0 && result.at("/data/kind").asText().equals(kind),
                "expected "+kind+" got "+result);
        return result.get("data");
    }
    static JsonNode chat(int user,String msg,String cid) throws Exception {
        var body=json.createObjectNode().put("message",msg);
        if(cid!=null) body.put("conversationId",cid);
        return request(user,"/api/agent/chat",body);
    }
    static JsonNode post(int user,String path,JsonNode body,int code) throws Exception {
        var result=request(user,path,body);
        check(result.path("code").asInt(-1)==code,path+" expected "+code+" got "+result);
        return result.path("data");
    }
    static JsonNode request(int user,String path,JsonNode body) throws Exception {
        var req=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(20))
            .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if(user>0) req.header("Authorization","Bearer "+jwt.issue((long)user,"USER"));
        return json.readTree(http.send(req.build(),HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body());
    }
}
