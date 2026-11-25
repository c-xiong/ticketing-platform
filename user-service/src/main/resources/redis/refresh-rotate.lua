-- Exchange a refresh token for a new one (rotation), detecting reuse.
-- KEYS[1] = auth:refresh:{familyId}
-- ARGV[1] = SHA-256 of the presented token, ARGV[2] = SHA-256 of the new token
-- Returns {0}                       session unknown: expired or logged out
--         {-1}                      reuse of an old token: the whole session is revoked
--         {1, userId, remainingMs}  success
-- Redis runs a script without interleaving other commands, so two concurrent refreshes with the
-- same token cannot both succeed: the second one sees a different "current" and counts as reuse.
local current = redis.call('HGET', KEYS[1], 'current')
if not current then
  return {0}
end
if current ~= ARGV[1] then
  redis.call('DEL', KEYS[1])
  return {-1}
end
redis.call('HSET', KEYS[1], 'current', ARGV[2])   -- HSET keeps the key's TTL: the session does not grow
return {1, redis.call('HGET', KEYS[1], 'userId'), redis.call('PTTL', KEYS[1])}
