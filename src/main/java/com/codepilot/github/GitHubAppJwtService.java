package com.codepilot.github;

import com.codepilot.exception.GitHubAppException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Generates short-lived RS256 GitHub App JWTs strictly on the backend using Java standard
 * cryptography APIs. Supports both PKCS#8 and GitHub's default PKCS#1 RSA PEM formats.
 * Never logs, caches across requests, or exposes private keys or signed JWTs.
 */
@Service
public class GitHubAppJwtService {

    private static final long ISSUED_AT_SKEW_SECONDS = 60;
    private static final long JWT_LIFETIME_SECONDS = 540; // 9 minutes (GitHub maximum is 10 minutes)
    private static final String HEADER_JSON = "{\"alg\":\"RS256\",\"typ\":\"JWT\"}";

    // DER prefix wrapping a PKCS#1 RSAPrivateKey inside a PKCS#8 PrivateKeyInfo (OID rsaEncryption).
    private static final byte[] PKCS8_RSA_OID = new byte[]{
            0x02, 0x01, 0x00,                               // INTEGER 0 (version)
            0x30, 0x0d,                                     // SEQUENCE (AlgorithmIdentifier)
            0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86,
            (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01,            // OID 1.2.840.113549.1.1.1 (rsaEncryption)
            0x05, 0x00                                      // NULL
    };

    private final GitHubAppProperties properties;
    private final Clock clock;
    private volatile PrivateKey cachedPrivateKey;

    @Autowired
    public GitHubAppJwtService(GitHubAppProperties properties) {
        this(properties, Clock.systemUTC());
    }

    GitHubAppJwtService(GitHubAppProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Generates a fresh RS256 JWT signed by the configured GitHub App private key.
     */
    public String generateAppJwt() {
        if (properties.appId().isBlank()) {
            throw new GitHubAppException("GitHub App ID is not configured (set GITHUB_APP_ID).");
        }
        PrivateKey privateKey = getPrivateKey();
        return signJwt(properties.appId(), privateKey, clock.instant());
    }

    static String signJwt(String appId, PrivateKey privateKey, Instant now) {
        long iat = now.getEpochSecond() - ISSUED_AT_SKEW_SECONDS;
        long exp = now.getEpochSecond() + JWT_LIFETIME_SECONDS;
        String payloadJson = "{\"iat\":" + iat + ",\"exp\":" + exp + ",\"iss\":\"" + escapeJson(appId) + "\"}";

        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String unsigned = encoder.encodeToString(HEADER_JSON.getBytes(StandardCharsets.UTF_8))
                + "."
                + encoder.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));

        try {
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(privateKey);
            signer.update(unsigned.getBytes(StandardCharsets.UTF_8));
            String signature = encoder.encodeToString(signer.sign());
            return unsigned + "." + signature;
        } catch (GeneralSecurityException ex) {
            throw new GitHubAppException("Failed to sign GitHub App JWT.", ex);
        }
    }

    private PrivateKey getPrivateKey() {
        PrivateKey local = cachedPrivateKey;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (cachedPrivateKey == null) {
                String pem = loadPrivateKeyPem();
                cachedPrivateKey = parseRsaPrivateKey(pem);
            }
            return cachedPrivateKey;
        }
    }

    private String loadPrivateKeyPem() {
        if (!properties.privateKey().isBlank()) {
            return properties.privateKey().replace("\\n", "\n");
        }
        if (!properties.privateKeyPath().isBlank()) {
            Path path = Path.of(properties.privateKeyPath());
            if (!Files.isRegularFile(path)) {
                throw new GitHubAppException("GitHub App private key file not found at configured path.");
            }
            try {
                return Files.readString(path, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new GitHubAppException("Failed to read GitHub App private key file.", ex);
            }
        }
        throw new GitHubAppException(
                "GitHub App private key is not configured (set GITHUB_APP_PRIVATE_KEY or GITHUB_APP_PRIVATE_KEY_PATH).");
    }

    static PrivateKey parseRsaPrivateKey(String pem) {
        if (pem == null || pem.isBlank()) {
            throw new GitHubAppException("GitHub App private key PEM is empty.");
        }
        boolean isPkcs1 = pem.contains("BEGIN RSA PRIVATE KEY");
        String stripped = pem
                .replace("-----BEGIN RSA PRIVATE KEY-----", "")
                .replace("-----END RSA PRIVATE KEY-----", "")
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] rawDer;
        try {
            rawDer = Base64.getDecoder().decode(stripped);
        } catch (IllegalArgumentException ex) {
            throw new GitHubAppException("GitHub App private key is not valid Base64 PEM.", ex);
        }

        byte[] pkcs8Der = isPkcs1 ? wrapPkcs1InPkcs8(rawDer) : rawDer;
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8Der));
        } catch (GeneralSecurityException ex) {
            throw new GitHubAppException("Failed to parse GitHub App RSA private key.", ex);
        }
    }

    private static byte[] wrapPkcs1InPkcs8(byte[] pkcs1Bytes) {
        byte[] octetString = derWrap(0x04, pkcs1Bytes);
        ByteArrayOutputStream inner = new ByteArrayOutputStream(PKCS8_RSA_OID.length + octetString.length);
        inner.writeBytes(PKCS8_RSA_OID);
        inner.writeBytes(octetString);
        return derWrap(0x30, inner.toByteArray());
    }

    private static byte[] derWrap(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(0x81);
            out.write(len);
        } else if (len < 65_536) {
            out.write(0x82);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        } else {
            out.write(0x83);
            out.write((len >> 16) & 0xff);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        }
        out.writeBytes(content);
        return out.toByteArray();
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
