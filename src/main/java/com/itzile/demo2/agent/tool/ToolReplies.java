package com.itzile.demo2.agent.tool;

/**
 * Tool 统一回话模板。
 *
 * <p>★ 为什么 Tool 返回"话术"而不是抛异常或返回 boolean：
 * Tool 的返回值会**再喂回给大模型**，模型据此组织最终回复。
 * 返回一段明确的中文，模型才能正确地向用户解释"需要登录 / 没号了 / 参数不对"；
 * 抛异常则直接中断这一轮推理，用户通常只会看到"AI 服务异常"。
 */
public final class ToolReplies {

    private ToolReplies() {
    }

    /** 未登录 */
    public static final String NEED_LOGIN =
            "该操作需要登录后才能进行。请先登录，我再帮您完成预约。";

    /** 越权 */
    public static final String FORBIDDEN =
            "抱歉，当前账号没有执行该操作的权限。如需预约，请使用您本人的账号。";

    /** 写操作二次确认提示（模型应先向用户确认，再调用写工具） */
    public static final String NEED_CONFIRM =
            "在正式提交预约前，请先和我确认：科室、医生、就诊时间三项是否正确？";
}
