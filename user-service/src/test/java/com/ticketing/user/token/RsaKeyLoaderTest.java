package com.ticketing.user.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Plain unit test (no Spring, no Docker): runs in the `test` phase. */
class RsaKeyLoaderTest {

    @TempDir
    Path dir;

    @Test
    void generatedKeyIsWrittenAndReloadedUnchanged() throws Exception {
        Path file = dir.resolve("keys/jwt.pem");

        KeyPair first = RsaKeyLoader.loadOrGenerate(file, true);
        KeyPair second = RsaKeyLoader.loadOrGenerate(file, true);

        assertThat(Files.readString(file)).startsWith("-----BEGIN PRIVATE KEY-----");
        assertThat(second.getPrivate().getEncoded()).isEqualTo(first.getPrivate().getEncoded());
        assertThat(second.getPublic().getEncoded()).isEqualTo(first.getPublic().getEncoded());
    }

    @Test
    void missingKeyFailsFastWhenGenerationIsOff() {
        assertThatThrownBy(() -> RsaKeyLoader.loadOrGenerate(dir.resolve("absent.pem"), false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT signing key not found");
    }
}
