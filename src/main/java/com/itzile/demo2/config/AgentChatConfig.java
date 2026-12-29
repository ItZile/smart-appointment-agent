package com.itzile.demo2.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;

@Configuration
public class AgentChatConfig {
    @Bean
    @ConditionalOnProperty(name="demo2.agent.enabled", havingValue="true")
    ChatClient triageChatClient(@Value("${spring.ai.openai.base-url}") String endpoint,
                                @Value("${spring.ai.openai.api-key}") String key,
                                @Value("${spring.ai.openai.chat.options.model}") String model,
                                @Value("${demo2.agent.read-timeout-ms:15000}") int readTimeout) {
        if (readTimeout <= 0 || key.isBlank()) throw new IllegalArgumentException("请配置有效的模型密钥和读取超时");
        var http = new SimpleClientHttpRequestFactory();
        http.setConnectTimeout(3000);
        http.setReadTimeout(readTimeout);
        String base = endpoint.replaceFirst("/+$", "");
        var api = OpenAiApi.builder().baseUrl(base).apiKey(key)
                .completionsPath(base.endsWith("/v1") ? "/chat/completions" : "/v1/chat/completions")
                .restClientBuilder(RestClient.builder().requestFactory(http)).build();
        var options = OpenAiChatOptions.builder().model(model).temperature(0.2).maxTokens(768)
                .internalToolExecutionEnabled(false).build();
        var chat = OpenAiChatModel.builder().openAiApi(api).defaultOptions(options)
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build();
        return ChatClient.create(chat);
    }
}
