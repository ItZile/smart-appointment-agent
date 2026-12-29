# 第 08 阶段 · HTTP 抢号与故障恢复验证

两次独立启动，分别执行一轮预热和三轮正式测试。每轮给 200 个不同用户各发一个请求，争抢同一新排期的 20 个号。六轮正式测试均为 20 次占号成功、180 次约满、其他结果 0。每轮都核对了用户与订单的对应关系、数据库占用数、ZSet 提醒、已投递 HELD 事件和可见站内通知。每一类数量均为 20。占号成功对应 PENDING，尚需用户确认。

## 测试条件

本机 JDK 17、Spring Boot 3.5.9、嵌入式 Tomcat、MySQL 8.0.46、Redis 5.0.14.1、单节点 Kafka 3.9.1 KRaft。客户端、应用和 Broker 使用同一 JVM。使用 demo 配置隔离模型依赖，关闭请求头身份信任和开发令牌接口。测试直接调用 JwtTokenProvider 为独立用户签发 JWT，经本机真实 HTTP 请求进入过滤器。签发耗时不计入请求延迟。

启用 READ_FIRST、HikariCP 20 个连接、每用户每秒 1 次抢号限制、15 分钟确认窗口、ZSet 调度、Outbox 和 Kafka 消费。HTTP 成功按响应体业务码 0 计，约满为 1001。HTTP 非 200、其他业务码和客户端异常均计入其他结果。

## 实测数据

首次测试记录见 [首轮原始汇总](../scripts/verify/http-first-run.csv)。下表为增加服务端计数器及库存再放号验证后的第二次测试。第 0 轮为预热。

| 轮次 | 客户端峰值 | 服务端峰值 | 批次耗时 ms | QPS | P50 ms | P95 ms | P99 ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| 0 | 200 | 197 | 611.56 | 327.03 | 340.71 | 562.62 | 595.88 |
| 1 | 200 | 200 | 526.33 | 379.99 | 258.15 | 474.40 | 497.52 |
| 2 | 199 | 198 | 417.65 | 478.87 | 252.15 | 370.41 | 393.12 |
| 3 | 200 | 199 | 349.85 | 571.68 | 242.79 | 313.68 | 334.92 |

200 个工作线程等待同一个启动信号。客户端峰值按同时执行 send 的调用数统计。服务端峰值由测试专用 Servlet Filter 计数，表示同时处于抢号过滤链中的请求数，并不表示同时持有数据库连接的数量。正式轮次的请求启动时间跨度约 32 至 48 毫秒。

QPS 等于 200 除以从最早开始发送到最后收到响应的秒数，包含约满请求。分位数按每轮延迟升序取第 100、190、198 个值。三轮正式测试 QPS 中位数为 478.87，P95 中位数为 370.41 ms。短时突发数据不能用于承诺持续吞吐量，也不能直接与第 07 阶段服务层 QPS 比较。Kafka 消费和数据核对在 HTTP 响应后单独等待，日志中的 lagMs 包含数据库核对和轮询等待。

- [逐请求数据](../scripts/verify/http-requests.csv)包含 800 条记录，时间为相对于本轮首个请求的微秒数。用户编号为测试生成值。
- [轮次汇总](../scripts/verify/http-rounds.csv)和[断言结果](../scripts/verify/http-verification.txt)记录各轮计数、延迟和故障验证结果。

## 故障与恢复

| 操作 | 验证结果 |
|---|---|
| 只提供 X-User-Id，不带 JWT | 返回业务码 401 |
| 同一用户在限流窗口内再次抢号 | 返回 429，并检查 Redis 限流键 |
| 其他用户查询预约单 | 返回 1005 |
| 第 3 轮确认 8 单，把剩余 12 单的截止时间推进至当前时间 | 调度器回收后库存占用为 8，再占 12 个号后为 20，第 13 次返回 1001 |
| 停止 Kafka 监听容器后发起新预约 | 数据库已建单，Broker 已确认，消费记录暂为 0。重启监听后得到 1 条记录 |
| 移除该单 ZSet 提醒并将数据库截止时间调为当前时间 | MySQL 扫描回收，查询为 EXPIRED，库存占用归零 |
| 测试库触发器拒绝 Outbox 插入 | 返回业务码 500，库存未扣，未创建订单 |

最终 117 条事件全部投递，117 条消费凭证。构成为前置占号、确认和取消共 3 条，四轮占号 80 条，确认 8 条，过期 12 条，补抢 12 条，消费者恢复验证中的占号和过期 2 条。故障注入请求在压测轮次之外。测试覆盖监听容器恢复，未模拟 Kafka 集群故障或真实等待 15 分钟。

## 复现

使用一次性本地 MySQL、Redis，切勿连接业务实例。将 [schema.sql](../src/main/resources/sql/schema.sql) 中的 smart_appointment 替换为 demo2_http_test 后导入全新测试库，保留医生与科室种子数据。测试会向测试库写入排期、订单及触发器，并调整测试订单截止时间。每次运行需重建空测试环境。

设置 DEMO2_TEST_PORT、DEMO2_TEST_PASSWORD、DEMO2_TEST_REDIS_PORT、DEMO2_TEST_REDIS_PASSWORD，MySQL 测试账号为 root。应用端口和临时 Kafka Broker 由脚本自动分配。在 demo2 根目录使用 PowerShell 执行以下命令。

```powershell
mvn test-compile dependency:build-classpath "-Dmdep.outputFile=target/http.cp"
$cp="target/classes;target/test-classes;"+(Get-Content target/http.cp -Raw).Trim()
javac -encoding UTF-8 -proc:none -cp $cp -d target/test-classes scripts/verify/BookingHttpCheck.java
java -cp $cp BookingHttpCheck
```

程序正常退出且输出 CHECK final events=117 sent=117 receipts=117 时验证通过。CHECK reports 给出本次生成的 CSV 目录。应用和内嵌 Kafka 会自动关闭，MySQL 与 Redis 由启动它们的测试环境管理。
