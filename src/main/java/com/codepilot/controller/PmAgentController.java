package com.codepilot.controller;

import com.codepilot.model.PmRequest;
import com.codepilot.model.PmResponse;
import com.codepilot.service.PmAgentService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/pm")
public class PmAgentController {

    private final PmAgentService pmAgentService;

    public PmAgentController(PmAgentService pmAgentService) {
        this.pmAgentService = pmAgentService;
    }

    @PostMapping("/refine")
    public PmResponse refine(@Valid @RequestBody PmRequest request) {
        return pmAgentService.refine(request.requirement(), request.workspaceId());
    }
}
