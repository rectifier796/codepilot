package com.codepilot.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.codepilot.exception.GitHubAppException;
import com.codepilot.github.GitHubInstallationTokenService.TokenEntry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class GitHubInstallationTokenServiceTest {

    @Test
    void cachesTokenAndRefreshesWhenNearExpiry() {
        GitHubAppJwtService jwtService = mock(GitHubAppJwtService.class);
        when(jwtService.generateAppJwt()).thenReturn("signed-jwt-1", "signed-jwt-2");

        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-06-01T12:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };

        AtomicInteger calls = new AtomicInteger();
        GitHubInstallationTokenService service = new GitHubInstallationTokenService(
                jwtService,
                (installationId, appJwt, instant) -> {
                    int n = calls.incrementAndGet();
                    return new TokenEntry("ghs_token_" + n, instant.plus(Duration.ofHours(1)));
                },
                mutableClock);

        assertThat(service.getInstallationToken(42L)).isEqualTo("ghs_token_1");
        // Still well within validity window -> cached
        now.set(now.get().plus(Duration.ofMinutes(30)));
        assertThat(service.getInstallationToken(42L)).isEqualTo("ghs_token_1");
        assertThat(calls.get()).isEqualTo(1);

        // Within 5-minute refresh margin -> refreshes
        now.set(now.get().plus(Duration.ofMinutes(26)));
        assertThat(service.getInstallationToken(42L)).isEqualTo("ghs_token_2");
        assertThat(calls.get()).isEqualTo(2);
        verify(jwtService, times(2)).generateAppJwt();
    }

    @Test
    void evictForcesFreshExchangeAndRejectsInvalidId() {
        GitHubAppJwtService jwtService = mock(GitHubAppJwtService.class);
        when(jwtService.generateAppJwt()).thenReturn("jwt");
        AtomicInteger calls = new AtomicInteger();

        GitHubInstallationTokenService service = new GitHubInstallationTokenService(
                jwtService,
                (id, jwt, now) -> new TokenEntry("ghs_" + calls.incrementAndGet(), now.plus(Duration.ofHours(1))),
                Clock.fixed(Instant.parse("2026-06-01T12:00:00Z"), ZoneOffset.UTC));

        assertThat(service.getInstallationToken(7L)).isEqualTo("ghs_1");
        service.evict(7L);
        assertThat(service.getInstallationToken(7L)).isEqualTo("ghs_2");

        assertThatThrownBy(() -> service.getInstallationToken(0L))
                .isInstanceOf(GitHubAppException.class);
    }
}
