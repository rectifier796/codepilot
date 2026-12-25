package com.codepilot.validator;

import com.codepilot.exception.InvalidTesterResponseException;
import com.codepilot.model.TesterResponse;
import com.codepilot.model.TesterStatus;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Validates structural and workflow consistency of {@link TesterResponse} outputs returned by the LLM.
 */
@Component
public class TesterResponseValidator {

    private final Validator beanValidator;

    public TesterResponseValidator() {
        this(Validation.buildDefaultValidatorFactory().getValidator());
    }

    @Autowired
    public TesterResponseValidator(Validator beanValidator) {
        this.beanValidator = beanValidator;
    }

    public void validate(TesterResponse response) {
        if (response == null) {
            throw new InvalidTesterResponseException("Tester Agent returned an empty response.");
        }

        Set<ConstraintViolation<TesterResponse>> violations = beanValidator.validate(response);
        if (!violations.isEmpty()) {
            ConstraintViolation<TesterResponse> first = violations.iterator().next();
            throw new InvalidTesterResponseException(
                    "Invalid Tester response field '" + first.getPropertyPath() + "': " + first.getMessage());
        }

        if (response.status() == TesterStatus.PASSED) {
            if (response.blockerReasons() != null && !response.blockerReasons().isEmpty()) {
                throw new InvalidTesterResponseException("PASSED response cannot contain unresolved blocker reasons.");
            }
            if (response.independentTestCases() == null || response.independentTestCases().isEmpty()) {
                throw new InvalidTesterResponseException(
                        "PASSED response must include at least one independently generated test case.");
            }
            return;
        }

        if (response.status() == TesterStatus.FAILED) {
            if (response.failureReports() == null || response.failureReports().isEmpty()) {
                throw new InvalidTesterResponseException(
                        "FAILED response must include at least one actionable failure report.");
            }
            return;
        }

        if (response.status() == TesterStatus.BLOCKED) {
            if (response.blockerReasons() == null || response.blockerReasons().isEmpty()) {
                throw new InvalidTesterResponseException(
                        "BLOCKED response requires at least one blocker reason.");
            }
        }
    }
}
