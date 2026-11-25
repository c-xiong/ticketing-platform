-- Log out: end the session, but only if the caller holds the current token.
-- KEYS[1] = auth:refresh:{familyId}, ARGV[1] = SHA-256 of the presented token
if redis.call('HGET', KEYS[1], 'current') == ARGV[1] then
  return redis.call('DEL', KEYS[1])
end
return 0
