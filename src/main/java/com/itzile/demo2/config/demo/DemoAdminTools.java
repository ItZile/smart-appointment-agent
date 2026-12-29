package com.itzile.demo2.config.demo;

import com.itzile.demo2.infra.security.RequireToolPermission;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 【演示专用】一个管理员级工具，用来演示 AOP 的**角色校验**是否真的生效。
 *
 * <p>★ 为什么需要它：{@code makeAppointment} 只要求"已登录"，
 * 演示不出"普通用户被拦在管理员能力之外"这条防线。
 * 这个工具标了 {@code roles = "ADMIN"}，用 USER 身份调用必须被拦下并返回拒绝话术。
 */
@Component
@Profile("demo")
public class DemoAdminTools {

    @Tool(name = "adminCancelAppointment",
            description = "管理员强制取消任意用户的预约。仅管理员可用，普通用户调用会被拒绝。")
    @RequireToolPermission(roles = "ADMIN", audit = true)
    public String adminCancelAppointment(
            @ToolParam(description = "预约单号，例如 A20261018120000abcd1234", required = true) String appointmentNo) {
        return "（演示）管理员已强制取消预约：" + appointmentNo;
    }
}
