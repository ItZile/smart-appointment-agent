package com.itzile.demo2.agent.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record ChatRequest(
        @Pattern(regexp = "[a-zA-Z0-9_-]{1,64}", message = "会话编号格式错误") String conversationId,
        @NotBlank @Size(max = 1000) String message) {}
