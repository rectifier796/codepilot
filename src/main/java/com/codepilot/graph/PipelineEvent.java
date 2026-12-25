package com.codepilot.graph;

import java.time.Instant;
import java.util.Map;

/**
 * Structured real-time event streamed over SSE during a LangGraph4j pipeline execution.
 */
public record PipelineEvent(
        String type,
        String node,
        String message,
        Map<String, Object> data,
        Instant timestamp
) {
    public static PipelineEvent of(String type, String node, String message) {
        return new PipelineEvent(type, node, message, Map.of(), Instant.now());
    }

    public static PipelineEvent of(String type, String node, String message, Map<String, Object> data) {
        return new PipelineEvent(type, node, message, data != null ? data : Map.of(), Instant.now());
    }
}
