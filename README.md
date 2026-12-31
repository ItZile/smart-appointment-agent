# Smart Appointment Agent

**[在线体验青禾门诊（免登录）](https://qinghe-appointment.earnedcacao7.chatgpt.site/)**　试试输入“明天上午内科”，再选择时段、确认或取消预约。在线版在浏览器内模拟查号和预约，不调用 Java 后端或大模型。

智能预约与导诊系统，支持自然语言查号、用户确认占号、限时预约和到期回收。模型只能查询排期，用户可以直接通过预约 API 完成交易。

**Java 17 · Spring Boot 3.5 · Spring AI · MyBatis-Plus · MySQL 8 · Redis · Kafka**

[本地运行](#本地运行) · [接口与运维](docs/交易接口与运维.md) · [架构与时序图](docs/12-架构与回归验收.md) · [回归测试](scripts/verify/final/README.md)

![青禾门诊预约首页](docs/images/clinic-desktop.png)

本地演示提供[桌面和手机共用的网页](src/main/resources/clinic/index.html)，由 Spring Boot 直接提供，无需安装 Node.js。可查看[手机布局](docs/images/clinic-mobile.png)。

## 一次预约如何完成

```mermaid
flowchart LR
    User[用户] -->|对话| Agent[Spring AI]
    Agent -->|只读| Search[查询排期]
    Search -->|候选列表| User
    User -->|选择并确认占号| Booking[预约服务]
    User -->|直接抢号| Booking
    Booking -->|扣号 · 建单 · 写事件| DB[(MySQL)]
    Booking -->|到期提醒| R[(Redis ZSet)]
    R --> Worker[超时任务]
    DB -->|到期扫描| Worker
    Worker -->|状态校验与归还库存| DB
    DB -->|Outbox| Kafka[Kafka]
    Kafka --> Notice[站内通知]
```

| 设计问题 | 实现 |
| --- | --- |
| 模型能否直接下单 | 模型只提取本轮查号条件。服务端按登录用户保存候选，用户核对排期后用短时凭证确认占号。 |
| 模型卡住还能抢号吗 | [对话隔离](docs/09-Agent对话与查号.md#慢模型与交易隔离)使用 Spring MVC 异步响应和独立的有界线程池。过载或超时后可手动查号，迟到的模型回复不会提交会话。 |
| 核对后排期有变怎么办 | 网页回传排期版本，Agent 使用服务端保存的候选版本。占号事务复核出诊资格、时段和费用，变更时提示重新查号。 |
| 占号响应丢失怎么办 | 页面先用原请求键查询本人订单，查到后展示原单。暂时查不到时，由用户重试，页面沿用原请求键。 |
| 热点排期如何防超卖 | 默认 READ_FIRST 提前过滤确定约满的请求。事务内锁定排期、条件扣号，以两个唯一约束分别处理请求重试和重复预约。 |
| 确认和过期同时发生 | 两条路径都先锁排期再锁订单，以取锁后的数据库时间裁决。已确认订单不会被过期任务回收。 |
| Redis 或 Kafka 暂时不可用 | 到期扫描补偿丢失的提醒。订单和 Outbox 事件在同一事务提交，后台重试投递，消费者按事件 ID 和消费组去重。 |

## 本地运行

需要 JDK 17、Maven、Docker Compose 和 PowerShell。以下命令从仓库根目录执行，使用本地演示配置。请使用独立空数据目录，确保 3306、6379 和 8081 端口可用。

### 1 启动数据库与应用

在同一终端为首次初始化设置本地 MySQL 密码。后续重启已有数据目录时请沿用原密码。已有独立 MySQL 和 Redis 的用户也可以手动导入 [建表脚本](src/main/resources/sql/schema.sql) 和 [演示排期](docker/demo-schedule.sql)，跳过 Docker 命令。

```powershell
$env:MYSQL_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host 'Local MySQL password' -AsSecureString)).Password
docker compose -f docker/docker-compose.yml up -d --wait mysql redis
mvn spring-boot:run "-Dspring-boot.run.profiles=demo"
```

启动后打开 [青禾门诊](http://127.0.0.1:8081/)，选择医生和时段，核对信息后点击“确认占号”。在 1 分钟内确认预约，或等待超时回收。在“我的预约”可以查看最近 30 条记录并取消预约。浏览器标签页使用临时演示身份，刷新保留身份，关闭标签页后重新访问可能切换用户。请只使用合成数据。

默认未启用大模型，导诊窗口会提示切换至本地关键词查号，可输入“明天上午内科”。接入模型后，预约意图对应的候选排期需先获取服务端确认凭证。页面与演示身份接口仅供本机 `demo` 环境使用。

首次启动 Compose 会运行[网页演示排期](docker/demo-web.sql)，为三位医生生成未来七天的上午和下午号源，其中包括明天上午 9 点的 20 个内科号。已有数据卷不会再次初始化。使用新版 Compose 重新启动后，可在第二个终端补齐排班，已有库存不变。手动搭建时也可直接导入该 SQL。

```powershell
docker compose -f docker/docker-compose.yml exec mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -e "source /docker-entrypoint-initdb.d/03-demo-web.sql"'
```

### 2 在第二个终端验证预约

```powershell
./scripts/demo/booking-smoke.ps1
```

[演示脚本](scripts/demo/booking-smoke.ps1) 只访问本机。它签发测试用户令牌、查询内科张三医生的号、创建订单、确认并取消。成功时输出 `PENDING -> CONFIRMED -> CANCELLED`。脚本会在演示库保留已取消的订单及事件记录。

可在 [Swagger UI](http://127.0.0.1:8081/swagger-ui/index.html) 查看接口。停止应用后执行 `docker compose -f docker/docker-compose.yml stop` 即可停用本地依赖。

### 3 复现多轮预约接口报告

![本地四轮查号、重复占号与订单状态变化的接口报告](docs/images/agent-demo.png)

上图由[本地联调脚本](scripts/demo/agent-demo.py)生成。脚本模拟工具调用，追问、排期余量和订单状态由后端返回，无需模型密钥。

保持演示数据库和 Redis 运行，停止原应用。在设置过 `MYSQL_PASSWORD` 的终端执行以下命令。请使用独立演示库，并确认已导入明天的排期。

```powershell
mvn -DskipTests package
java -jar target/demo2-0.0.1-SNAPSHOT.jar --spring.profiles.active=demo --server.address=127.0.0.1 --spring.kafka.admin.auto-create=false --demo2.agent.enabled=true --spring.ai.openai.base-url=http://127.0.0.1:39882/v1 --spring.ai.openai.api-key=local-test --spring.ai.openai.chat.options.model=test-model
```

应用启动后，在第二个终端用 Python 3.9 或更高版本运行脚本。脚本临时监听本机 39882 端口，仅支持预设的四轮输入。

```powershell
python scripts/demo/agent-demo.py
Start-Process ./target/agent-demo.html
```

脚本使用测试用户选择候选排期并确认占号，等待 1.1 秒跨过限流窗口，再用同一凭证重试并核对订单号。确认和取消完成后输出 `PASS` 并写入报告。已取消订单及相关事件保留在演示库中。

### 4 按需启用其他模块

- **本地演示** 仅监听 127.0.0.1，开放开发令牌和测试身份头，订单保留 1 分钟。使用内存向量库，默认关闭外部模型、Outbox 投递和 Kafka 监听。请勿对外部署 demo 配置。
- **自然语言查号** 见 [模型接入](docs/09-Agent对话与查号.md)、[多轮对话](docs/10-Agent多轮查号.md) 和 [确认占号](docs/11-Agent确认占号.md)。模型服务会接收用户文本，请使用合成数据。本项目用于预约交互，不提供医学诊断。
- **消息投递** 启动 Compose 中的 kafka 服务，在 demo 配置中同时开启 `demo2.booking.outbox.enabled` 与 `spring.kafka.listener.auto-startup`。历史待投递事件也会被处理。
- **常规配置** 需设置 `MYSQL_PASSWORD`、`JWT_SECRET`（至少 32 字节）和 `DEEPSEEK_API_KEY`，并按 [应用配置](src/main/resources/application.yml) 提供相应依赖。不要提交本地环境文件。

## 测试与证据

本地单机测试使用 JWT、真实 HTTP 请求、MySQL、Redis 和单节点内嵌 Kafka。下面是一次归档回归结果，包含 1 轮预热及 3 轮正式测试。

| 场景 | 结果 |
| --- | --- |
| 每轮 200 名用户竞争一个排期的 20 个号 | 四轮均为 20 次成功、180 次约满，未观察到超卖 |
| 推进 12 张待确认订单的截止时间 | 回收后 12 名新用户补抢成功，额外一次请求返回约满 |
| 暂停并恢复消费者、移除到期提醒、模拟事件写入失败 | 117 条已提交事件均已发送，消费凭证 117 条 |
| Agent 选择与确认 | 变价、过期及跨用户提交被拒绝，重复确认只创建一单 |
| 模型占满 2 个对话线程，Tomcat 也仅有 2 个请求线程 | 第三个对话降级，手动占号仍在模型超时前完成。两条迟到回复均未写入会话，半开时仅放行一次探测 |

[轮次汇总](scripts/verify/final/http-rounds.csv) · [逐请求样本](scripts/verify/final/http-requests.csv) · [故障断言](scripts/verify/final/checks.txt) · [三种抢号策略对照](docs/06-热点排期抢号对照测试.md)

突发测试不能推算生产持续吞吐量。Agent 测试使用本机 OpenAI 兼容替身，未评估真实模型的意图识别准确率。单节点 Kafka 测试未覆盖多副本切换。

[GitHub Actions 工作流](.github/workflows/verify.yml) 在临时数据库运行 JUnit、Agent 和预约 HTTP 测试。手动复现请使用 [隔离测试环境](scripts/verify/final/README.md)，不要在业务库或演示库运行故障注入。

网页交互规则可用 Node.js 22 或更高版本单独验证，无需安装依赖。测试覆盖关键词导诊中的改口、否定、跨周日期、模型不可用时的降级，以及占号响应丢失后的查单与重试。在线体验和本地关键词模式共用导诊规则。模型隔离和异常恢复需要运行本地 Java 应用。

```bash
node --test scripts/verify/clinic-intent.test.cjs scripts/verify/clinic-hold.test.cjs scripts/verify/clinic-fallback.test.cjs
```

依赖版本、许可声明和演示数据来源见[第三方依赖与来源说明](THIRD_PARTY.md)。
