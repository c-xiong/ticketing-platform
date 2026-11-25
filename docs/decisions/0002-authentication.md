# ADR 0002: Authentication with RS256 access tokens and rotating refresh tokens

- **Status:** Accepted
- **Date:** 2026-11-25

## Context

Several services must know who is calling and with which role. Only user-service should handle passwords. Other services must be able to authorize requests without calling user-service on every request, and logging out must actually end a session.

## Decisions

### Access token: RS256-signed JWT, 15 minutes

user-service signs with an RSA private key and publishes the public key at `/.well-known/jwks.json`. Resource servers verify locally and check `exp`/`nbf`, `iss` and `aud`. Only RS256 is accepted, so the `alg` header is never trusted.

**Rejected: HS256 with a shared secret.** Every verifying service could also mint tokens, so one leaked secret would compromise all of them.

### Refresh token: opaque, server-side, rotated, in Redis

A refresh token is `{familyId}.{secret}`. Redis holds one hash per login session (`auth:refresh:{familyId}`) with the user id and the SHA-256 of the only currently valid secret. Its TTL is the session lifetime of 7 days, absolute.

On every refresh a Lua script atomically compares the presented hash with the current one and swaps in a new hash. Presenting a superseded token is treated as reuse and deletes the whole session. Logout deletes the session.

**Why Redis:** TTL-based expiry with no clean-up job, and atomic compare-and-swap through Lua.
**Rejected: PostgreSQL table.** It would have meant no new infrastructure and durable sessions, but needs scheduled clean-up and row locking for the same atomicity. Redis is needed later for caching anyway.
**Cost:** losing Redis data logs everyone out. Access tokens keep working until they expire, so in-flight usage is unaffected for up to 15 minutes.

### Browser storage

The access token is kept in memory only. The refresh token is sent only as an `HttpOnly; SameSite=Strict; Path=/api/auth` cookie (`Secure` outside local development). On page load the client calls `/api/auth/refresh` to restore the session. Concurrent 401s share one in-flight refresh, so rotation is not mistaken for reuse.

**Rejected: localStorage.** Any XSS would expose both tokens.

### CSRF

The Spring Security CSRF token is disabled. Business APIs authenticate with the `Authorization` header, which browsers never attach automatically. The only cookie is `SameSite=Strict` and scoped to `/api/auth`.

**Known limitation:** `/refresh` and `/logout` rely on SameSite rather than a CSRF token. A forged refresh cannot read the response, and a forged logout only logs the user out. An `Origin` check would add defence in depth.

### Signing key from a PEM file

The PKCS#8 private key is read from a configured path, and the public key is derived from it. In production a missing key fails startup. Generating a key silently would log everyone out on restart and give every instance a different key. The dev profile generates a key once under `~/.ticketing-dev/`. The `kid` is the RFC 7638 thumbprint, so a key change is visible to verifiers, which re-fetch the JWKS when they see an unknown `kid`.

### Shared rules in `common`

The issuer, audience and role mapping (`roles` claim to `ROLE_*` authorities), plus 401/403 as `ProblemDetail`, live in `common`, so services cannot drift apart. Errors from the security filter chain are forwarded to MVC's exception resolver, so they get the same body as every other error.

## Consequences

- An access token stays valid for up to 15 minutes after logout or a role change. A `jti` denylist could close this gap, at the cost of a Redis lookup per request.
- Rotating the signing key requires publishing old and new public keys side by side for at least one access-token lifetime. Today there is a single key.
- Not yet implemented: refresh idle timeout, an `Origin` check on the auth endpoints, explicit `typ: at+jwt`, and rate limiting on login.
- **Known issue:** browser tabs share the refresh cookie but not in-memory state, so two tabs that refresh at the same moment present the same token twice. The second request is treated as reuse and revokes the session, and a retry after a lost response has the same effect. Candidate fixes: serialize refresh across tabs with the Web Locks API, and/or accept the previous token for a few seconds after rotation (a grace period, which weakens reuse detection inside that window).
