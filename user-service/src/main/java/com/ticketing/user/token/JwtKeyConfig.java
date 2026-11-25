package com.ticketing.user.token;

import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.ticketing.common.security.JwtProperties;
import com.ticketing.common.security.JwtSupport;

/**
 * user-service is the only holder of the private key. It signs tokens with it (JwtEncoder) and
 * publishes the public half at /.well-known/jwks.json for every other service.
 */
@Configuration(proxyBeanMethods = false)
class JwtKeyConfig {

    /** The key pair as a JWK. Its "kid" is the RFC 7638 thumbprint, so it changes iff the key changes. */
    @Bean
    RSAKey signingKey(AuthProperties props) throws JOSEException {
        KeyPair pair = RsaKeyLoader.loadOrGenerate(props.privateKeyPath(), props.generateKeyIfMissing());
        RSAKey key = new RSAKey.Builder((RSAPublicKey) pair.getPublic())
                .privateKey((RSAPrivateKey) pair.getPrivate())
                .build();
        return new RSAKey.Builder(key).keyID(key.computeThumbprint().toString()).build();
    }

    @Bean
    JwtEncoder jwtEncoder(RSAKey signingKey) {
        return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(signingKey)));
    }

    /** For this service's own protected endpoints: verify locally with the public key, no HTTP call. */
    @Bean
    JwtDecoder jwtDecoder(RSAKey signingKey, JwtProperties jwtProps) throws JOSEException {
        return JwtSupport.withValidators(
                NimbusJwtDecoder.withPublicKey(signingKey.toRSAPublicKey()).build(), jwtProps);
    }
}
