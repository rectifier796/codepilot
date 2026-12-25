package com.codepilot.validator;

import com.codepilot.exception.InvalidArchitectResponseException;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectResponse.ComponentDesign;
import com.codepilot.model.ArchitectStatus;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Validates structural and logical consistency of {@link ArchitectResponse} outputs returned by the LLM.
 */
@Component
public class ArchitectResponseValidator {

    private final Validator beanValidator;

    /**
     * Creates a validator backed by the default Jakarta Bean Validation provider.
     */
    public ArchitectResponseValidator() {
        this(Validation.buildDefaultValidatorFactory().getValidator());
    }

    /**
     * Creates a validator using the given Jakarta Bean Validation {@link Validator}.
     *
     * @param beanValidator Spring-managed Bean Validation validator
     */
    @Autowired
    public ArchitectResponseValidator(Validator beanValidator) {
        this.beanValidator = beanValidator;
    }

    /**
     * Runs structural, uniqueness, and readiness checks on a Tech Architect Agent response.
     *
     * @param response the structured architecture returned by the LLM
     * @throws InvalidArchitectResponseException if the response is null or violates any rule
     */
    public void validate(ArchitectResponse response) {
        if (response == null) {
            throw new InvalidArchitectResponseException("Tech Architect Agent returned an empty response.");
        }

        validateBeanConstraints(response);
        validateUniqueComponentNames(response.components());
        validateStatusConsistency(response);
    }

    /**
     * Enforces Jakarta Bean Validation annotations declared on {@link ArchitectResponse}.
     *
     * @param response the response object to validate
     */
    private void validateBeanConstraints(ArchitectResponse response) {
        Set<ConstraintViolation<ArchitectResponse>> violations = beanValidator.validate(response);
        if (!violations.isEmpty()) {
            ConstraintViolation<ArchitectResponse> first = violations.iterator().next();
            throw new InvalidArchitectResponseException(
                    "Invalid Architect response field '" + first.getPropertyPath() + "': " + first.getMessage());
        }
    }

    /**
     * Ensures every designed component has a unique case-insensitive name.
     *
     * @param components list of component designs
     */
    private void validateUniqueComponentNames(List<ComponentDesign> components) {
        if (components == null) {
            return;
        }
        Set<String> names = new HashSet<>();
        for (ComponentDesign component : components) {
            String normalized = component.name().trim().toUpperCase(Locale.ROOT);
            if (!names.add(normalized)) {
                throw new InvalidArchitectResponseException("Duplicate component name: " + component.name());
            }
        }
    }

    /**
     * Verifies that a {@code READY} architecture includes actionable components, plan, and tests.
     *
     * @param response the response whose status invariants are checked
     */
    private void validateStatusConsistency(ArchitectResponse response) {
        if (response.status() == ArchitectStatus.READY) {
            if (response.clarificationQuestions() != null && !response.clarificationQuestions().isEmpty()) {
                throw new InvalidArchitectResponseException(
                        "READY architecture cannot contain unresolved clarification questions.");
            }
            if (response.clarificationTarget() != null) {
                throw new InvalidArchitectResponseException(
                        "READY architecture must leave clarificationTarget null.");
            }
            if (response.components() == null || response.components().isEmpty()) {
                throw new InvalidArchitectResponseException(
                        "READY architecture must include at least one component.");
            }
            if (response.implementationPlan() == null || response.implementationPlan().isEmpty()) {
                throw new InvalidArchitectResponseException(
                        "READY architecture must include at least one implementation plan step.");
            }
            if (response.testingStrategy() == null || response.testingStrategy().isEmpty()) {
                throw new InvalidArchitectResponseException(
                        "READY architecture must include at least one testing strategy item.");
            }
            return;
        }

        if (response.status() == ArchitectStatus.NEEDS_CLARIFICATION) {
            if (response.clarificationTarget() == null) {
                throw new InvalidArchitectResponseException(
                        "NEEDS_CLARIFICATION architecture requires clarificationTarget (PM or USER).");
            }
            if (response.clarificationQuestions() == null || response.clarificationQuestions().isEmpty()) {
                throw new InvalidArchitectResponseException(
                        "NEEDS_CLARIFICATION architecture requires at least one clarification question.");
            }
        }
    }
}
