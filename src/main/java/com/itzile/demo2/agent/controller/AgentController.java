package com.itzile.demo2.agent.controller;

import com.itzile.demo2.agent.dto.ChatReply;
import com.itzile.demo2.agent.dto.ChatRequest;
import com.itzile.demo2.agent.service.AgentChatService;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.R;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.infra.ratelimit.RateLimiter;
import com.itzile.demo2.infra.security.UserContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.concurrent.CompletionStage;

@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentController {
    private final AgentChatService chat;

    @PostMapping("/chat")
    @RateLimiter(name="agentChat", limit=12, windowMs=60000)
    public CompletionStage<R<ChatReply>> chat(@Valid @RequestBody ChatRequest request) {
        var user = UserContext.get();
        if (user == null || user.userId() == null) throw new BizException(ResultCode.UNAUTHORIZED);
        // 请求线程完成鉴权与限流后交还给 Tomcat，异步任务只使用已核验的用户编号。
        return chat.reply(user.userId(), request).thenApply(R::ok);
    }
}
