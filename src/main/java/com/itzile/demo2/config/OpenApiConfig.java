package com.itzile.demo2.config;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import org.springframework.context.annotation.Configuration;

/**
 * 接口文档配置。
 *
 * <p>★ 为什么要单独配这一段：接口文档默认不知道"身份是怎么传的"，
 * 于是在 Swagger 页面上调用需要登录的接口时，没有任何地方可以填身份，
 * 请求一定返回 401。配上 bearer 方案后，页面右上角会出现 Authorize 按钮，
 * 填入 token 之后所有请求都会自动带上 {@code Authorization: Bearer <token>}。
 *
 * <p>另外把标题、版本、描述写清楚，页面顶部显示的是可读的系统名，
 * 而不是默认的 "OpenAPI definition"。
 */
@Configuration
@OpenAPIDefinition(
        info = @Info(
                title = "智能预约系统 接口文档",
                version = "1.0",
                description = "号源查询、预约抢号、重复预约拦截"
        ),
        security = @SecurityRequirement(name = "bearerAuth")
)
@SecurityScheme(
        name = "bearerAuth",
        type = SecuritySchemeType.HTTP,
        scheme = "bearer",
        bearerFormat = "JWT"
)
public class OpenApiConfig {
}