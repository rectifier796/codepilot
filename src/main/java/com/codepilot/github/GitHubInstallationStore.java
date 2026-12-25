package com.codepilot.github;

import com.codepilot.exception.GitHubAppException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Thread-safe JSON store for GitHub App user-to-installation bindings, selected repositories,
 * workspace ownership metadata, and short-lived OAuth CSRF states.
 * Stored outside {@code workspace/} so AI agents can never access this metadata.
 * Never stores private keys, JWTs, client secrets, or installation access tokens.
 */
@Service
public class GitHubInstallationStore {

    private final Path stateFile;
    private final ObjectMapper objectMapper;
    private final Object lock = new Object();

    private Map<String, UserConnection> connections = new LinkedHashMap<>();
    private Map<String, Set<String>> selectedReposByUser = new LinkedHashMap<>();
    private Map<String, WorkspaceBinding> workspaceBindings = new LinkedHashMap<>();
    private Map<String, PendingAuthState> pendingStates = new LinkedHashMap<>();

    @Autowired
    public GitHubInstallationStore(GitHubAppProperties properties, ObjectMapper objectMapper) {
        this(Path.of(properties.stateFilePath()).toAbsolutePath().normalize(), objectMapper);
    }

    GitHubInstallationStore(Path stateFile, ObjectMapper objectMapper) {
        this.stateFile = stateFile.toAbsolutePath().normalize();
        this.objectMapper = objectMapper;
        loadFromDisk();
    }

    public void savePendingState(String state, String userId, Instant expiresAt) {
        synchronized (lock) {
            pruneExpiredStates(Instant.now());
            pendingStates.put(state, new PendingAuthState(userId, expiresAt.toString()));
            persistToDisk();
        }
    }

    public Optional<PendingAuthState> consumePendingState(String state, Instant now) {
        if (state == null || state.isBlank()) {
            return Optional.empty();
        }
        synchronized (lock) {
            pruneExpiredStates(now);
            PendingAuthState removed = pendingStates.remove(state);
            persistToDisk();
            if (removed == null) {
                return Optional.empty();
            }
            if (removed.isExpiredAt(now)) {
                return Optional.empty();
            }
            return Optional.of(removed);
        }
    }

    public Optional<UserConnection> getUserConnection(String userId) {
        synchronized (lock) {
            UserConnection connection = connections.get(userId);
            if (connection == null) {
                return Optional.empty();
            }
            return Optional.of(new UserConnection(
                    connection.githubLogin(),
                    List.copyOf(connection.installations()),
                    connection.connectedAt()));
        }
    }

    public void bindInstallation(String userId, String githubLogin, InstallationRecord installation, Instant now) {
        synchronized (lock) {
            UserConnection existing = connections.get(userId);
            List<InstallationRecord> updated = new ArrayList<>();
            if (existing != null && existing.installations() != null) {
                for (InstallationRecord rec : existing.installations()) {
                    if (rec.installationId() != installation.installationId()) {
                        updated.add(rec);
                    }
                }
            }
            updated.add(installation);
            String resolvedLogin = (githubLogin != null && !githubLogin.isBlank())
                    ? githubLogin
                    : (existing != null && existing.githubLogin() != null && !existing.githubLogin().isBlank()
                            ? existing.githubLogin()
                            : installation.accountLogin());
            String connectedAt = existing != null && existing.connectedAt() != null
                    ? existing.connectedAt()
                    : now.toString();
            connections.put(userId, new UserConnection(resolvedLogin, updated, connectedAt));
            persistToDisk();
        }
    }

    public List<Long> removeUserConnection(String userId) {
        synchronized (lock) {
            UserConnection removed = connections.remove(userId);
            selectedReposByUser.remove(userId);
            persistToDisk();
            if (removed == null || removed.installations() == null) {
                return List.of();
            }
            Set<Long> stillReferenced = new LinkedHashSet<>();
            for (UserConnection other : connections.values()) {
                if (other.installations() != null) {
                    for (InstallationRecord rec : other.installations()) {
                        stillReferenced.add(rec.installationId());
                    }
                }
            }
            List<Long> orphaned = new ArrayList<>();
            for (InstallationRecord rec : removed.installations()) {
                if (!stillReferenced.contains(rec.installationId())) {
                    orphaned.add(rec.installationId());
                }
            }
            return orphaned;
        }
    }

    public Set<String> getSelectedRepositories(String userId) {
        synchronized (lock) {
            Set<String> repos = selectedReposByUser.get(userId);
            return repos == null ? Set.of() : Set.copyOf(repos);
        }
    }

    public void setSelectedRepositories(String userId, Set<String> normalizedRepoFullNames) {
        synchronized (lock) {
            Set<String> copy = new LinkedHashSet<>();
            for (String repo : normalizedRepoFullNames) {
                if (repo != null && !repo.isBlank()) {
                    copy.add(repo.trim().toLowerCase(Locale.ROOT));
                }
            }
            selectedReposByUser.put(userId, copy);
            persistToDisk();
        }
    }

    public void saveWorkspaceBinding(String workspaceId, WorkspaceBinding binding) {
        synchronized (lock) {
            workspaceBindings.put(workspaceId, binding);
            persistToDisk();
        }
    }

    public Optional<WorkspaceBinding> getWorkspaceBinding(String workspaceId) {
        synchronized (lock) {
            return Optional.ofNullable(workspaceBindings.get(workspaceId));
        }
    }

    public Map<String, WorkspaceBinding> listWorkspaceBindingsForUser(String userId) {
        synchronized (lock) {
            Map<String, WorkspaceBinding> result = new LinkedHashMap<>();
            workspaceBindings.forEach((workspaceId, binding) -> {
                if (binding != null && userId.equals(binding.userId())) {
                    result.put(workspaceId, binding);
                }
            });
            return result;
        }
    }

    public void reassignWorkspacesByLogin(String githubLogin, String newUserId) {
        if (githubLogin == null || githubLogin.isBlank() || newUserId == null || newUserId.isBlank()) {
            return;
        }
        synchronized (lock) {
            boolean changed = false;
            for (Map.Entry<String, WorkspaceBinding> entry : workspaceBindings.entrySet()) {
                WorkspaceBinding b = entry.getValue();
                if (b != null && b.ownerLogin() != null && b.ownerLogin().equalsIgnoreCase(githubLogin.trim())
                        && !newUserId.equals(b.userId())) {
                    entry.setValue(new WorkspaceBinding(
                            newUserId, b.installationId(), b.repoFullName(), b.defaultBranch(), b.createdAt(),
                            b.ownerLogin()));
                    changed = true;
                }
            }
            if (changed) {
                persistToDisk();
            }
        }
    }

    private void pruneExpiredStates(Instant now) {
        pendingStates.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue().isExpiredAt(now));
    }

    private void loadFromDisk() {
        synchronized (lock) {
            if (!Files.isRegularFile(stateFile)) {
                return;
            }
            try {
                PersistedState loaded = objectMapper.readValue(stateFile.toFile(), PersistedState.class);
                if (loaded != null) {
                    connections = loaded.connections() != null
                            ? new LinkedHashMap<>(loaded.connections()) : new LinkedHashMap<>();
                    selectedReposByUser = new LinkedHashMap<>();
                    if (loaded.selectedReposByUser() != null) {
                        loaded.selectedReposByUser().forEach((k, v) ->
                                selectedReposByUser.put(k, v != null ? new LinkedHashSet<>(v) : new LinkedHashSet<>()));
                    }
                    workspaceBindings = loaded.workspaceBindings() != null
                            ? new LinkedHashMap<>(loaded.workspaceBindings()) : new LinkedHashMap<>();
                    pendingStates = loaded.pendingStates() != null
                            ? new LinkedHashMap<>(loaded.pendingStates()) : new LinkedHashMap<>();
                }
            } catch (RuntimeException ex) {
                throw new GitHubAppException("Failed to load GitHub App state store.", ex);
            }
        }
    }

    private void persistToDisk() {
        try {
            Path parent = stateFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            PersistedState snapshot = new PersistedState(
                    connections, selectedReposByUser, workspaceBindings, pendingStates);
            Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            objectMapper.writeValue(tmp.toFile(), snapshot);
            Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            try {
                Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException inner) {
                throw new GitHubAppException("Failed to persist GitHub App state store.", inner);
            }
        }
    }

    public record InstallationRecord(long installationId, String accountLogin, String accountType) {
    }

    public record UserConnection(String githubLogin, List<InstallationRecord> installations, String connectedAt) {
    }

    public record WorkspaceBinding(
            String userId,
            long installationId,
            String repoFullName,
            String defaultBranch,
            String createdAt,
            String ownerLogin) {
        public WorkspaceBinding(
                String userId,
                long installationId,
                String repoFullName,
                String defaultBranch,
                String createdAt) {
            this(userId, installationId, repoFullName, defaultBranch, createdAt, null);
        }
    }

    public record PendingAuthState(String userId, String expiresAt) {
        boolean isExpiredAt(Instant now) {
            if (expiresAt == null || expiresAt.isBlank()) {
                return true;
            }
            try {
                return Instant.parse(expiresAt).isBefore(now);
            } catch (RuntimeException ex) {
                return true;
            }
        }
    }

    record PersistedState(
            Map<String, UserConnection> connections,
            Map<String, Set<String>> selectedReposByUser,
            Map<String, WorkspaceBinding> workspaceBindings,
            Map<String, PendingAuthState> pendingStates) {
    }
}
