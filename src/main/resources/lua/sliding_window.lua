-- =============================================================================
--  sliding_window.lua —— ZSet 滑动窗口限流
-- -----------------------------------------------------------------------------
--  KEYS[1] = 限流 key            demo2:rl:{name}:{identity}
--  ARGV[1] = 当前时间戳(ms)
--  ARGV[2] = 窗口长度(ms)
--  ARGV[3] = 窗口内允许的最大次数
--  ARGV[4] = 本次请求的唯一 member（★ 必须唯一，见下）
--
--  返回：
--     0        → 放行
--     >0       → 拒绝，返回值 = 还需等待的毫秒数（可直接回给前端）
--
--  ★ 为什么整段必须原子：
--    "清理过期 + 计数 + 写入"三步若拆成多次网络往返，中间会插进别人的请求，
--    并发下计数就会错，限流形同虚设。Redis 单线程执行 Lua 天然没有这个窗口。
--
--  ★ 为什么 member 必须唯一（用 时间戳:随机数）：
--    ZSet 的 member 是唯一的。如果直接用 userId 当 member，
--    同一个用户第二次请求只会**更新已有 member 的 score**，集合大小永远是 1，
--    计数永远到不了阈值 —— 这就是个典型的"看起来限流、其实完全不生效"的实现。
-- =============================================================================

local now    = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local limit  = tonumber(ARGV[3])

-- ① 清掉窗口外的历史请求（score 落在 [0, now-window] 的全部移除）
redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window)

-- ② 统计当前窗口内的请求数
local count = redis.call('ZCARD', KEYS[1])

-- ③ 超限：算出还要等多久（最早那条滑出窗口的时刻 - 现在）
if count >= limit then
    local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
    local waitMs = 0
    if oldest[2] then
        waitMs = math.ceil(tonumber(oldest[2]) + window - now)
    end
    if waitMs < 1 then
        waitMs = 1
    end
    return waitMs
end

-- ④ 未超限：记录本次请求并续期，避免冷 key 常驻
redis.call('ZADD', KEYS[1], now, ARGV[4])
redis.call('PEXPIRE', KEYS[1], window)

return 0
