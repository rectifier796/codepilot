package com.codepilot.controller;

import com.codepilot.graph.CodePilotPipelineService;
import com.codepilot.graph.PipelineEvent;
import com.codepilot.model.PipelineRequest;
import com.codepilot.model.PipelineResponse;
import com.codepilot.model.PipelineResumeRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Exposes the end-to-end LangGraph4j-orchestrated CodePilot pipeline API,
 * including real-time SSE progress streaming and interactive clarification resume.
 */
@RestController
@RequestMapping("/api/v1/pipeline")
public class PipelineController {

    private static final long SSE_TIMEOUT_MS = 600_000L;

    private final CodePilotPipelineService pipelineService;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public PipelineController(CodePilotPipelineService pipelineService) {
        this.pipelineService = pipelineService;
    }

    @PostMapping("/run")
    public PipelineResponse run(@Valid @RequestBody PipelineRequest request) {
        return pipelineService.run(
                request.workspaceId(),
                request.requirement(),
                request.resolvedMaxFixAttempts()
        );
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@Valid @RequestBody PipelineRequest request, HttpServletResponse httpResponse) {
        prepareSseHeaders(httpResponse);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        sendEvent(emitter, PipelineEvent.of(
                "pipeline_started",
                "pipeline",
                "Starting LangGraph pipeline for workspace \"" + request.workspaceId().trim() + "\"...",
                Map.of("workspaceId", request.workspaceId().trim())));

        executor.submit(() -> executeAndClose(emitter, () -> pipelineService.run(
                request.workspaceId(),
                request.requirement(),
                request.resolvedMaxFixAttempts(),
                event -> sendEvent(emitter, event)
        )));

        return emitter;
    }

    @PostMapping("/resume")
    public PipelineResponse resume(@Valid @RequestBody PipelineResumeRequest request) {
        return pipelineService.resume(request.runId(), request.answer());
    }

    @PostMapping(value = "/resume/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter resumeStream(@Valid @RequestBody PipelineResumeRequest request, HttpServletResponse httpResponse) {
        prepareSseHeaders(httpResponse);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        sendEvent(emitter, PipelineEvent.of(
                "pipeline_started",
                "pipeline",
                "Resuming LangGraph pipeline with your clarification...",
                Map.of("runId", request.runId().trim())));

        executor.submit(() -> executeAndClose(emitter, () -> pipelineService.resume(
                request.runId(),
                request.answer(),
                event -> sendEvent(emitter, event)
        )));

        return emitter;
    }

    @GetMapping(value = "/graph", produces = MediaType.TEXT_PLAIN_VALUE)
    public String graph() {
        return pipelineService.getGraphDiagram();
    }

    private void executeAndClose(SseEmitter emitter, java.util.function.Supplier<PipelineResponse> task) {
        try {
            PipelineResponse result = task.get();
            sendEvent(emitter, PipelineEvent.of(
                    "pipeline_completed",
                    "pipeline",
                    "Pipeline finished with status " + result.pipelineStatus(),
                    Map.of("response", result)));
            emitter.complete();
        } catch (Exception ex) {
            sendEvent(emitter, PipelineEvent.of(
                    "pipeline_error",
                    "pipeline",
                    ex.getMessage() != null ? ex.getMessage() : "Pipeline execution failed.",
                    Map.of("error", ex.getClass().getSimpleName())));
            emitter.complete();
        }
    }

    private static void prepareSseHeaders(HttpServletResponse httpResponse) {
        httpResponse.setHeader("Cache-Control", "no-cache");
        httpResponse.setHeader("X-Accel-Buffering", "no");
    }

    private static void sendEvent(SseEmitter emitter, PipelineEvent event) {
        synchronized (emitter) {
            try {
                emitter.send(SseEmitter.event()
                        .name(event.type())
                        .data(event));
            } catch (IOException | IllegalStateException ignored) {
                // Client disconnected; ignore further writes.
            }
        }
    }
}
