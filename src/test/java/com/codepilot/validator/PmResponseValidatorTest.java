package com.codepilot.validator;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codepilot.exception.InvalidPmResponseException;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmResponse.FunctionalRequirement;
import com.codepilot.model.PmStatus;
import com.codepilot.model.RequirementPriority;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class PmResponseValidatorTest {

    private final PmResponseValidator validator = new PmResponseValidator();

    @Test
    void acceptsValidReadyResponse() {
        PmResponse response = new PmResponse(
                PmStatus.READY,
                "URL Shortener",
                "Create short links and redirect users.",
                List.of("Shorten campaign URLs"),
                List.of(new FunctionalRequirement("FR-1", "Shorten URL", RequirementPriority.MUST_HAVE)),
                List.of("Redirect latency < 50ms"),
                List.of("FR-1: Valid URL returns short code"),
                List.of("Reject malformed URLs"),
                List.of("Single workspace"),
                List.of("Custom billing"),
                List.of()
        );

        assertThatCode(() -> validator.validate(response)).doesNotThrowAnyException();
    }

    @Test
    void acceptsValidNeedsClarificationResponse() {
        PmResponse response = new PmResponse(
                PmStatus.NEEDS_CLARIFICATION,
                "Payment Gateway",
                "Process customer payments.",
                List.of("Accept online payments"),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of("Which payment providers and currencies must be supported?")
        );

        assertThatCode(() -> validator.validate(response)).doesNotThrowAnyException();
    }

    @Test
    void rejectsReadyResponseWithUnresolvedClarificationQuestions() {
        PmResponse inconsistent = new PmResponse(
                PmStatus.READY,
                "Auth System",
                "Authenticate API users.",
                List.of("Secure endpoints"),
                List.of(new FunctionalRequirement("FR-1", "Authenticate user", RequirementPriority.MUST_HAVE)),
                List.of("HTTPS required"),
                List.of("FR-1: Invalid token returns 401"),
                List.of(),
                List.of(),
                List.of(),
                List.of("Which authentication mechanism should be used?")
        );

        assertThatThrownBy(() -> validator.validate(inconsistent))
                .isInstanceOf(InvalidPmResponseException.class)
                .hasMessageContaining("unresolved clarification questions");
    }

    @Test
    void rejectsDuplicateRequirementIds() {
        PmResponse duplicateIds = new PmResponse(
                PmStatus.READY,
                "Feature",
                "Summary",
                List.of(),
                List.of(
                        new FunctionalRequirement("FR-1", "Create item", RequirementPriority.MUST_HAVE),
                        new FunctionalRequirement("fr-1", "Delete item", RequirementPriority.SHOULD_HAVE)
                ),
                List.of(),
                List.of("FR-1: Item created returns 201"),
                List.of(),
                List.of(),
                List.of(),
                List.of()
        );

        assertThatThrownBy(() -> validator.validate(duplicateIds))
                .isInstanceOf(InvalidPmResponseException.class)
                .hasMessageContaining("Duplicate functional requirement ID");
    }

    @Test
    void rejectsOversizedListsViaBeanValidation() {
        List<String> tooManyGoals = Collections.nCopies(51, "Goal");
        PmResponse oversized = new PmResponse(
                PmStatus.NEEDS_CLARIFICATION,
                "Feature",
                "Summary",
                tooManyGoals,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of("Clarify scope?")
        );

        assertThatThrownBy(() -> validator.validate(oversized))
                .isInstanceOf(InvalidPmResponseException.class)
                .hasMessageContaining("businessGoals");
    }

    @Test
    void rejectsVagueAcceptanceCriteria() {
        PmResponse vague = new PmResponse(
                PmStatus.READY,
                "Feature",
                "Summary",
                List.of(),
                List.of(new FunctionalRequirement("FR-1", "Login", RequirementPriority.MUST_HAVE)),
                List.of(),
                List.of("FR-1: Login should work properly"),
                List.of(),
                List.of(),
                List.of(),
                List.of()
        );

        assertThatThrownBy(() -> validator.validate(vague))
                .isInstanceOf(InvalidPmResponseException.class)
                .hasMessageContaining("too vague");
    }

    @Test
    void rejectsUnknownRequirementIdInAcceptanceCriteria() {
        PmResponse unknownRef = new PmResponse(
                PmStatus.READY,
                "Feature",
                "Summary",
                List.of(),
                List.of(new FunctionalRequirement("FR-1", "Create user", RequirementPriority.MUST_HAVE)),
                List.of(),
                List.of("FR-99: Unknown requirement returns 200"),
                List.of(),
                List.of(),
                List.of(),
                List.of()
        );

        assertThatThrownBy(() -> validator.validate(unknownRef))
                .isInstanceOf(InvalidPmResponseException.class)
                .hasMessageContaining("unknown requirement ID 'FR-99'");
    }

    @Test
    void acceptsReadyResponseEvenWhenAcceptanceCriteriaOmitFrPrefix() {
        PmResponse response = new PmResponse(
                PmStatus.READY,
                "Array Sum",
                "Compute the sum of numeric array elements.",
                List.of("Reusable array sum utility"),
                List.of(
                        new FunctionalRequirement("FR-1", "Compute sum of elements", RequirementPriority.MUST_HAVE),
                        new FunctionalRequirement("FR-2", "Return 0 for empty array", RequirementPriority.MUST_HAVE)
                ),
                List.of("Linear time complexity"),
                List.of("Given [1, 2, 3], returns 6"),
                List.of("Empty array"),
                List.of("Standard Java numeric behavior applies"),
                List.of("Sorting"),
                List.of()
        );

        assertThatCode(() -> validator.validate(response)).doesNotThrowAnyException();
    }

    @Test
    void rejectsNullResponseOrMissingFields() {
        assertThatThrownBy(() -> validator.validate(null))
                .isInstanceOf(InvalidPmResponseException.class);

        PmResponse missingStatus = new PmResponse(
                null, "Feature", "Summary",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

        assertThatThrownBy(() -> validator.validate(missingStatus))
                .isInstanceOf(InvalidPmResponseException.class)
                .hasMessageContaining("status");
    }

    @Test
    void acceptsValidRejectedResponseWithoutRequirements() {
        PmResponse rejected = new PmResponse(
                PmStatus.REJECTED,
                "Out of Scope Request",
                "General conceptual question unrelated to modifying the workspace.",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

        assertThatCode(() -> validator.validate(rejected)).doesNotThrowAnyException();
    }
}
