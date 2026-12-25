package com.codepilot.graph;

import java.util.Map;
import java.util.function.Consumer;

/**
 * Thread-scoped event hook allowing LangGraph4j nodes and Spring AI workspace tools
 * to publish live progress events without coupling tool signatures to SSE emitters.
 * When no listener is bound (e.g., synchronous REST calls), emissions are no-ops.
 */
public final class PipelineEventBus {

    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    private PipelineEventBus() {
    }

    /**
     * Binds an event consumer and active node name to the current thread until closed.
     */
    public static Scope bind(Consumer<PipelineEvent> listener, String node) {
        if (listener == null) {
            return () -> {};
        }
        Context previous = CURRENT.get();
        CURRENT.set(new Context(listener, node));
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    public static void emit(PipelineEvent event) {
        Context ctx = CURRENT.get();
        if (ctx != null && event != null) {
            try {
                ctx.listener().accept(event);
            } catch (Exception ignored) {
                // Client disconnects must not crash active pipeline work.
            }
        }
    }

    public static void emitTool(String tool, String detail) {
        Context ctx = CURRENT.get();
        if (ctx != null) {
            emit(PipelineEvent.of(
                    "tool_call",
                    ctx.node(),
                    detail == null || detail.isBlank() ? tool : tool + ": " + detail,
                    Map.of("tool", tool, "detail", detail == null ? "" : detail)));
        }
    }

    public static void emitFileChanged(String path, String action) {
        Context ctx = CURRENT.get();
        if (ctx != null) {
            emit(PipelineEvent.of(
                    "file_changed",
                    ctx.node(),
                    action + " " + path,
                    Map.of("path", path == null ? "" : path, "action", action == null ? "" : action)));
        }
    }

    private record Context(Consumer<PipelineEvent> listener, String node) {
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
