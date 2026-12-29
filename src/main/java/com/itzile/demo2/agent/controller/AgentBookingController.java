package com.itzile.demo2.agent.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.itzile.demo2.agent.memory.RedisChatMemory.Selection;
import com.itzile.demo2.agent.service.AgentBookingService;
import com.itzile.demo2.booking.dto.GrabResult;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.R;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.infra.ratelimit.RateLimiter;
import com.itzile.demo2.infra.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/agent/booking")
@ConditionalOnProperty(name="demo2.agent.enabled", havingValue="true")
@RequiredArgsConstructor
public class AgentBookingController {
    private final AgentBookingService booking;

    @PostMapping("/select")
    @RateLimiter(name="agentSelect", limit=12, windowMs=60000)
    public R<Selection> select(@RequestBody JsonNode body) throws JsonProcessingException {
        Long uid = currentUser();
        var sid = body.path("scheduleId");
        if (!sid.isIntegralNumber() || !sid.canConvertToLong() || sid.longValue() <= 0) throw badRequest();
        return R.ok(booking.select(uid, conversation(body), identifier(body,"offerId"), sid.longValue()));
    }

    @PostMapping("/confirm")
    @RateLimiter(name="bookingGrab", limit=1, windowMs=1000)
    public R<GrabResult> confirm(@RequestBody JsonNode body) throws JsonProcessingException {
        Long uid = currentUser();
        if (!Boolean.TRUE.equals(body.path("confirmed").booleanValue())) throw badRequest();
        return R.ok(booking.confirm(uid, conversation(body), identifier(body,"token")));
    }

    private String conversation(JsonNode body) {
        var cid = body.path("conversationId").textValue();
        if (!body.isObject() || body.size() != 3 || cid == null || !cid.matches("[a-zA-Z0-9_-]{1,64}"))
            throw badRequest();
        return cid;
    }

    private String identifier(JsonNode body, String field) {
        var value = body.path(field).textValue();
        if (value == null || !value.matches("[0-9a-f-]{36}")) throw badRequest();
        return value;
    }

    private Long currentUser() {
        var user = UserContext.get();
        if (user == null || user.userId() == null) throw new BizException(ResultCode.UNAUTHORIZED);
        return user.userId();
    }

    private BizException badRequest() {
        return new BizException(ResultCode.PARAM_ERROR);
    }
}
