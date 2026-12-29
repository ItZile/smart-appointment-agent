package com.itzile.demo2;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 智能预约与导诊 Agent 系统 启动类。
 *
 * <p>四个注解都不是"顺手加的"，各自对应一条必须存在的链路：
 * <ul>
 *   <li>{@code @EnableAsync} —— 抢号成功后"分配就诊序号 / 发通知 / 写 Agent 轨迹"必须异步，
 *       否则会把耗时压进抢号事务里，热点接口 P99 直接爆。</li>
 *   <li>{@code @EnableCaching} —— 激活 Caffeine(L1) + Redis(L2) 两级缓存的注解式入口。</li>
 *   <li>{@code @EnableScheduling} —— 扫 t_outbox_event 补投 Kafka、清理过期 Redis 键、
 *       以及"Redis 预扣与 DB 对账"的兜底任务，全靠它。</li>
 *   <li>{@code @MapperScan} —— 显式扫描；不要依赖在 Mapper 上逐个写 {@code @Mapper}，
 *       漏一个就是启动期 "No bean of type XxxMapper" 的隐性坑。</li>
 * </ul>
 *
 * <p>⚠️ 这里刻意<b>没有</b>加 {@code @EnableTransactionManagement}：Spring Boot 的
 * {@code DataSourceTransactionManagerAutoConfiguration} 已经默认开启，重复加无害但会造成
 * "以为自己在用 CGLIB 代理"的误解 —— 更该关心的是<b>事务方法必须是外部调用</b>，
 * 同类内部自调用不走代理，这是抢号链路最容易踩的静默失效。
 */
@SpringBootApplication
@EnableAsync
@EnableCaching
@EnableScheduling
@MapperScan("com.itzile.demo2.**.mapper")
public class Demo2Application {

    public static void main(String[] args) {
        SpringApplication.run(Demo2Application.class, args);
    }

}
