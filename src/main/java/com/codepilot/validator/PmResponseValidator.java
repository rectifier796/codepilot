package com.codepilot.validator;

import com.codepilot.exception.InvalidPmResponseException;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmResponse.FunctionalRequirement;
import com.codepilot.model.PmStatus;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Validates structural and logical consistency of {@link PmResponse} outputs returned by the LLM.
 */
@Component
public class PmResponseValidator {

    private static final Pattern FR_PREFIX_PATTERN = Pattern.compile("^(FR-\\d+)\\b", Pattern.CASE_INSENSITIVE);
    private static final List<String> VAGUE_PHRASES = List.of(
            "should work properly",
            "works properly",
            "work properly",
            "works as expected",
            "should work as expected",
            "handled properly",
            "etc."
    );

    private final Validator beanValidator;

    /**
     * Creates a validator backed by the default Jakarta Bean Validation provider.
     */
    public PmResponseValidator() {
        this(Validation.buildDefaultValidatorFactory().getValidator());
    }

    /**
     * Creates a validator using the given Jakarta Bean Validation {@link Validator}.
     *
     * @param beanValidator Spring-managed Bean Validation validator
     */
    @Autowired
    public PmResponseValidator(Validator beanValidator) {
        this.beanValidator = beanValidator;
    }

    /**
     * Runs all structural, logical, quality, and consistency checks on a PM Agent response.
     *
     * @param response the structured PRD returned by the LLM
     * @throws InvalidPmResponseException if the response is null or violates any rule
     */
    public void validate(PmResponse response) {
        if (response == null) {
            throw new InvalidPmResponseException("PM Agent returned an empty response.");
        }

        validateBeanConstraints(response);
        Set<String> requirementIds = validateUniqueRequirementIds(response.functionalRequirements());
        validateStatusConsistency(response);
        validateAcceptanceCriteriaQuality(response.acceptanceCriteria());
        validateRequirementConsistency(response.functionalRequirements(), response.acceptanceCriteria(), requirementIds);
    }

    /**
     * Enforces Jakarta Bean Validation annotations declared on {@link PmResponse}.
     *
     * @param response the response object to validate
     */
    private void validateBeanConstraints(PmResponse response) {
        Set<ConstraintViolation<PmResponse>> violations = beanValidator.validate(response);
        if (!violations.isEmpty()) {
            ConstraintViolation<PmResponse> first = violations.iterator().next();
            throw new InvalidPmResponseException(
                    "Invalid PM response field '" + first.getPropertyPath() + "': " + first.getMessage());
        }
    }

    /**
     * Ensures every functional requirement has a unique case-insensitive ID.
     *
     * @param requirements list of functional requirements
     * @return normalized uppercase set of requirement IDs
     */
    private Set<String> validateUniqueRequirementIds(List<FunctionalRequirement> requirements) {
        Set<String> ids = new HashSet<>();
        if (requirements == null) {
            return ids;
        }
        for (FunctionalRequirement fr : requirements) {
            String normalizedId = fr.id().trim().toUpperCase(Locale.ROOT);
            if (!ids.add(normalizedId)) {
                throw new InvalidPmResponseException("Duplicate functional requirement ID: " + fr.id());
            }
        }
        return ids;
    }

    /**
     * Verifies workflow consistency between {@link PmStatus} and required/forbidden fields.
     *
     * @param response the response whose status invariants are checked
     */
    private void validateStatusConsistency(PmResponse response) {
        if (response.status() == PmStatus.READY) {
            if (response.clarificationQuestions() != null && !response.clarificationQuestions().isEmpty()) {
                throw new InvalidPmResponseException("READY response cannot contain unresolved clarification questions.");
            }
            if (response.functionalRequirements() == null || response.functionalRequirements().isEmpty()) {
                throw new InvalidPmResponseException("READY response must include at least one functional requirement.");
            }
            if (response.acceptanceCriteria() == null || response.acceptanceCriteria().isEmpty()) {
                throw new InvalidPmResponseException("READY response must include at least one acceptance criterion.");
            }
            return;
        }

        if (response.status() == PmStatus.NEEDS_CLARIFICATION) {
            if (response.clarificationQuestions() == null || response.clarificationQuestions().isEmpty()) {
                throw new InvalidPmResponseException(
                        "NEEDS_CLARIFICATION response requires at least one clarification question.");
            }
            return;
        }

        if (response.status() == PmStatus.REJECTED) {
            if (response.summary() == null || response.summary().isBlank()) {
                throw new InvalidPmResponseException("REJECTED response must include a summary explaining the rejection.");
            }
        }
    }

    /**
     * Checks that acceptance criteria avoid vague, untestable phrasing.
     *
     * @param acceptanceCriteria list of acceptance criteria strings
     */
    private void validateAcceptanceCriteriaQuality(List<String> acceptanceCriteria) {
        if (acceptanceCriteria == null) {
            return;
        }
        for (String criterion : acceptanceCriteria) {
            String normalized = criterion.trim().toLowerCase(Locale.ROOT);
            for (String vaguePhrase : VAGUE_PHRASES) {
                if (normalized.contains(vaguePhrase)) {
                    throw new InvalidPmResponseException(
                            "Acceptance criterion is too vague ('" + vaguePhrase + "'): '" + criterion + "'");
                }
            }
        }
    }

    /**
     * Ensures any requirement ID explicitly referenced in acceptance criteria exists in {@code functionalRequirements}.
     *
     * @param requirements parsed functional requirements
     * @param acceptanceCriteria parsed acceptance criteria
     * @param requirementIds normalized set of declared functional requirement IDs
     */
    private void validateRequirementConsistency(
            List<FunctionalRequirement> requirements,
            List<String> acceptanceCriteria,
            Set<String> requirementIds) {
        if (acceptanceCriteria == null || acceptanceCriteria.isEmpty() || requirements == null || requirements.isEmpty()) {
            return;
        }

        for (String criterion : acceptanceCriteria) {
            String trimmed = criterion.trim();
            Matcher matcher = FR_PREFIX_PATTERN.matcher(trimmed);
            if (matcher.find()) {
                String referencedId = matcher.group(1).toUpperCase(Locale.ROOT);
                if (!requirementIds.contains(referencedId)) {
                    throw new InvalidPmResponseException(
                            "Acceptance criterion references unknown requirement ID '" + referencedId + "'.");
                }
            }
        }
    }
}
