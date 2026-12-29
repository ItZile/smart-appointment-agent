-- 一份短期排期快照。首次初始化用 HSETNX 语义，不能覆盖在途凭证。
-- ARGV: 动作、用户、请求键、预生成单号、初始余量
local key = KEYS[1]
local op = ARGV[1]
local field = 'u:' .. ARGV[2]
local current = redis.call('HGET', key, field)
if op == 'release' or op == 'invalidate' then
    -- 旧任务、重复补偿及快照重建前的令牌都不能归还新单。
    if not current or string.sub(current, -33) ~= '|' .. ARGV[4] then return 0 end
    if op == 'invalidate' then return redis.call('DEL', key) end
    redis.call('HDEL', key, field)
    redis.call('HINCRBY', key, 'left', 1)
    return 1
end
if redis.call('HEXISTS', key, 'left') == 0 then
    if ARGV[5] == '' then return -2 end
    redis.call('HSET', key, 'left', ARGV[5])
    redis.call('EXPIRE', key, 30)
end
if op == 'warm' then return 0 end
if current then return -1 end
if tonumber(redis.call('HGET', key, 'left')) <= 0 then return 0 end
redis.call('HINCRBY', key, 'left', -1)
redis.call('HSET', key, field, ARGV[3] .. '|' .. ARGV[4])
return 1
