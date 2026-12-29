-- =============================================================================
--  grab.lua —— 抢号原子预扣
-- -----------------------------------------------------------------------------
--  KEYS[1] = 库存 key      demo2:booking:{scheduleId}:stock   (String, 剩余号源)
--  KEYS[2] = 去重 key      demo2:booking:{scheduleId}:dedup   (Set, 已抢到的 userId)
--  ARGV[1] = userId
--  ARGV[2] = 去重集合 TTL（秒）
--
--  ★ 两个 key 里的 {} 是 Redis Cluster 的 hash tag（必须保留）：
--    集群模式下同一个脚本的多个 key 必须落在同一 slot，否则报 CROSSSLOT。
--
--  返回：
--     1  → 预扣成功
--     0  → 无库存（含"未预热"）
--    -1  → 重复请求（该用户已抢到该排期）
--
--  ★ 为什么整段必须是【一个】脚本：
--    Redis 单线程执行 Lua，脚本内的多条命令之间不会有其他客户端命令插入。
--    若把"判重/判库存/扣减"拆成三次网络往返，中间就会插进别人的请求 → 超卖。
-- =============================================================================

-- ① 先判重：命中直接返回 -1，绝不能先扣库存再判重（那样重复请求会白扣号）
if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
    return -1
end

-- ② 再判库存：key 不存在说明"尚未预热"，按无库存处理
--    —— 宁可少卖，不可错卖：预热缺失时放号出去就是线上事故
local stock = redis.call('GET', KEYS[1])
if not stock then
    return 0
end
if tonumber(stock) <= 0 then
    return 0
end

-- ③ 扣减 + 记去重 + 设 TTL：三步仍在同一脚本内，依然原子
--    先判后扣，保证 DECR 不会把库存扣成负数
redis.call('DECR', KEYS[1])
redis.call('SADD', KEYS[2], ARGV[1])
redis.call('EXPIRE', KEYS[2], tonumber(ARGV[2]))

return 1
