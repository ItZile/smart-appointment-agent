# Agent 对话与查号

## 请求与响应

使用登录用户的 Bearer JWT 调用 `POST /api/agent/chat`。首次请求省略会话编号，服务端生成 UUID。消息长度为 1 至 1000 个字符，同一用户每分钟最多 12 次。后续请求请原样传回 conversationId。

```json
{"message":"我想查内科张三医生的号"}
```

收到追问后继续发送。

```json
{"conversationId":"前次返回的编号","message":"明天上午"}
```

第二段示例中的编号需要替换成实际值，只允许 1 至 64 位英文字母、数字、下划线和短横线。响应沿用项目的 code、msg、data 结构，前端应检查 data.kind。

| kind | 含义 | 客户端行为 |
|---|---|---|
| CHAT | 模型生成的提示或追问 | 展示文本，不据此改变订单状态 |
| SCHEDULES | 真实数据库查询结果，可能为空 | 展示 schedules，最多 5 条，允许用户自行选择 |
| CLARIFY | 条件不完整、工具请求不合规或会话更新冲突 | 按 answer 追问或重发 |
| UNAVAILABLE | 对话关闭、并发已满、模型异常、超时或熔断等 | 本轮未生成新候选，可改用手动查号 |

Agent 返回可预约候选后，由用户[选择并确认占号](11-Agent确认占号.md)。手动预约则使用 `POST /api/booking/grab` 和排期版本。两种入口都需要用户另行确认预约，实际状态以订单接口为准。

## 慢模型与交易隔离

请求线程完成鉴权、参数校验和用户限流，再将已核验的用户编号交给[对话服务](../src/main/java/com/itzile/demo2/agent/service/AgentChatService.java)。Spring MVC 通过 `CompletionStage` 异步返回，等待模型期间释放 Tomcat 请求线程。[对话线程池](../src/main/java/com/itzile/demo2/agent/service/AgentChatIsolation.java)使用固定线程数和 `SynchronousQueue`，没有空闲线程就立即返回 `UNAVAILABLE`。手动查号、选择候选、占号、确认和取消都不使用该线程池。

| 环境变量 | 默认值 | 作用 |
| --- | --- | --- |
| AGENT_MAX_CONCURRENT | 8 | 每个应用实例允许同时处理的对话数，含读取记忆和处理结果的时间 |
| AGENT_MODEL_TIMEOUT_MS | 12000 | 单次模型调用从开始到返回的最长等待毫秒数，不含 Redis 快照、查库和会话提交 |
| AGENT_READ_TIMEOUT_MS | 15000 | 底层 HTTP 读取超时，单位为毫秒 |
| AGENT_BREAKER_WINDOW | 10 | 按调用次数统计的窗口大小，同时也是最小样本数。失败率达到 50% 时熔断 |
| AGENT_OPEN_WAIT_MS | 30000 | 熔断等待毫秒数，随后只允许一次半开探测。成功后恢复，失败后重新等待 |

计时器与工作线程竞争同一个完成标志。超时胜出时，立即向客户端返回降级结果。底层 HTTP 调用可能继续阻塞，线程在实际返回前仍占用名额，迟到结果不会触发查库或会话提交。HTTP 读取超时限制一次读取的等待时间。不要仅凭接口已返回推断上游调用已取消。

模型异常、空回复和模型超时计入 Resilience4j 熔断器。线程池拒绝、用户限流、Redis 读写异常、排期查询异常不计入模型失败。模型调用不自动重试。模型正常返回但参数不合规时继续按原有规则追问。会话、预约仍共享 Redis 和 MySQL，这组测试仅验证模型变慢时的隔离效果。

本地网页等待模型期间可直接选择“手动查号”。收到 `UNAVAILABLE` 时，页面从当前输入开始做关键词匹配，不复用模型提供的旧条件。点击“新对话”可重新尝试模型。用户限流返回 429，网络异常单独提示，两种情况均不自动重发请求。关闭窗口会放弃本次结果并丢弃正在使用的会话编号，不能据此推断服务端已停止处理。

在受控环境下通过 Micrometer 查看 `agent.model.active` 和 `agent.chat.requests`。前者记录仍在工作的对话线程数，后者按 `outcome` 区分 `success`、`disabled`、`busy`、`timeout`、`open`、`model_error`、`processing_error`。计数从进入对话服务开始，不含鉴权、校验和限流拦截的请求。指标标签不记录消息、用户或会话编号。

按[独立回归说明](../scripts/verify/final/README.md)运行 `AgentHttpCheck isolation`。测试将 Tomcat 和对话工作线程均限制为 2，使用本机模型替身同时阻塞两次调用。此时第三次对话会降级，手动占号仍需在两个模型请求超时前完成。释放阻塞后，测试检查 Redis 无迟到写入，再验证熔断、单次探测和恢复。

## 模型与数据边界

默认关闭外部模型调用。启用前先确认数据发送范围，使用测试数据。当前请求文本和同一用户该会话最近 5 轮对话会发往配置的模型服务，文本尚未自动脱敏。JWT、服务端用户 ID、工具实际返回的结构化排期列表不会被作为模型参数追加。Redis 保留文本，最后一次成功写入后 2 小时过期。旧演示记忆采用独立 demo 前缀，原先未加前缀的演示历史不会自动迁移。

正常应用配置沿用 `DEEPSEEK_API_KEY`、`AI_BASE_URL`、`AI_CHAT_MODEL`，另设置 `AGENT_ENABLED=true`。模型需支持 OpenAI 兼容的 Chat Completions 和工具调用。地址填写服务根路径或以 /v1 结尾的路径。连接超时 3 秒，读取超时默认 15 秒，可通过 AGENT_READ_TIMEOUT_MS 修改。每轮只发起一次模型请求，不自动重试。关闭对话只影响此入口，原有 Spring AI 自动配置和其他组件的启动依赖仍须满足。

demo 配置覆盖了模型地址和密钥，默认指向本地无效端口。若使用 demo 做本地联调，应显式设置 SPRING_AI_OPENAI_BASE_URL、SPRING_AI_OPENAI_API_KEY、SPRING_AI_OPENAI_CHAT_OPTIONS_MODEL 和 AGENT_ENABLED。demo 含开发接口，仅限隔离测试环境。

## 调用流程

1. AgentController 读取登录态，校验消息和会话编号。AgentChatService 按用户与会话编号读取最近 10 条消息。
2. Spring AI ChatClient 提交系统提示词、对话历史、当前输入和 querySchedule 的定义。关闭自动工具执行，模型只返回文本或调用意图。
3. 服务端只接受单次 querySchedule 请求。第 10 阶段支持 intent 和本轮提供的 deptName、doctorName、time，详见 [多轮查号](10-Agent多轮查号.md)。时间由 TimeExpressionParser 按上海日期解析。
4. ScheduleLookup 调用 BookingService.queryAvailable。排期由服务端直接返回，不再次交给模型改写。模型异常时返回 UNAVAILABLE，不将失败轮次写入记忆。
5. Redis Lua 将用户与助手两条消息作为一批写入，裁剪并更新 TTL。同会话并发请求仍可能基于同一份旧历史生成回答，客户端应等待上一轮返回再发下一轮。

## 本地复现

使用仅监听本机的临时 MySQL 和 Redis。将 schema.sql 的 smart_appointment 替换为 demo2_agent_test 导入空库，保留医生和科室种子数据。设置 DEMO2_TEST_PORT、DEMO2_TEST_PASSWORD、DEMO2_TEST_REDIS_PORT、DEMO2_TEST_REDIS_PASSWORD，MySQL 测试账号为 root。每次启用测试前请使用新测试库。

```powershell
mvn test-compile dependency:build-classpath "-Dmdep.outputFile=target/agent.cp"
$cp="target/classes;target/test-classes;"+(Get-Content target/agent.cp -Raw).Trim()
javac -encoding UTF-8 -proc:none -cp $cp -d target/test-classes scripts/verify/AgentHttpCheck.java
java -cp $cp AgentHttpCheck disabled
java -cp $cp AgentHttpCheck
```

[测试程序](../scripts/verify/AgentHttpCheck.java) 在本机启动临时 OpenAI 兼容 HTTP 服务，返回预设追问、工具参数或 503。应用使用真实的 Spring AI 客户端、JWT 过滤器、MySQL 排期和 Redis 记忆。此测试验证接线和参数边界，无法评估实际模型的中文理解、导诊准确性或在线服务可用性。
