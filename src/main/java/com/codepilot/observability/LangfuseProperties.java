package com.codepilot.observability;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for exporting OpenTelemetry LLM and agent traces to Langfuse
 * via its native OTLP HTTP endpoint ({@code /api/public/otel/v1/traces}).
 * When {@code publicKey} or {@code secretKey} is blank, trace export stays safely disabled.
 */
@ConfigurationProperties(prefix = "codepilot.langfuse")
public record LangfuseProperties(
        boolean enabled,
        String baseUrl,
        String publicKey,
        String secretKey,
        String ingestionVersion
) {
    public LangfuseProperties {
        baseUrl = (baseUrl == null || baseUrl.isBlank())
                ? "https://cloud.langfuse.com"
                : baseUrl.trim().replaceAll("/+$", "");
        publicKey = publicKey == null ? "" : publicKey.trim();
        secretKey = secretKey == null ? "" : secretKey.trim();
        ingestionVersion = (ingestionVersion == null || ingestionVersion.isBlank())
                ? "4"
                : ingestionVersion.trim();
    }

    public boolean isConfigured() {
        return enabled && !publicKey.isEmpty() && !secretKey.isEmpty() && !baseUrl.isEmpty();
    }

    public String otlpTracesEndpoint() {
        return baseUrl + "/api/public/otel/v1/traces";
    }

    public boolean usesBearerProjectId() {
        return !publicKey.isEmpty() && !publicKey.startsWith("pk-lf-");
    }

    public String authHeaderValue() {
        if (usesBearerProjectId()) {
            return "Bearer " + secretKey;
        }
        return basicAuthHeader();
    }

    public String basicAuthHeader() {
        String credentials = publicKey + ":" + secretKey;
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }
}
