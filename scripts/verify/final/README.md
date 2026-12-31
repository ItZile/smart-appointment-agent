# 第 12 阶段回归复现

使用 JDK 17、MySQL 8、独立 Redis 和 Maven 测试依赖。只在本机隔离实例上执行。测试会写入订单、调整截止时间、修改排期价格并创建触发器。Kafka 由脚本创建单节点 KRaft 实例，模型端由本机 HTTP 服务模拟。

1. 在新实例中分别将 [建表脚本](../../../src/main/resources/sql/schema.sql) 内的 smart_appointment 替换为 demo2_phase2_test、demo2_http_test、demo2_agent_test、demo2_isolation_test，分别导入并保留种子数据。每次执行前使用新库，确保 Redis 的 0、1、2、4 号库均为空。
2. 设置 DEMO2_TEST_PORT、DEMO2_TEST_PASSWORD、DEMO2_TEST_REDIS_PORT、DEMO2_TEST_REDIS_PASSWORD。数据库用户为隔离实例的 root，地址固定为 127.0.0.1。
3. 在项目根目录用 PowerShell 运行以下命令。若已通过 IDE 构建，也可以使用相同的测试类路径。本轮使用本地 Maven 依赖缓存及 javac 编译运行。

```powershell
mvn test-compile dependency:build-classpath "-Dmdep.outputFile=target/final.cp" "-DincludeScope=test"
if ($LASTEXITCODE) { throw "Maven build failed" }
$cp="target/classes;target/test-classes;"+(Get-Content target/final.cp -Raw).Trim()
javac -parameters -encoding UTF-8 -proc:none -cp $cp -d target/test-classes scripts/verify/FinalChecks.java scripts/verify/BookingHttpCheck.java scripts/verify/AgentHttpCheck.java
if ($LASTEXITCODE) { throw "Compile failed" }
java -cp $cp FinalChecks
if ($LASTEXITCODE) { throw "JUnit failed" }
java "-Dspring.data.redis.database=2" -cp $cp BookingHttpCheck
if ($LASTEXITCODE) { throw "Booking HTTP failed" }
java "-Dspring.data.redis.database=1" -cp $cp AgentHttpCheck disabled
if ($LASTEXITCODE) { throw "Disabled mode failed" }
java "-Dspring.data.redis.database=1" -cp $cp AgentHttpCheck
if ($LASTEXITCODE) { throw "Agent HTTP failed" }
java "-Dspring.data.redis.database=4" -cp $cp AgentHttpCheck isolation
if ($LASTEXITCODE) { throw "Agent isolation failed" }
```

[FinalChecks](../FinalChecks.java) 检查 JUnit 失败和跳过计数。[BookingHttpCheck](../BookingHttpCheck.java) 输出 CHECK reports 指向本轮 CSV 目录。故障注入时出现数据库回滚日志属于预期行为。[AgentHttpCheck](../AgentHttpCheck.java) 会模拟模型 503，验证降级后继续对话。

[断言记录](checks.txt) ｜ [轮次统计](http-rounds.csv) ｜ [逐请求数据](http-requests.csv) ｜ [数据解释](../../../docs/12-架构与回归验收.md)
