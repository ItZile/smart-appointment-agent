# 第 11 阶段 · Agent 选择排期与确认占号

沿用 [Agent 配置](09-Agent对话与查号.md) 和 [多轮查号](10-Agent多轮查号.md)。启用 demo2.agent.enabled 后才注册两个新接口。所有请求携带登录用户的 Bearer JWT。无需数据库迁移。

## 客户端流程

1. POST /api/agent/chat 产生 BOOK 意图且查到排期时，响应包含 offerId。QUERY 只有列表。前端只允许用户从最新一轮列表选择，禁止根据模型文本自动调用写接口。
2. POST /api/agent/booking/select 提交本轮会话、候选批次和用户选择的排期。下列编号仅作示例。

```json
{"conversationId":"visit1","offerId":"65f42776-23d3-4463-8131-bdcf6719d0ed","scheduleId":1}
```

返回 data.schedule、token、requestKey 和 expiresAt（Unix 毫秒）。展示科室、医生、就诊日期、开始时间和挂号费。此时尚未占号。保存 requestKey 以便响应丢失时查单。重复选择同一项复用凭证，改选其他项需要重新查号。

3. 用户核对并点击确认占号后，POST /api/agent/booking/confirm。token 取自上一步，confirmed 必须是布尔值 true。客户端不能追加 userId、scheduleId 或价格。

```json
{"conversationId":"visit1","token":"cae73e6c-20da-48db-be33-5eb83977d490","confirmed":true}
```

4. 按返回的 status 展示订单。首次成功为 PENDING，占号后须在 confirmDeadline 前通过 POST /api/booking/appointments/{appointmentNo}/confirm 完成最终确认。取消和超时释放沿用原流程。重试可能返回已确认、取消或过期的订单，禁止仅凭 code=0 展示预约成功。

## 有效期与重试

第 12 阶段起，选择接口签发的 requestKey 使用 `agent:` 前缀。客户端按原值保存，用于查单。普通抢号接口会拒绝该键。升级前已签发的旧键仍支持查单。

- 候选自生成起有效 5 分钟，选择不续期。新对话成功提交或重置后，旧选择失效。过期检查在请求受理时执行。已受理的请求不受后续重置影响，重置不会取消订单。
- Redis 列表头只在当前版本匹配时写入选择，模型仅接收历史文本。确认入口从当前用户的会话取回选择。模型无法通过工具调用提交订单。客户端负责呈现确认界面，服务端无法证明真人点击。
- 占号与普通抢号共享每用户每秒一次的限流。遇到 429 请稍后重试。网络异常时优先调用 GET /api/booking/grab/result，Idempotency-Key 请求头使用原 requestKey。未查到时在有效期内用原 token 重试。避免立即新建另一批请求。
- 1007 表示候选、选择或排期信息已失效，1001 表示没有可用库存。重新查号后再核对。
- 新版占号事务会核对服务端保存的候选版本。升级前已生成且缺少版本的候选不能新建订单，已提交的订单仍可按原键查询。网页在确认响应丢失时优先按原键查单，选择过期后也能查询本人已提交的订单。
- 交易层先重放已提交订单，再在排期行锁内核对排期快照。余量由条件扣减判定。新订单来源值为 3，沿用原有幂等约束、超时释放与事件机制。

## 本地验证

按第 09 阶段脚本运行 [AgentHttpCheck](../scripts/verify/AgentHttpCheck.java)。使用临时 MySQL、Redis 和本地模型替身。先检查查号阶段零订单，再覆盖跨用户、伪造参数、重置、收费变化、售罄、过期及重复占号，最后通过原订单接口完成确认。过期用测试库中修改凭证时间模拟。见 [实测结果](../scripts/verify/agent-verification.txt)。
