package com.codepilot.github;

import com.codepilot.exception.GitHubAppException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Exchanges a short-lived GitHub App JWT for installation access tokens and caches them
 * in memory until shortly before expiration. Never logs or exposes token strings.
 */
@Service
public class GitHubInstallationTokenService {

    private static final Logger LOG = LoggerFactory.getLogger(GitHubInstallationTokenService.class);
    private static final Duration REFRESH_MARGIN = Duration.ofMinutes(5);
    private static final Duration DEFAULT_TTL = Duration.ofMinutes(55);

    private final GitHubAppJwtService jwtService;
    private final TokenExchangeClient exchangeClient;
    private final Clock clock;
    private final ConcurrentHashMap<Long, TokenEntry> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Object> locks = new ConcurrentHashMap<>();

    @Autowired
    public GitHubInstallationTokenService(GitHubAppJwtService jwtService, GitHubAppProperties properties) {
        this(jwtService, defaultExchangeClient(properties.apiBaseUrl()), Clock.systemUTC());
    }

    GitHubInstallationTokenService(
            GitHubAppJwtService jwtService,
            TokenExchangeClient exchangeClient,
            Clock clock) {
        this.jwtService = jwtService;
        this.exchangeClient = exchangeClient;
        this.clock = clock;
    }

    /**
     * Returns a valid short-lived installation access token for the given installation ID,
     * refreshing automatically when within {@link #REFRESH_MARGIN} of expiration.
     */
    public String getInstallationToken(long installationId) {
        if (installationId <= 0) {
            throw new GitHubAppException("Invalid GitHub App installation ID.");
        }
        Instant now = clock.instant();
        TokenEntry cached = cache.get(installationId);
        if (isUsable(cached, now)) {
            return cached.token();
        }

        Object lock = locks.computeIfAbsent(installationId, ignored -> new Object());
        synchronized (lock) {
            now = clock.instant();
            cached = cache.get(installationId);
            if (isUsable(cached, now)) {
                return cached.token();
            }

            String appJwt = jwtService.generateAppJwt();
            TokenEntry fresh = exchangeClient.exchange(installationId, appJwt, now);
            if (fresh == null || fresh.token() == null || fresh.token().isBlank()) {
                throw new GitHubAppException(
                        "GitHub returned an empty installation access token for installation " + installationId + ".");
            }
            cache.put(installationId, fresh);
            LOG.debug("Refreshed GitHub installation access token for installationId={} expiresAt={}",
                    installationId, fresh.expiresAt());
            return fresh.token();
        }
    }

    /**
     * Removes any cached token for the specified installation ID.
     */
    public void evict(long installationId) {
        cache.remove(installationId);
    }

    /**
     * Clears all cached installation tokens.
     */
    public void evictAll() {
        cache.clear();
    }

    private static boolean isUsable(TokenEntry entry, Instant now) {
        return entry != null
                && entry.token() != null
                && !entry.token().isBlank()
                && entry.expiresAt() != null
                && entry.expiresAt().minus(REFRESH_MARGIN).isAfter(now);
    }

    private static TokenExchangeClient defaultExchangeClient(String apiBaseUrl) {
        RestClient restClient = RestClient.builder()
                .baseUrl(apiBaseUrl)
                .defaultHeader("Accept", "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .defaultHeader("User-Agent", "CodePilot")
                .build();

        return (installationId, appJwt, now) -> {
            try {
                Map<?, ?> response = restClient.post()
                        .uri("/app/installations/{installationId}/access_tokens", installationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + appJwt)
                        .retrieve()
                        .body(Map.class);
                if (response == null || response.get("token") == null) {
                    throw new GitHubAppException(
                            "GitHub token exchange response did not include an access token.");
                }
                String token = response.get("token").toString();
                Instant expiresAt = parseExpiry(response.get("expires_at"), now);
                return new TokenEntry(token, expiresAt);
            } catch (RestClientException ex) {
                throw new GitHubAppException(
                        "Failed to obtain GitHub App installation access token for installation "
                                + installationId + ".");
            }
        };
    }

    private static Instant parseExpiry(Object raw, Instant fallbackNow) {
        if (raw == null) {
            return fallbackNow.plus(DEFAULT_TTL);
        }
        try {
            return Instant.parse(raw.toString());
        } catch (RuntimeException ex) {
            return fallbackNow.plus(DEFAULT_TTL);
        }
    }

    record TokenEntry(String token, Instant expiresAt) {
    }

    @FunctionalInterface
    interface TokenExchangeClient {
        TokenEntry exchange(long installationId, String appJwt, Instant now);
    }
}
