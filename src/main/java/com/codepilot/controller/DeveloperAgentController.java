package com.codepilot.controller;

import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.service.DeveloperAgentService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/developer")
public class DeveloperAgentController {

    private final DeveloperAgentService developerAgentService;

    public DeveloperAgentController(DeveloperAgentService developerAgentService) {
        this.developerAgentService = developerAgentService;
    }

    @PostMapping("/implement")
    public DeveloperResponse implement(
            @Valid @RequestBody ArchitectResponse architectResponse,
            @RequestParam String workspaceId) {
        return developerAgentService.implement(architectResponse, workspaceId);
    }
}
