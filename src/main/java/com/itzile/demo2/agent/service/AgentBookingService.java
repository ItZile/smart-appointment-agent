package com.itzile.demo2.agent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.itzile.demo2.agent.memory.RedisChatMemory;
import com.itzile.demo2.agent.memory.RedisChatMemory.Offer;
import com.itzile.demo2.agent.memory.RedisChatMemory.Selection;
import com.itzile.demo2.booking.dto.GrabResult;
import com.itzile.demo2.booking.service.BookingService;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.ResultCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** 仅由登录用户的交互接口调用，不注册为模型工具。 */
@Service
@RequiredArgsConstructor
public class AgentBookingService {
    private final RedisChatMemory memory;
    private final ObjectMapper json;
    private final BookingService bookings;

    public Selection select(Long uid, String cid, String offerId, long sid) throws JsonProcessingException {
        String scope = "agent:" + uid + ":" + cid;
        String raw = memory.latest(scope);
        if (raw == null) throw invalid();
        var head = json.readTree(raw);
        if (!head.hasNonNull("offer")) throw invalid();
        var offer = json.treeToValue(head.get("offer"), Offer.class);
        if (!offerId.equals(offer.id()) || offer.expiresAt() <= System.currentTimeMillis()) throw invalid();
        if (head.hasNonNull("selection")) {
            var prior = json.treeToValue(head.get("selection"), Selection.class);
            if (prior.schedule().getScheduleId() != sid) throw invalid();
            return prior;
        }
        var row = offer.rows().stream().filter(s -> s.getScheduleId() == sid).findFirst()
                .orElseThrow(AgentBookingService::invalid);
        var selected = new Selection(row, UUID.randomUUID().toString(),
                "agent:" + UUID.randomUUID(), offer.expiresAt());
        if (!memory.select(scope, raw, selected)) throw invalid();
        return selected;
    }

    public GrabResult confirm(Long uid, String cid, String token) throws JsonProcessingException {
        String raw = memory.latest("agent:" + uid + ":" + cid);
        if (raw == null) throw invalid();
        var node = json.readTree(raw).get("selection");
        if (node == null) throw invalid();
        var selected = json.treeToValue(node, Selection.class);
        if (!token.equals(selected.token()) || selected.expiresAt() <= System.currentTimeMillis()) throw invalid();
        // 同一选择的重试共用请求键，已提交订单按当前状态重放。
        return bookings.grabSelected(uid, selected.schedule(), selected.requestKey());
    }

    private static BizException invalid() {
        return new BizException(ResultCode.SELECTION_INVALID);
    }
}
