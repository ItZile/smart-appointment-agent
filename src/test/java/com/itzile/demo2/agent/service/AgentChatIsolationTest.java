package com.itzile.demo2.agent.service;

import com.itzile.demo2.agent.dto.ChatReply;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.itzile.demo2.agent.dto.ChatReply.Kind.CHAT;
import static com.itzile.demo2.agent.dto.ChatReply.Kind.UNAVAILABLE;
import static org.junit.jupiter.api.Assertions.*;

class AgentChatIsolationTest {
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AgentChatIsolation isolation = new AgentChatIsolation(meters, 4, 2000, 2, 30000);
    private final ChatReply ok = new ChatReply("cid", CHAT, "请补充科室", List.of(), null);

    private ChatReply run(AgentChatIsolation.Work task) throws Exception {
        return isolation.submit("cid", task).toCompletableFuture().get(4, TimeUnit.SECONDS);
    }

    private double count(String outcome) {
        return meters.get("agent.chat.requests").tag("outcome", outcome).counter().count();
    }

    @AfterEach
    void close() {
        isolation.close();
        meters.close();
    }

    @Test
    void exceptionAndBlankResponseOpenCircuitWithoutRetry() throws Exception {
        var calls = new AtomicInteger();
        AgentChatIsolation.Work task = turn -> turn.invoke(() -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("provider unavailable");
            return new AssistantMessage(" ");
        }, message -> fail("invalid model response reached interpretation"));
        for (int i = 0; i < 3; i++) {
            var result = run(task);
            assertEquals(UNAVAILABLE, result.kind());
            assertEquals("cid", result.conversationId());
            assertTrue(result.schedules().isEmpty());
            assertNull(result.offerId());
        }
        assertEquals(2, calls.get());
        assertEquals(2, count("model_error"));
        assertEquals(1, count("open"));
        assertEquals(ok, run(turn -> turn.success(ok)), "local reset does not require a model permit");
    }

    @Test
    void failuresOutsideModelCallDoNotTripBreaker() throws Exception {
        var calls = new AtomicInteger();
        assertEquals(UNAVAILABLE, run(turn -> { throw new IllegalStateException("snapshot"); }).kind());
        for (int i = 0; i < 2; i++) {
            var result = run(turn -> turn.invoke(() -> {
                calls.incrementAndGet();
                return new AssistantMessage("有效文本");
            }, message -> { throw new IllegalStateException("commit"); }));
            assertEquals(UNAVAILABLE, result.kind());
        }
        assertEquals(ok, run(turn -> turn.invoke(() -> new AssistantMessage("恢复"), message -> ok)));
        assertEquals(2, calls.get());
        assertEquals(3, count("processing_error"));
        assertEquals(1, count("success"));
    }

    @Test
    void disabledDoesNotAllocateWorkers() throws Exception {
        var result = isolation.disabled("same").toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals("same", result.conversationId());
        assertEquals(UNAVAILABLE, result.kind());
        assertEquals(1, count("disabled"));
        assertEquals(0, meters.get("agent.model.active").gauge().value());
    }

    @Test
    void rejectUnboundedOrInvalidLimits() {
        assertThrows(IllegalArgumentException.class, () -> new AgentChatIsolation(meters, 0, 100, 2, 100));
        assertThrows(IllegalArgumentException.class, () -> new AgentChatIsolation(meters, 2, 0, 2, 100));
        assertThrows(IllegalArgumentException.class, () -> new AgentChatIsolation(meters, 2, 100, -1, 100));
        assertThrows(IllegalArgumentException.class, () -> new AgentChatIsolation(meters, 2, 100, 2, 0));
    }
}
