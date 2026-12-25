package com.codepilot.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codepilot.exception.GitHubAppException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class GitHubAppJwtServiceTest {

    private static KeyPair keyPair;
    private static String pkcs8Pem;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant FIXED_NOW = Instant.parse("2026-06-01T12:00:00Z");

    @BeforeAll
    static void generateKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
        pkcs8Pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8))
                        .encodeToString(keyPair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }

    @Test
    void signsValidRs256JwtWithExpectedClaims() throws Exception {
        GitHubAppProperties props = new GitHubAppProperties(
                true, "123456", "codepilot-app", pkcs8Pem, "", "", "",
                "https://api.github.com", "", "http://localhost:5173", "data/state.json");
        GitHubAppJwtService service = new GitHubAppJwtService(props, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

        String jwt = service.generateAppJwt();
        String[] parts = jwt.split("\\.");
        assertThat(parts).hasSize(3);

        // Verify RS256 signature with matching public key
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(keyPair.getPublic());
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
        byte[] sig = Base64.getUrlDecoder().decode(parts[2]);
        assertThat(verifier.verify(sig)).isTrue();

        JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
        assertThat(header.get("alg").asText()).isEqualTo("RS256");
        assertThat(header.get("typ").asText()).isEqualTo("JWT");

        JsonNode payload = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertThat(payload.get("iss").asText()).isEqualTo("123456");
        assertThat(payload.get("iat").asLong()).isEqualTo(FIXED_NOW.getEpochSecond() - 60);
        assertThat(payload.get("exp").asLong()).isEqualTo(FIXED_NOW.getEpochSecond() + 540);
    }

    @Test
    void loadsPkcs8KeyFromFilePath(@TempDir Path tempDir) throws Exception {
        Path keyFile = tempDir.resolve("app.pem");
        Files.writeString(keyFile, pkcs8Pem, StandardCharsets.UTF_8);

        GitHubAppProperties props = new GitHubAppProperties(
                true, "98765", "codepilot-app", "", keyFile.toString(), "", "",
                "https://api.github.com", "", "http://localhost:5173", "data/state.json");
        GitHubAppJwtService service = new GitHubAppJwtService(props, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

        assertThat(service.generateAppJwt().split("\\.")).hasSize(3);
    }

    @Test
    void parsesPkcs1RsaPrivateKeyWrappedInsidePkcs8() {
        // Extract inner PKCS#1 OCTET STRING bytes from our generated PKCS#8 DER
        byte[] pkcs8 = keyPair.getPrivate().getEncoded();
        byte[] pkcs1 = extractPkcs1FromPkcs8(pkcs8);
        String pkcs1Pem = "-----BEGIN RSA PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(pkcs1)
                + "\n-----END RSA PRIVATE KEY-----\n";

        assertThat(GitHubAppJwtService.parseRsaPrivateKey(pkcs1Pem)).isNotNull();
    }

    @Test
    void rejectsMissingConfiguration() {
        GitHubAppProperties missingAppId = new GitHubAppProperties(
                true, "", "", pkcs8Pem, "", "", "",
                "https://api.github.com", "", "http://localhost:5173", "data/state.json");
        assertThatThrownBy(() -> new GitHubAppJwtService(missingAppId).generateAppJwt())
                .isInstanceOf(GitHubAppException.class)
                .hasMessageContaining("GITHUB_APP_ID");

        GitHubAppProperties missingKey = new GitHubAppProperties(
                true, "123", "", "", "", "", "",
                "https://api.github.com", "", "http://localhost:5173", "data/state.json");
        assertThatThrownBy(() -> new GitHubAppJwtService(missingKey).generateAppJwt())
                .isInstanceOf(GitHubAppException.class)
                .hasMessageContaining("GITHUB_APP_PRIVATE_KEY");
    }

    private static byte[] extractPkcs1FromPkcs8(byte[] pkcs8) {
        // Minimal ASN.1 walker for PrivateKeyInfo -> PrivateKey OCTET STRING (tag 0x04)
        int i = 0;
        if (pkcs8[i++] != 0x30) throw new IllegalStateException("Expected SEQUENCE");
        i += readLenByteCount(pkcs8, i);
        // version INTEGER
        if (pkcs8[i++] != 0x02) throw new IllegalStateException("Expected INTEGER");
        i += 1 + (pkcs8[i] & 0xff);
        // AlgorithmIdentifier SEQUENCE
        if (pkcs8[i++] != 0x30) throw new IllegalStateException("Expected AlgorithmIdentifier");
        int algLen = readLen(pkcs8, i);
        i += readLenByteCount(pkcs8, i) + algLen;
        // PrivateKey OCTET STRING
        if (pkcs8[i++] != 0x04) throw new IllegalStateException("Expected OCTET STRING");
        int keyLen = readLen(pkcs8, i);
        i += readLenByteCount(pkcs8, i);
        byte[] result = new byte[keyLen];
        System.arraycopy(pkcs8, i, result, 0, keyLen);
        return result;
    }

    private static int readLenByteCount(byte[] der, int pos) {
        int b = der[pos] & 0xff;
        return (b < 128) ? 1 : 1 + (b & 0x7f);
    }

    private static int readLen(byte[] der, int pos) {
        int b = der[pos] & 0xff;
        if (b < 128) return b;
        int count = b & 0x7f;
        int len = 0;
        for (int k = 1; k <= count; k++) {
            len = (len << 8) | (der[pos + k] & 0xff);
        }
        return len;
    }
}
