package com.codepilot.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.codepilot.observability.LangfuseTracingConfig.LangfuseConfiguredCondition;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.mock.env.MockEnvironment;

class LangfuseTracingConfigTest {

    @Test
    void buildsEndpointAndBasicAuthHeaderAndHandlesDefaults() {
        LangfuseProperties props = new LangfuseProperties(
                true, "https://cloud.langfuse.com/", "pk-lf-test", "sk-lf-secret", "");

        assertThat(props.isConfigured()).isTrue();
        assertThat(props.otlpTracesEndpoint()).isEqualTo("https://cloud.langfuse.com/api/public/otel/v1/traces");
        assertThat(props.ingestionVersion()).isEqualTo("4");

        String expected = "Basic " + Base64.getEncoder()
                .encodeToString("pk-lf-test:sk-lf-secret".getBytes(StandardCharsets.UTF_8));
        assertThat(props.basicAuthHeader()).isEqualTo(expected);

        LangfuseProperties bearerProps = new LangfuseProperties(
                true, "https://us.cloud.langfuse.com", "cmy49vv4c01fvad0e55vyrjh8", "sk-lf-secret", "4");
        assertThat(bearerProps.usesBearerProjectId()).isTrue();
        assertThat(bearerProps.authHeaderValue()).isEqualTo("Bearer sk-lf-secret");
        assertThat(bearerProps.otlpTracesEndpoint()).isEqualTo("https://us.cloud.langfuse.com/api/public/otel/v1/traces");

        LangfuseProperties unconfigured = new LangfuseProperties(true, "", "", "", "4");
        assertThat(unconfigured.isConfigured()).isFalse();
        assertThat(unconfigured.baseUrl()).isEqualTo("https://cloud.langfuse.com");
    }

    @Test
    void conditionMatchesOnlyWhenEnabledAndBothKeysArePresent() {
        LangfuseConfiguredCondition condition = new LangfuseConfiguredCondition();

        ConditionContext emptyCtx = mockContext(new MockEnvironment());
        assertThat(condition.matches(emptyCtx, null)).isFalse();

        ConditionContext partialCtx = mockContext(new MockEnvironment()
                .withProperty("codepilot.langfuse.public-key", "pk-lf-123"));
        assertThat(condition.matches(partialCtx, null)).isFalse();

        ConditionContext disabledCtx = mockContext(new MockEnvironment()
                .withProperty("codepilot.langfuse.enabled", "false")
                .withProperty("codepilot.langfuse.public-key", "pk-lf-123")
                .withProperty("codepilot.langfuse.secret-key", "sk-lf-456"));
        assertThat(condition.matches(disabledCtx, null)).isFalse();

        ConditionContext readyCtx = mockContext(new MockEnvironment()
                .withProperty("codepilot.langfuse.enabled", "true")
                .withProperty("codepilot.langfuse.public-key", "pk-lf-123")
                .withProperty("codepilot.langfuse.secret-key", "sk-lf-456"));
        assertThat(condition.matches(readyCtx, null)).isTrue();
    }

    @Test
    void recordsPipelineAndNodeObservationsWithLangfuseAttributes() {
        List<Observation.Context> recorded = new ArrayList<>();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }

            @Override
            public void onStop(Observation.Context context) {
                recorded.add(context);
            }
        });

        String result = AgentObservationHelper.observePipeline(
                registry, "run-1", "demo-ws", "Add multiply endpoint",
                () -> AgentObservationHelper.observeNode(
                        registry, "pm_agent", "demo-ws", "agent", () -> "ok"));

        assertThat(result).isEqualTo("ok");
        assertThat(recorded).hasSize(2);

        Observation.Context nodeCtx = recorded.get(0);
        assertThat(nodeCtx.getName()).isEqualTo("codepilot.node.pm_agent");
        assertThat(nodeCtx.getLowCardinalityKeyValue("langfuse.observation.type").getValue()).isEqualTo("agent");
        assertThat(nodeCtx.getLowCardinalityKeyValue("codepilot.node").getValue()).isEqualTo("pm_agent");

        Observation.Context pipelineCtx = recorded.get(1);
        assertThat(pipelineCtx.getName()).isEqualTo("codepilot.pipeline");
        assertThat(pipelineCtx.getLowCardinalityKeyValue("langfuse.trace.name").getValue()).isEqualTo("codepilot-pipeline");
        assertThat(pipelineCtx.getLowCardinalityKeyValue("langfuse.observation.type").getValue()).isEqualTo("chain");
        assertThat(pipelineCtx.getHighCardinalityKeyValue("langfuse.session.id").getValue()).isEqualTo("demo-ws");
        assertThat(pipelineCtx.getHighCardinalityKeyValue("codepilot.run.id").getValue()).isEqualTo("run-1");

        // No-op registry must safely run action without error
        assertThat(AgentObservationHelper.observePipeline(
                ObservationRegistry.NOOP, "r", "w", "q", () -> 42)).isEqualTo(42);
    }

    private static ConditionContext mockContext(MockEnvironment env) {
        ConditionContext ctx = mock(ConditionContext.class);
        when(ctx.getEnvironment()).thenReturn(env);
        return ctx;
    }
}
