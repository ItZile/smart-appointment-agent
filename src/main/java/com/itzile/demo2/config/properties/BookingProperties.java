package com.itzile.demo2.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 预约业务配置。
 *
 * <p>★ 这些值必须可配置：超时时间在压测时要调到几秒、生产是 15 分钟；
 * 写死在代码里就只能重新打包。
 */
@Data
@Component
@ConfigurationProperties(prefix = "demo2.booking")
public class BookingProperties {
    public enum Admission { MYSQL, READ_FIRST, LUA }

    private Admission admission = Admission.READ_FIRST;

    /** 抢号成功后「待确认」的超时时间（分钟）。超时未确认则取消并归还号源 */
    private int confirmTimeoutMinutes = 15;

    /** 延时取消：每批从 ZSet 取出多少条 */
    private int delayCancelBatchSize = 100;

    /** 抢号成功后的通知开关（压测时关掉，避免短信线程池干扰指标） */
    private boolean notifyEnabled = true;

    /** 关闭时跳过 ZSet 提醒，订单、Outbox 和数据库过期扫描仍生效。 */
    private boolean asyncSideEffectsEnabled = true;
}
