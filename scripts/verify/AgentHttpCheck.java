import com.fasterxml.jackson.databind.*;
import com.itzile.demo2.Demo2Application;
import com.itzile.demo2.infra.security.JwtTokenProvider;
import com.itzile.demo2.common.constant.RedisKeyConst;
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
import java.util.concurrent.CopyOnWriteArrayList;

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
        HttpServer mock=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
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
        mock.start();
        try(var ctx=(ServletWebServerApplicationContext)SpringApplication.run(Demo2Application.class,
                "--spring.profiles.active=demo","--server.address=127.0.0.1","--server.port=0",
                "--spring.datasource.url=jdbc:mysql://127.0.0.1:"+Integer.parseInt(env("DEMO2_TEST_PORT"))
                    +"/demo2_agent_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai",
                "--spring.datasource.username=root","--spring.datasource.password="+env("DEMO2_TEST_PASSWORD"),
                "--spring.data.redis.host=127.0.0.1","--spring.data.redis.port="+Integer.parseInt(env("DEMO2_TEST_REDIS_PORT")),
                "--spring.data.redis.password="+env("DEMO2_TEST_REDIS_PASSWORD"),
                "--demo2.jwt.secret="+UUID.randomUUID()+UUID.randomUUID(),
                "--demo2.security.trust-header-identity=false","--demo2.jwt.dev-token-enabled=false",
                "--spring.kafka.admin.auto-create=false","--demo2.agent.enabled="+enabled,
                "--spring.ai.openai.base-url=http://127.0.0.1:"+mock.getAddress().getPort()+"/v1",
                "--spring.ai.openai.api-key=local-test","--spring.ai.openai.chat.options.model=test-model",
                "--logging.level.root=WARN","--logging.level.com.itzile.demo2=WARN")) {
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
                    db.update("UPDATE t_schedule SET booked_slots=20 WHERE id=1");
                    post(uid,path+"confirm",accept,1001);
                    db.update("UPDATE t_schedule SET booked_slots=0 WHERE id=1");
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
        } finally {mock.stop(0);}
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
