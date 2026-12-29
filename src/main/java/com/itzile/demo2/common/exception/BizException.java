package com.itzile.demo2.common.exception;

import com.itzile.demo2.common.result.ResultCode;
import lombok.Getter;

/**
 * 业务异常。
 *
 * <p>★ 与 RuntimeException 的区别：它自带 {@link ResultCode}，
 * 全局异常处理器可以直接把它翻译成对外的 code + msg，
 * 不用在 Controller 里写一堆 if-else 转码。
 */
@Getter
public class BizException extends RuntimeException {

    private final ResultCode resultCode;

    public BizException(ResultCode resultCode) {
        super(resultCode.getMsg());
        this.resultCode = resultCode;
    }

    public BizException(ResultCode resultCode, String message) {
        super(message);
        this.resultCode = resultCode;
    }
}
