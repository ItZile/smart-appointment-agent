package com.itzile.demo2.agent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.itzile.demo2.agent.dto.ChatReply;
import com.itzile.demo2.agent.dto.ChatRequest;
import com.itzile.demo2.agent.memory.RedisChatMemory;
import com.itzile.demo2.agent.tool.ScheduleLookup;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import com.itzile.demo2.agent.dto.VisitDraft;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

import static com.itzile.demo2.agent.dto.ChatReply.Kind.*;

@Service
public class AgentChatService {
    private static final String PROMPT = """
            你是医院预约助手。今天是 %s，日期按上海时间计算。用中文简短回答。
            你只能解释挂号流程、追问缺失信息或查询排期，不诊断、开药或代替医生。
            不确定科室时请用户联系医院导诊台。不要索取证件、手机号等个人信息。
            查号、挂号、修改或补充信息时，即使只说一个姓名，也必须调用 querySchedule。
            仅提取当前消息明确提供的科室、姓名和时间原文，不复述历史，不补猜，不转换相对日期。
            查号用 QUERY，挂号用 BOOK，只补充条件时省略 intent。缺失字段直接省略。
            当前步骤为 %s。由服务端合并条件并逐项追问。
            只允许调用 querySchedule，不能编造医生、日期、余量或声称已占号、确认、取消。
            用户要求挂号时请先查询排期，用户需要自行选定排期并通过预约接口操作。
            """;
    private final ChatClient client;
    private final RedisChatMemory memory;
    private final ScheduleLookup lookup;
    private final ObjectMapper json;
    private final AgentChatIsolation isolation;

    public AgentChatService(@Qualifier("triageChatClient") ObjectProvider<ChatClient> clients,
                            RedisChatMemory memory, ScheduleLookup lookup, ObjectMapper json,
                            AgentChatIsolation isolation) {
        this.client = clients.getIfAvailable();
        this.memory = memory;
        this.lookup = lookup;
        this.json = json;
        this.isolation = isolation;
    }

    public CompletionStage<ChatReply> reply(Long uid, ChatRequest request) {
        String cid = request.conversationId() == null ? UUID.randomUUID().toString() : request.conversationId();
        if (client == null) return isolation.disabled(cid);
        String scope = "agent:" + uid + ":" + cid;
        String input = request.message().strip();
        return isolation.submit(cid, turn -> {
            if (Set.of("重新开始", "重置查询", "取消查询").contains(input)) {
                memory.resetAgent(scope);
                turn.success(new ChatReply(cid, CHAT, "已清空本次查询条件和对话记录，已有订单不受影响。", List.of(), VisitDraft.EMPTY));
                return;
            }
            var before = memory.snapshot(scope);
            var today = LocalDate.now(ScheduleLookup.ZONE);
            turn.invoke(() -> {
                var response = client.prompt().system(PROMPT.formatted(today, before.draft().step()))
                        .messages(before.messages()).user(input).tools(lookup).call().chatResponse();
                return response == null || response.getResult() == null ? null : response.getResult().getOutput();
            }, output -> {
                var result = interpret(cid, input, before.draft(), output, today);
                if (!memory.commit(scope, before, input, result)) {
                    return new ChatReply(cid, CLARIFY, "会话已更新，本轮条件未保存，请重新发送。", List.of(), null);
                }
                return result;
            });
        });
    }

    private ChatReply interpret(String cid, String input, VisitDraft draft, AssistantMessage output, LocalDate today) {
        if (!output.hasToolCalls()) {
            return new ChatReply(cid, CHAT, output.getText(), List.of(), draft);
        }
        var calls = output.getToolCalls();
        if (calls.size() != 1 || !ScheduleLookup.NAME.equals(calls.get(0).name())) return invalid(cid, draft);
        VisitDraft next;
        try {
            JsonNode args = json.readTree(calls.get(0).arguments());
            if (args == null || !args.isObject() || args.isEmpty()) return invalid(cid, draft);
            var keys = args.fieldNames();
            while (keys.hasNext()) {
                if (!Set.of("intent", "deptName", "doctorName", "time").contains(keys.next())) return invalid(cid, draft);
            }
            var intent = args.hasNonNull("intent") ? VisitDraft.Intent.valueOf(args.get("intent").asText()) : null;
            var change = lookup.extract(intent, field(args,"deptName",input), field(args,"doctorName",input),
                    field(args,"time",input));
            if (change.deptName() == null && change.doctorName() == null && change.time() == null && intent == null)
                return invalid(cid, draft);
            next = draft.update(change.intent(), change.deptName(), change.doctorName(), change.time(), today);
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            return invalid(cid, draft);
        }
        return switch (next.step()) {
            case NEED_DEPARTMENT -> ask(cid, next, "您想挂哪个科室？");
            case NEED_DOCTOR -> ask(cid, next, "您想查询" + next.deptName() + "的哪位医生？");
            case NEED_DATE -> ask(cid, next, "您希望哪天就诊？请提供未来 30 天内的日期，例如明天上午。");
            case READY -> schedules(cid, next);
        };
    }

    private ChatReply schedules(String cid, VisitDraft draft) {
        var rows = lookup.query(draft);
        String text;
        if (rows.isEmpty()) {
            text = "该条件下没有可预约排期，请尝试其他医生或日期。";
        } else {
            text = rows.size() == 1 ? draft.doctorName() + "医生该时段剩余 " + rows.get(0).getRemain() + " 个号。"
                    : "查到 " + rows.size() + " 个可预约时段。";
            if (draft.intent() == VisitDraft.Intent.BOOK) text += "请在列表中选择排期，核对信息后确认占号。";
            text += "此次查询未占号。";
        }
        return new ChatReply(cid, SCHEDULES, text, rows, draft);
    }

    private String field(JsonNode args, String name, String input) {
        if (!args.hasNonNull(name)) return null;
        var value = args.get(name);
        String text = value.asText().strip();
        if (!value.isTextual() || text.isEmpty() || text.length() > 64 || !input.contains(text))
            throw new IllegalArgumentException("无效的排期条件");
        return text;
    }

    private ChatReply invalid(String cid, VisitDraft draft) {
        return ask(cid, draft, "无法核实本轮条件，请重新说明。本次未执行预约操作。");
    }

    private ChatReply ask(String cid, VisitDraft draft, String question) {
        return new ChatReply(cid, CLARIFY, question, List.of(), draft);
    }

}
