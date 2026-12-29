package com.itzile.demo2.config.demo;

import com.itzile.demo2.agent.memory.RedisChatMemory;
import com.itzile.demo2.agent.tool.BookingTools;
import com.itzile.demo2.infra.security.LoginUser;
import com.itzile.demo2.infra.security.UserContext;
import com.itzile.demo2.knowledge.dto.RetrievedContext;
import com.itzile.demo2.knowledge.service.KnowledgeIngestService;
import com.itzile.demo2.knowledge.service.RagService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【演示专用】HTTP 入口。
 *
 * <p>★ 为什么必须单独建这个 Controller：
 * 项目里真正的 Agent 入口是"对话"，需要 ChatClient + 真实模型 Key。
 * 本地没有 Key 时，仍然需要一条**能点、能 curl、能截屏**的路径来演示
 * Tool 执行、AOP 鉴权、RAG 检索、缓存命中、会话记忆。
 *
 * <p>演示接口直接调用 BookingTools.makeAppointment，会真实占号。
 * 正式对话入口 /api/agent/chat 只注册查询工具，禁止自动占号。
 *
 * <p>⛔ 仅 {@code demo} profile 生效，生产不会暴露这些接口。
 */
@Slf4j
@RestController
@RequestMapping(value = "/api/demo", produces = MediaType.APPLICATION_JSON_VALUE)
@Profile("demo")
@RequiredArgsConstructor
public class DemoController {

    private final BookingTools bookingTools;
    private final DemoAdminTools demoAdminTools;
    private final RagService ragService;
    private final KnowledgeIngestService ingestService;
    private final RedisChatMemory chatMemory;
    private final MeterRegistry meterRegistry;

    // ==================================================================
    // 场景二：Agent Tool（等价于"模型已完成 tool_call"之后的执行）
    // ==================================================================

    /**
     * 直接执行预约工具。
     *
     * <p>不传 X-User-Id 时演示"未登录被拦截"；传了则走完整链路（查号 → 抢号）。
     */
    @PostMapping("/agent/appointment")
    public Map<String, Object> appointment(
            @RequestHeader(value = "X-User-Id", required = false) Long userId,
            @RequestHeader(value = "X-User-Role", required = false, defaultValue = "USER") String role,
            @RequestParam String dept,
            @RequestParam String doctor,
            @RequestParam String time) {

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("tool", "makeAppointment");
        resp.put("input", Map.of("deptName", dept, "doctorName", doctor, "time", time));

        // 模拟 JWT 过滤器把身份放进请求上下文（真实项目由拦截器完成）
        if (userId != null) {
            UserContext.set(new LoginUser(userId, role, "demo-session"));
        }
        try {
            String reply = bookingTools.makeAppointment(dept, doctor, time);
            resp.put("toolReply", reply);
        } finally {
            UserContext.clear();   // ★ ThreadLocal 必须清理，否则线程复用会串号
        }
        return resp;
    }

    /** 演示 AOP 角色校验：USER 调用管理员工具应被拒绝 */
    @PostMapping("/agent/admin-cancel")
    public Map<String, Object> adminCancel(
            @RequestHeader(value = "X-User-Id", required = false) Long userId,
            @RequestHeader(value = "X-User-Role", required = false, defaultValue = "USER") String role,
            @RequestParam String appointmentNo) {

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("tool", "adminCancelAppointment");
        resp.put("callerRole", role);
        if (userId != null) {
            UserContext.set(new LoginUser(userId, role, "demo-session"));
        }
        try {
            resp.put("toolReply", demoAdminTools.adminCancelAppointment(appointmentNo));
        } finally {
            UserContext.clear();
        }
        return resp;
    }

    // ==================================================================
    // 场景三：RAG 检索与多级缓存
    // ==================================================================

    /** 灌库：切块 + 向量化 + 入向量库 */
    @PostMapping(value = "/rag/ingest", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> ingest(@RequestBody IngestRequest req) {
        int chunks = ingestService.ingest(req.docCode(), req.title(), req.docType(), req.content());
        return Map.of("docCode", req.docCode(), "chunks", chunks);
    }

    /**
     * 检索。连续调用多次即可看到 L1 → L2 → L3 的迁移：
     * 第一次 miss（L3），第二次 L1 命中。
     */
    @GetMapping("/rag")
    public Map<String, Object> rag(@RequestParam String q) {
        RetrievedContext ctx = ragService.retrieve(q);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("query", ctx.query());
        resp.put("chunkCount", ctx.chunkCount());
        resp.put("docCodes", ctx.docCodes());
        resp.put("context", ctx.context());
        resp.put("promptPreview", ragService.buildPromptContext(ctx));
        resp.put("cache", counters());
        return resp;
    }

    /** 清空 L1，便于演示"L2 命中" */
    @PostMapping("/rag/clear-l1")
    public Map<String, Object> clearL1() {
        // 通过再灌一次同 query 无法清空 L1，这里用统计对比即可；真实运维可重启实例
        return Map.of("tip", "L1 无主动清除接口（真实实现应通过 Redis Pub/Sub 广播失效），此处仅作说明");
    }

    @GetMapping("/rag/cache-stats")
    public Map<String, Object> cacheStats() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("l1", ragService.cacheStats());
        resp.put("counters", counters());
        return resp;
    }

    @DeleteMapping("/rag/{docCode}")
    public Map<String, Object> deleteDoc(@PathVariable String docCode) {
        ingestService.deleteByDoc(docCode);
        return Map.of("deleted", docCode);
    }

    // ==================================================================
    // 场景四：多轮对话记忆（滑动窗口）
    // ==================================================================

    /** 追加一轮对话 */
    @PostMapping("/memory")
    public Map<String, Object> appendMemory(@RequestParam String cid,
                                            @RequestParam String user,
                                            @RequestParam String assistant) {
        chatMemory.add("demo:" + cid, List.of(new UserMessage(user), new AssistantMessage(assistant)));
        return Map.of("conversationId", cid, "size", chatMemory.get("demo:" + cid).size());
    }

    /** 查看当前窗口（最多 10 条 = 5 轮） */
    @GetMapping("/memory")
    public Map<String, Object> readMemory(@RequestParam String cid) {
        List<Message> messages = chatMemory.get("demo:" + cid);
        List<Map<String, String>> view = new ArrayList<>(messages.size());
        for (Message m : messages) {
            view.add(Map.of("role", m.getMessageType().name(), "text", m.getText()));
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("conversationId", cid);
        resp.put("count", messages.size());
        resp.put("maxMessages", RedisChatMemory.MAX_MESSAGES);
        resp.put("messages", view);
        return resp;
    }

    @DeleteMapping("/memory")
    public Map<String, Object> clearMemory(@RequestParam String cid) {
        chatMemory.clear("demo:" + cid);
        return Map.of("cleared", cid);
    }

    // ==================================================================

    private Map<String, Object> counters() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("l1Hit", counter("rag.cache.hit", "l1"));
        m.put("l2Hit", counter("rag.cache.hit", "l2"));
        m.put("l3Miss", counter("rag.cache.miss", "l3"));
        return m;
    }

    private double counter(String name, String level) {
        Counter c = meterRegistry.find(name).tag("level", level).counter();
        return c == null ? 0 : c.count();
    }

    /** 灌库请求体 */
    public record IngestRequest(String docCode, String title, String docType, String content) {
    }
}
