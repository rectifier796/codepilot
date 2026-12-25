package com.codepilot.validator;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codepilot.exception.InvalidTesterResponseException;
import com.codepilot.model.TesterResponse;
import com.codepilot.model.TesterResponse.AddedTestFile;
import com.codepilot.model.TesterResponse.FailureReport;
import com.codepilot.model.TesterResponse.TestCaseSpec;
import com.codepilot.model.TesterStatus;
import java.util.List;
import org.junit.jupiter.api.Test;

class TesterResponseValidatorTest {

    private final TesterResponseValidator validator = new TesterResponseValidator();

    @Test
    void acceptsValidPassedFailedAndBlockedResponses() {
        TesterResponse passed = new TesterResponse(
                TesterStatus.PASSED, "Multiply", "All tests passed.", null,
                List.of(new TestCaseSpec("TC-1", "FR-1", "Multiply positives", "UNIT", "Returns product")),
                List.of("AddServiceTest.java"), List.of(), List.of(), List.of(), List.of(), null);
        assertThatCode(() -> validator.validate(passed)).doesNotThrowAnyException();

        TesterResponse failed = new TesterResponse(
                TesterStatus.FAILED, "Multiply", "Edge case failed.", null,
                List.of(new TestCaseSpec("TC-1", "FR-1", "Reject null", "UNIT", "400 error")),
                List.of("AddServiceTest.java"),
                List.of("Null operand test missing"),
                List.of(new AddedTestFile("src/test/java/MultiplyEdgeTest.java", List.of("TC-1"), "Edge cases")),
                List.of(new FailureReport("MultiplyEdgeTest#nullOperand", "AddService.java", "NPE", "Validate null", "FR-1")),
                List.of(), null);
        assertThatCode(() -> validator.validate(failed)).doesNotThrowAnyException();

        TesterResponse blocked = new TesterResponse(
                TesterStatus.BLOCKED, "Multiply", "Cannot run tests.", null,
                List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of("Build file missing"), null);
        assertThatCode(() -> validator.validate(blocked)).doesNotThrowAnyException();
    }

    @Test
    void rejectsInconsistentTesterResponses() {
        TesterResponse passedWithoutCases = new TesterResponse(
                TesterStatus.PASSED, "Multiply", "No cases", null,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null);
        assertThatThrownBy(() -> validator.validate(passedWithoutCases))
                .isInstanceOf(InvalidTesterResponseException.class)
                .hasMessageContaining("test case");

        TesterResponse failedWithoutReports = new TesterResponse(
                TesterStatus.FAILED, "Multiply", "No failure report", null,
                List.of(new TestCaseSpec("TC-1", "FR-1", "Scenario", "UNIT", "Expected")),
                List.of(), List.of(), List.of(), List.of(), List.of(), null);
        assertThatThrownBy(() -> validator.validate(failedWithoutReports))
                .isInstanceOf(InvalidTesterResponseException.class)
                .hasMessageContaining("failure report");

        TesterResponse blockedWithoutReason = new TesterResponse(
                TesterStatus.BLOCKED, "Multiply", "No reason", null,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null);
        assertThatThrownBy(() -> validator.validate(blockedWithoutReason))
                .isInstanceOf(InvalidTesterResponseException.class)
                .hasMessageContaining("blocker reason");
    }
}
