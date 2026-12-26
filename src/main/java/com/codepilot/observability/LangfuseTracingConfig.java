package com.codepilot.observability;

import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Registers an OTLP HTTP {@link SpanExporter} targeting Langfuse when Langfuse credentials
 * are configured. Stays completely inactive when keys are absent so local runs work cleanly
 * without monitoring credentials.
 */
@Configuration
public class LangfuseTracingConfig {

    private static final Logger LOG = LoggerFactory.getLogger(LangfuseTracingConfig.class);

    @Bean
    @Conditional(LangfuseConfiguredCondition.class)
    public SpanExporter langfuseSpanExporter(LangfuseProperties properties) {
        String endpoint = properties.otlpTracesEndpoint();
        LOG.info("Langfuse OpenTelemetry exporter enabled -> {} (ingestion v{})",
                endpoint, properties.ingestionVersion());
        var builder = OtlpHttpSpanExporter.builder()
                .setEndpoint(endpoint)
                .addHeader("Authorization", properties.authHeaderValue())
                .addHeader("x-langfuse-ingestion-version", properties.ingestionVersion())
                .setTimeout(Duration.ofSeconds(10));
        if (properties.usesBearerProjectId()) {
            builder.addHeader("langfuse-project-id", properties.publicKey());
        }
        return builder.build();
    }

    static final class LangfuseConfiguredCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Environment env = context.getEnvironment();
            boolean enabled = env.getProperty("codepilot.langfuse.enabled", Boolean.class, true);
            String publicKey = env.getProperty("codepilot.langfuse.public-key", "").trim();
            String secretKey = env.getProperty("codepilot.langfuse.secret-key", "").trim();
            return enabled && !publicKey.isEmpty() && !secretKey.isEmpty();
        }
    }
}
