package com.itzile.demo2.agent.dto;

import com.itzile.demo2.booking.dto.ScheduleCandidate;
import java.util.List;

public record ChatReply(String conversationId, Kind kind, String answer, List<ScheduleCandidate> schedules,
                        VisitDraft draft, String offerId) {
    public ChatReply(String cid, Kind kind, String answer, List<ScheduleCandidate> rows, VisitDraft draft) {
        this(cid, kind, answer, rows, draft,
                kind == Kind.SCHEDULES && !rows.isEmpty() && draft.intent() == VisitDraft.Intent.BOOK
                        ? java.util.UUID.randomUUID().toString() : null);
    }
    @com.fasterxml.jackson.annotation.JsonProperty
    public VisitDraft.Step step() { return draft == null ? null : draft.step(); }
    public enum Kind { CHAT, SCHEDULES, CLARIFY, UNAVAILABLE }
}
