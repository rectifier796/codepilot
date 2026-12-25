package com.codepilot.controller;

import com.codepilot.model.TesterRequest;
import com.codepilot.model.TesterResponse;
import com.codepilot.service.TesterAgentService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tester")
public class TesterAgentController {

    private final TesterAgentService testerAgentService;

    public TesterAgentController(TesterAgentService testerAgentService) {
        this.testerAgentService = testerAgentService;
    }

    @PostMapping("/verify")
    public TesterResponse verify(
            @Valid @RequestBody TesterRequest request,
            @RequestParam String workspaceId) {
        return testerAgentService.verify(
                request.pmResponse(),
                request.architectResponse(),
                request.developerResponse(),
                workspaceId
        );
    }
}
