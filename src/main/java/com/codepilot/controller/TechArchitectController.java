package com.codepilot.controller;

import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.PmResponse;
import com.codepilot.service.TechArchitectService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/architect")
public class TechArchitectController {

    private final TechArchitectService techArchitectService;

    public TechArchitectController(TechArchitectService techArchitectService) {
        this.techArchitectService = techArchitectService;
    }

    @PostMapping("/design")
    public ArchitectResponse design(
            @Valid @RequestBody PmResponse pmResponse,
            @RequestParam String workspaceId) {
        return techArchitectService.design(pmResponse, workspaceId);
    }
}
