-- Start a login session (a "refresh token family").
-- KEYS[1] = auth:refresh:{familyId}
-- ARGV[1] = userId, ARGV[2] = SHA-256 of the first refresh token, ARGV[3] = session lifetime in ms
-- HSET and PEXPIRE run together, so a key without an expiry can never be left behind.
redis.call('HSET', KEYS[1], 'userId', ARGV[1], 'current', ARGV[2])
redis.call('PEXPIRE', KEYS[1], ARGV[3])
return 1
