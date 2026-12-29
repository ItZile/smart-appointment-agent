package com.itzile.demo2.common.exception;

import com.itzile.demo2.common.result.R;
import com.itzile.demo2.common.result.ResultCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 全局异常处理。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BizException.class)
    public R<Void> handleBiz(BizException e) {
        log.info("业务异常: {}", e.getMessage());
        return R.fail(e.getResultCode(), e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public R<Void> handleParam(MethodArgumentNotValidException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .orElse(ResultCode.PARAM_ERROR.getMsg());
        return R.fail(ResultCode.PARAM_ERROR, msg);
    }

    /**
     * ★ 兜底异常绝不能把堆栈/SQL 细节返回给前端（信息泄露），
     * 只给 requestId 式的模糊提示，细节留在服务端日志里查。
     */
    /**
     * ★ 终检补充：协议层错误不该被兜底成 500。
     *
     * <p>实测踩到：调用方漏了 {@code Content-Type}，Spring 抛
     * {@code HttpMediaTypeNotSupportedException}，被下面的 {@code Exception} 兜底成
     * "500 系统繁忙" —— 明明是**客户端请求格式错**，却让服务端背了个 5xx，
     * 监控上还会误触发告警、污染错误率。
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public R<Void> handleMediaType(HttpMediaTypeNotSupportedException e) {
        log.warn("请求 Content-Type 不支持: {}", e.getContentType());
        return R.fail(ResultCode.PARAM_ERROR, "不支持的 Content-Type，请使用 application/json");
    }

    /** 请求体不是合法 JSON / 字段类型不匹配 */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public R<Void> handleUnreadable(HttpMessageNotReadableException e) {
        log.warn("请求体解析失败: {}", e.getMessage());
        return R.fail(ResultCode.PARAM_ERROR, "请求体格式错误，请检查 JSON");
    }

    @ExceptionHandler(Exception.class)
    public R<Void> handleOther(Exception e) {
        log.error("未捕获异常", e);
        return R.fail(ResultCode.SYSTEM_ERROR);
    }
}
