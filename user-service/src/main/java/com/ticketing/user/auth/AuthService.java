package com.ticketing.user.auth;

import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.common.web.ConflictException;
import com.ticketing.user.auth.RefreshTokenStore.IssuedRefreshToken;
import com.ticketing.user.auth.RefreshTokenStore.RotationResult;
import com.ticketing.user.token.AccessTokenIssuer;
import com.ticketing.user.token.AccessTokenIssuer.IssuedToken;
import com.ticketing.user.user.Role;
import com.ticketing.user.user.User;
import com.ticketing.user.user.UserRepository;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final AccessTokenIssuer accessTokens;
    private final RefreshTokenStore refreshTokens;
    /** Compared against when the email is unknown, so both failure paths take the same time. */
    private final String dummyHash;

    AuthService(UserRepository users, PasswordEncoder passwordEncoder,
                AccessTokenIssuer accessTokens, RefreshTokenStore refreshTokens) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.accessTokens = accessTokens;
        this.refreshTokens = refreshTokens;
        this.dummyHash = passwordEncoder.encode("dummy-password-for-timing");
    }

    /**
     * No "if (existsByEmail) throw" check first: two concurrent requests could both pass it.
     * The UNIQUE constraint on users.email is the real guard; we translate its violation to 409.
     */
    @Transactional
    public User register(String email, String rawPassword) {
        try {
            return users.saveAndFlush(new User(normalize(email), passwordEncoder.encode(rawPassword), Role.USER));
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("Email is already registered");
        }
    }

    public LoginResult login(String email, String rawPassword) {
        User user = users.findByEmail(normalize(email)).orElse(null);
        // Same message and (roughly) same time whether the email or the password is wrong,
        // so an attacker cannot use login to find out which emails are registered.
        String hash = user != null ? user.getPasswordHash() : dummyHash;
        boolean passwordMatches = passwordEncoder.matches(rawPassword, hash);
        if (user == null || !passwordMatches) {
            throw new BadCredentialsException("Invalid email or password");
        }
        return new LoginResult(accessTokens.issue(user), refreshTokens.create(user.getId()));
    }

    public LoginResult refresh(String refreshToken) {
        RotationResult result = refreshTokens.rotate(refreshToken);
        switch (result.outcome()) {
            case INVALID -> throw new InvalidRefreshTokenException("Refresh token is invalid or expired");
            case REUSED -> {
                // An old token came back: either it was stolen, or a client retried with a stale copy.
                // We cannot tell which, so the whole session is already revoked; the user logs in again.
                log.warn("Refresh token reuse detected; session revoked");
                throw new InvalidRefreshTokenException("Refresh token was already used; please log in again");
            }
            case ROTATED -> { }
        }
        // Reload the user, so a role change or a deleted account takes effect at the next refresh.
        User user = users.findById(result.userId())
                .orElseThrow(() -> new InvalidRefreshTokenException("Account no longer exists"));
        return new LoginResult(accessTokens.issue(user), result.newToken());
    }

    public void logout(String refreshToken) {
        refreshTokens.revoke(refreshToken);
    }

    private static String normalize(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    public record LoginResult(IssuedToken accessToken, IssuedRefreshToken refreshToken) {
    }
}
