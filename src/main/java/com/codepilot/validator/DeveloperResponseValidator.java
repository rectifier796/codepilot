package com.codepilot.validator;

import com.codepilot.exception.InvalidDeveloperResponseException;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.GeneratedFile;
import com.codepilot.model.DeveloperStatus;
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
 * Validates structural, path-safety, and logical consistency of {@link DeveloperResponse} outputs.
 */
@Component
public class DeveloperResponseValidator {

    private final Validator beanValidator;

    /**
     * Creates a validator backed by the default Jakarta Bean Validation provider.
     */
    public DeveloperResponseValidator() {
        this(Validation.buildDefaultValidatorFactory().getValidator());
    }

    /**
     * Creates a validator using the given Jakarta Bean Validation {@link Validator}.
     *
     * @param beanValidator Spring-managed Bean Validation validator
     */
    @Autowired
    public DeveloperResponseValidator(Validator beanValidator) {
        this.beanValidator = beanValidator;
    }

    /**
     * Runs structural, path-safety, uniqueness, and status consistency checks on a Developer Agent response.
     *
     * @param response the generated code and test response returned by the LLM
     * @throws InvalidDeveloperResponseException if the response is null or violates any rule
     */
    public void validate(DeveloperResponse response) {
        if (response == null) {
            throw new InvalidDeveloperResponseException("Developer Agent returned an empty response.");
        }

        validateBeanConstraints(response);
        validateFilePaths(response.files(), response.testFiles());
        validateStatusConsistency(response);
    }

    /**
     * Enforces Jakarta Bean Validation annotations declared on {@link DeveloperResponse}.
     *
     * @param response the response object to validate
     */
    private void validateBeanConstraints(DeveloperResponse response) {
        Set<ConstraintViolation<DeveloperResponse>> violations = beanValidator.validate(response);
        if (!violations.isEmpty()) {
            ConstraintViolation<DeveloperResponse> first = violations.iterator().next();
            throw new InvalidDeveloperResponseException(
                    "Invalid Developer response field '" + first.getPropertyPath() + "': " + first.getMessage());
        }
    }

    /**
     * Verifies all generated file paths are relative, traversal-free, and unique across source and test files.
     *
     * @param files generated source files
     * @param testFiles generated test files
     */
    private void validateFilePaths(List<GeneratedFile> files, List<GeneratedFile> testFiles) {
        Set<String> seenPaths = new HashSet<>();
        validateFileGroup(files, seenPaths);
        validateFileGroup(testFiles, seenPaths);
    }

    /**
     * Checks path safety and uniqueness for a single list of generated files.
     *
     * @param group list of generated files
     * @param seenPaths accumulator of normalized paths already checked
     */
    private void validateFileGroup(List<GeneratedFile> group, Set<String> seenPaths) {
        if (group == null) {
            return;
        }
        for (GeneratedFile file : group) {
            String normalizedPath = file.path().trim().replace('\\', '/');
            if (normalizedPath.startsWith("/") || normalizedPath.matches("^[A-Za-z]:.*") || normalizedPath.contains("..")) {
                throw new InvalidDeveloperResponseException("Unsafe generated file path: " + file.path());
            }
            if (!seenPaths.add(normalizedPath.toLowerCase(Locale.ROOT))) {
                throw new InvalidDeveloperResponseException("Duplicate generated file path: " + file.path());
            }
        }
    }

    /**
     * Verifies workflow consistency between {@link DeveloperStatus} and generated artifacts or blocker reasons.
     *
     * @param response the response whose status invariants are checked
     */
    private void validateStatusConsistency(DeveloperResponse response) {
        if (response.status() == DeveloperStatus.COMPLETED) {
            if (response.blockerReasons() != null && !response.blockerReasons().isEmpty()) {
                throw new InvalidDeveloperResponseException(
                        "COMPLETED response cannot contain unresolved blocker reasons.");
            }
            if (response.files() == null || response.files().isEmpty()) {
                throw new InvalidDeveloperResponseException(
                        "COMPLETED response must include at least one generated source file.");
            }
            return;
        }

        if (response.status() == DeveloperStatus.BLOCKED) {
            if (response.blockerReasons() == null || response.blockerReasons().isEmpty()) {
                throw new InvalidDeveloperResponseException(
                        "BLOCKED response requires at least one blocker reason.");
            }
        }
    }
}
