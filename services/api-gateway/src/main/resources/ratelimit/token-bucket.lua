-- Token bucket, evaluated atomically inside Redis (one script runs at a time), so every gateway
-- replica shares the same bucket for the same key.
--
-- KEYS[1]  bucket key (a hash with fields tokens and ts)
-- ARGV[1]  capacity (burst size, tokens)
-- ARGV[2]  refill rate (tokens per second)
--
-- Returns {allowed (1 or 0), whole tokens left, milliseconds until one token is available}.
-- Time comes from the Redis server clock, so replicas with skewed clocks still agree.
local capacity = tonumber(ARGV[1])
local rate = tonumber(ARGV[2])
local t = redis.call('TIME')
-- Milliseconds: 13 digits, exact in tostring (Lua 5.1 prints 14 significant digits; microseconds
-- would be rounded).
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local state = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(state[1])
local ts = tonumber(state[2])
if tokens == nil or ts == nil then
  tokens = capacity
  ts = now
end

tokens = math.min(capacity, tokens + math.max(0, now - ts) * rate / 1000)

local allowed = 0
local retry_ms = 0
if tokens >= 1 then
  tokens = tokens - 1
  allowed = 1
else
  retry_ms = math.ceil((1 - tokens) * 1000 / rate)
end

redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))
-- A bucket left alone refills completely; after that it carries no information, so it expires.
redis.call('PEXPIRE', KEYS[1], math.ceil(capacity * 1000 / rate) + 1000)
return {allowed, math.floor(tokens), retry_ms}
