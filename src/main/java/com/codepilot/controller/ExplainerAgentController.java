package com.codepilot.controller;

import com.codepilot.model.ExplainerResponse;
import com.codepilot.service.ExplainerAgentService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes the standalone read-only Project Explainer Agent directly without entering the SDLC pipeline.
 */
@RestController
@RequestMapping("/api/v1/explainer")
public class ExplainerAgentController {

    private final ExplainerAgentService explainerAgentService;

    public ExplainerAgentController(ExplainerAgentService explainerAgentService) {
        this.explainerAgentService = explainerAgentService;
    }

    @PostMapping("/ask")
    public ExplainerResponse ask(
            @Valid @RequestBody ExplainerRequest request,
            @RequestParam String workspaceId) {
        return explainerAgentService.explain(request.question(), workspaceId);
    }

    public record ExplainerRequest(@NotBlank(message = "Question cannot be empty.") String question) {
    }
}
