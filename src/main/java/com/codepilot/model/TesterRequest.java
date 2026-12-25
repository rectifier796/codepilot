package com.codepilot.model;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/**
 * Request payload for invoking the Tester Agent standalone endpoint.
 */
public record TesterRequest(
        @NotNull @Valid PmResponse pmResponse,
        @NotNull @Valid ArchitectResponse architectResponse,
        @NotNull @Valid DeveloperResponse developerResponse
) {
}
