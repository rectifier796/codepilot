package com.codepilot.controller;

import com.codepilot.model.WorkspaceRequest;
import com.codepilot.model.WorkspaceResponse;
import com.codepilot.service.WorkspaceService;
import com.codepilot.tools.WorkspaceRepositoryTools.FileContent;
import com.codepilot.tools.WorkspaceRepositoryTools.RepositoryStructure;
import com.codepilot.tools.WorkspaceToolFactory;
import com.codepilot.tools.WorkspaceWriteTools.WriteResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/workspaces")
public class WorkspaceController {

    private final WorkspaceService workspaceService;
    private final WorkspaceToolFactory workspaceToolFactory;

    public WorkspaceController(WorkspaceService workspaceService, WorkspaceToolFactory workspaceToolFactory) {
        this.workspaceService = workspaceService;
        this.workspaceToolFactory = workspaceToolFactory;
    }

    @GetMapping
    public List<WorkspaceResponse> list() {
        return workspaceService.listWorkspaces();
    }

    @PostMapping
    public ResponseEntity<WorkspaceResponse> create(@Valid @RequestBody WorkspaceRequest request) {
        WorkspaceResponse response = workspaceService.create(request.name(), request.gitUrl());
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/register-local")
    public WorkspaceResponse registerLocal(@Valid @RequestBody RegisterLocalRequest request) {
        return workspaceService.registerLocalDirectory(request.path());
    }

    @GetMapping("/{workspaceId}/files")
    public RepositoryStructure listFiles(
            @PathVariable String workspaceId,
            @RequestParam(required = false) String subPath,
            @RequestParam(required = false, defaultValue = "10") Integer maxDepth) {
        return workspaceToolFactory.forWorkspace(workspaceId).getRepositoryStructure(subPath, maxDepth);
    }

    @GetMapping("/{workspaceId}/files/content")
    public FileContent readFile(
            @PathVariable String workspaceId,
            @RequestParam String path) {
        return workspaceToolFactory.forWorkspace(workspaceId).readFile(path);
    }

    @PutMapping("/{workspaceId}/files/content")
    public WriteResult saveFile(
            @PathVariable String workspaceId,
            @Valid @RequestBody SaveFileRequest request) {
        return workspaceToolFactory.developerToolsForWorkspace(workspaceId)
                .writeTools()
                .updateFile(request.path(), request.content());
    }

    public record SaveFileRequest(
            @NotBlank(message = "File path cannot be empty.") String path,
            @NotNull(message = "File content cannot be null.") String content) {
    }

    public record RegisterLocalRequest(
            @NotBlank(message = "Directory path cannot be empty.") String path) {
    }
}
