package com.itzile.demo2.common.result;

import lombok.Data;

import java.io.Serializable;

/**
 * 统一响应包装。
 *
 * <p>★ 为什么 Controller 不直接返回实体/DTO：
 * 抢号接口的"失败"要能被 Agent 工具与前端同时读懂，
 * 必须有稳定的 code 语义（1001 约满 / 1002 重复 / 500 系统异常），
 * 而不是靠 HTTP 状态码或异常文本去猜。
 */
@Data
public class R<T> implements Serializable {

    private int code;
    private String msg;
    private T data;

    public static <T> R<T> ok() {
        return ok(null);
    }

    public static <T> R<T> ok(T data) {
        R<T> r = new R<>();
        r.code = ResultCode.SUCCESS.getCode();
        r.msg = ResultCode.SUCCESS.getMsg();
        r.data = data;
        return r;
    }

    public static <T> R<T> fail(ResultCode rc) {
        return fail(rc, rc.getMsg());
    }

    public static <T> R<T> fail(ResultCode rc, String msg) {
        R<T> r = new R<>();
        r.code = rc.getCode();
        r.msg = msg;
        return r;
    }

    public boolean isSuccess() {
        return code == ResultCode.SUCCESS.getCode();
    }
}
