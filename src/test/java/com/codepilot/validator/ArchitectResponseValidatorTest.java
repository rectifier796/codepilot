package com.codepilot.validator;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codepilot.exception.InvalidArchitectResponseException;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectResponse.ComponentDesign;
import com.codepilot.model.ArchitectResponse.TechnicalDecision;
import com.codepilot.model.ArchitectStatus;
import com.codepilot.model.ClarificationTarget;
import java.util.List;
import org.junit.jupiter.api.Test;

class ArchitectResponseValidatorTest {

    private final ArchitectResponseValidator validator = new ArchitectResponseValidator();

    @Test
    void acceptsValidReadyArchitecture() {
        ArchitectResponse response = new ArchitectResponse(
                ArchitectStatus.READY,
                "Java Array Sum Method",
                "Single stateless utility method computing array sum in O(n) time.",
                List.of("Java 21"),
                List.of(new ComponentDesign("ArrayMath", "UTILITY_CLASS", "Provides sum(int[]) method", List.of())),
                List.of(),
                List.of(),
                List.of(new TechnicalDecision("Return long for int[] input", "Prevents 32-bit overflow", "Caller receives long")),
                List.of("Implement ArrayMath.sum(int[] numbers)"),
                List.of("Test empty, negative, single-element, and overflow edge cases"),
                List.of("Null input handled via IllegalArgumentException")
        );

        assertThatCode(() -> validator.validate(response)).doesNotThrowAnyException();
    }

    @Test
    void rejectsNullOrMissingRequiredFields() {
        assertThatThrownBy(() -> validator.validate(null))
                .isInstanceOf(InvalidArchitectResponseException.class);

        ArchitectResponse missingSummary = new ArchitectResponse(
                ArchitectStatus.READY, "ArrayMath", "  ",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

        assertThatThrownBy(() -> validator.validate(missingSummary))
                .isInstanceOf(InvalidArchitectResponseException.class)
                .hasMessageContaining("architectureSummary");
    }

    @Test
    void rejectsDuplicateComponentNames() {
        ArchitectResponse duplicate = new ArchitectResponse(
                ArchitectStatus.READY,
                "Feature",
                "Summary",
                List.of("Java 21"),
                List.of(
                        new ComponentDesign("UserService", "SERVICE", "Handles users", List.of()),
                        new ComponentDesign("userservice", "SERVICE", "Duplicates users", List.of())
                ),
                List.of(),
                List.of(),
                List.of(),
                List.of("Step 1"),
                List.of("Unit test") ,
                List.of()
        );

        assertThatThrownBy(() -> validator.validate(duplicate))
                .isInstanceOf(InvalidArchitectResponseException.class)
                .hasMessageContaining("Duplicate component name");
    }

    @Test
    void rejectsReadyWithoutComponentsOrPlanOrTestingStrategy() {
        ArchitectResponse noComponents = new ArchitectResponse(
                ArchitectStatus.READY, "Feature", "Summary",
                List.of("Java 21"), List.of(), List.of(), List.of(), List.of(),
                List.of("Step 1"), List.of("Test 1"), List.of());

        assertThatThrownBy(() -> validator.validate(noComponents))
                .isInstanceOf(InvalidArchitectResponseException.class)
                .hasMessageContaining("component");

        ArchitectResponse noPlan = new ArchitectResponse(
                ArchitectStatus.READY, "Feature", "Summary",
                List.of("Java 21"),
                List.of(new ComponentDesign("Comp", "CLASS", "Does work", List.of())),
                List.of(), List.of(), List.of(),
                List.of(), List.of("Test 1"), List.of());

        assertThatThrownBy(() -> validator.validate(noPlan))
                .isInstanceOf(InvalidArchitectResponseException.class)
                .hasMessageContaining("implementation plan");
    }

    @Test
    void acceptsComponentWhenOptionalTypeIsBlank() {
        ArchitectResponse response = new ArchitectResponse(
                ArchitectStatus.READY,
                "Feature",
                "Summary",
                List.of("Java 21"),
                List.of(new ComponentDesign("ArrayMath", "", "Provides sum method", List.of())),
                List.of(),
                List.of(),
                List.of(),
                List.of("Implement ArrayMath.sum"),
                List.of("Test empty array"),
                List.of()
        );

        assertThatCode(() -> validator.validate(response)).doesNotThrowAnyException();
    }

    @Test
    void validatesClarificationFieldsForReadyAndNeedsClarification() {
        ArchitectResponse readyWithQuestions = new ArchitectResponse(
                ArchitectStatus.READY, "Feature", "Summary",
                List.of("Java 21"),
                List.of(new ComponentDesign("Comp", "CLASS", "Does work", List.of())),
                List.of(), List.of(), List.of(),
                List.of("Step 1"), List.of("Test 1"), List.of(),
                null, List.of("Why?"));
        assertThatThrownBy(() -> validator.validate(readyWithQuestions))
                .isInstanceOf(InvalidArchitectResponseException.class)
                .hasMessageContaining("clarification questions");

        ArchitectResponse missingTarget = new ArchitectResponse(
                ArchitectStatus.NEEDS_CLARIFICATION, "Feature", "Summary",
                List.of("Java 21"), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(),
                null, List.of("Which storage engine?"));
        assertThatThrownBy(() -> validator.validate(missingTarget))
                .isInstanceOf(InvalidArchitectResponseException.class)
                .hasMessageContaining("clarificationTarget");

        ArchitectResponse missingQuestions = new ArchitectResponse(
                ArchitectStatus.NEEDS_CLARIFICATION, "Feature", "Summary",
                List.of("Java 21"), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(),
                ClarificationTarget.PM, List.of());
        assertThatThrownBy(() -> validator.validate(missingQuestions))
                .isInstanceOf(InvalidArchitectResponseException.class)
                .hasMessageContaining("clarification question");

        ArchitectResponse validPmTarget = new ArchitectResponse(
                ArchitectStatus.NEEDS_CLARIFICATION, "Feature", "Summary",
                List.of("Java 21"), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(),
                ClarificationTarget.PM, List.of("Define duplicate-record behavior."));
        assertThatCode(() -> validator.validate(validPmTarget)).doesNotThrowAnyException();
    }
}
