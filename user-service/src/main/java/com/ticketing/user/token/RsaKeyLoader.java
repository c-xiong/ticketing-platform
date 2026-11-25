package com.ticketing.user.token;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the signing key from a PEM file, so the same key survives restarts and is shared by
 * every instance. The public key is derived from the private key (an RSA CRT private key
 * contains the modulus and public exponent), so only one file has to be managed.
 */
public final class RsaKeyLoader {

    private static final Logger log = LoggerFactory.getLogger(RsaKeyLoader.class);
    private static final String BEGIN = "-----BEGIN PRIVATE KEY-----";
    private static final String END = "-----END PRIVATE KEY-----";

    private RsaKeyLoader() {
    }

    public static KeyPair loadOrGenerate(Path path, boolean generateIfMissing) {
        if (Files.exists(path)) {
            return read(path);
        }
        if (!generateIfMissing) {
            // Fail fast in production: silently generating a key would invalidate every token.
            throw new IllegalStateException("JWT signing key not found: " + path.toAbsolutePath());
        }
        KeyPair pair = generate();
        write(path, pair);
        log.warn("Generated a new JWT signing key at {} (development only)", path.toAbsolutePath());
        return pair;
    }

    static KeyPair read(Path path) {
        try {
            String base64 = Files.readString(path).replace(BEGIN, "").replace(END, "").replaceAll("\\s", "");
            KeyFactory factory = KeyFactory.getInstance("RSA");
            RSAPrivateCrtKey privateKey = (RSAPrivateCrtKey) factory.generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
            RSAPublicKey publicKey = (RSAPublicKey) factory.generatePublic(
                    new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
            return new KeyPair(publicKey, privateKey);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (GeneralSecurityException | ClassCastException e) {
            throw new IllegalStateException("Not a PKCS#8 RSA private key: " + path, e);
        }
    }

    static KeyPair generate() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void write(Path path, KeyPair pair) {
        String pem = BEGIN + "\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(pair.getPrivate().getEncoded())
                + "\n" + END + "\n";
        try {
            Path parent = path.toAbsolutePath().getParent();
            Files.createDirectories(parent);
            Files.writeString(path, pem);
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // non-POSIX file system (Windows): permissions are managed differently
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
