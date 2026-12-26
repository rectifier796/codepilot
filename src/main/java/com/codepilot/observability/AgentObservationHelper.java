package com.codepilot.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.util.function.Supplier;

/**
 * Creates nested Micrometer observations (exported as OpenTelemetry spans to Langfuse) for the
 * overall CodePilot pipeline trace and each LangGraph4j agent node.
 * Safely degrades to a no-op when no {@link ObservationRegistry} is configured.
 */
public final class AgentObservationHelper {

    private AgentObservationHelper() {
    }

    public static <T> T observePipeline(
            ObservationRegistry registry,
            String runId,
            String workspaceId,
            String requirement,
            Supplier<T> action) {
        if (registry == null || registry == ObservationRegistry.NOOP) {
            return action.get();
        }
        Observation observation = Observation.createNotStarted("codepilot.pipeline", registry)
                .contextualName("codepilot-pipeline")
                .lowCardinalityKeyValue("langfuse.trace.name", "codepilot-pipeline")
                .lowCardinalityKeyValue("langfuse.observation.type", "chain")
                .highCardinalityKeyValue("langfuse.session.id", safe(workspaceId))
                .highCardinalityKeyValue("codepilot.run.id", safe(runId))
                .highCardinalityKeyValue("codepilot.workspace.id", safe(workspaceId))
                .highCardinalityKeyValue("langfuse.observation.input", truncate(requirement, 2000));

        return observation.observe(action);
    }

    public static <T> T observeNode(
            ObservationRegistry registry,
            String nodeName,
            String workspaceId,
            String observationType,
            Supplier<T> action) {
        if (registry == null || registry == ObservationRegistry.NOOP) {
            return action.get();
        }
        Observation observation = Observation.createNotStarted("codepilot.node." + nodeName, registry)
                .contextualName(nodeName)
                .lowCardinalityKeyValue("langfuse.observation.type", safe(observationType))
                .lowCardinalityKeyValue("codepilot.node", safe(nodeName))
                .highCardinalityKeyValue("codepilot.workspace.id", safe(workspaceId));

        return observation.observe(action);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }
}
