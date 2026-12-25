package com.codepilot.tools;

import com.codepilot.service.WorkspaceService;
import java.nio.file.Path;
import org.springframework.stereotype.Component;

/**
 * Creates workspace-scoped {@link WorkspaceRepositoryTools} instances bound to a validated workspace directory.
 */
@Component
public class WorkspaceToolFactory {

    private final WorkspaceService workspaceService;

    public WorkspaceToolFactory(WorkspaceService workspaceService) {
        this.workspaceService = workspaceService;
    }

    /**
     * Resolves the given workspace ID and returns read-only code-intelligence tools
     * sandboxed to that workspace (suitable for PM and Tech Architect agents).
     *
     * @param workspaceId workspace directory name under the configured root path
     * @return read-only tools bound to the resolved workspace
     */
    public WorkspaceRepositoryTools forWorkspace(String workspaceId) {
        Path workspaceDir = workspaceService.resolveWorkspace(workspaceId);
        return new WorkspaceRepositoryTools(workspaceDir);
    }

    /**
     * Resolves the given workspace ID and returns read-only, write/Git, and verification tools
     * sandboxed to that workspace. Reserved exclusively for the Developer Agent.
     *
     * @param workspaceId workspace directory name under the configured root path
     * @return full Developer Agent tool bundle bound to the resolved workspace
     */
    public DeveloperWorkspaceTools developerToolsForWorkspace(String workspaceId) {
        Path workspaceDir = workspaceService.resolveWorkspace(workspaceId);
        return new DeveloperWorkspaceTools(
                workspaceDir,
                new WorkspaceRepositoryTools(workspaceDir),
                new WorkspaceWriteTools(workspaceDir),
                new WorkspaceVerificationTools(workspaceDir));
    }

    /**
     * Resolves the given workspace ID and returns read-only, write/Git, and verification tools
     * for the Tester Agent (independent test creation, coverage review, and full suite execution).
     */
    public DeveloperWorkspaceTools testerToolsForWorkspace(String workspaceId) {
        return developerToolsForWorkspace(workspaceId);
    }

    /**
     * Combined tool set granted only to the Developer Agent.
     */
    public record DeveloperWorkspaceTools(
            Path workspaceDir,
            WorkspaceRepositoryTools readTools,
            WorkspaceWriteTools writeTools,
            WorkspaceVerificationTools verificationTools) {
    }
}
