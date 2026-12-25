package com.codepilot.validator;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codepilot.exception.InvalidDeveloperResponseException;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.GeneratedFile;
import com.codepilot.model.DeveloperStatus;
import java.util.List;
import org.junit.jupiter.api.Test;

class DeveloperResponseValidatorTest {

    private final DeveloperResponseValidator validator = new DeveloperResponseValidator();

    @Test
    void acceptsValidCompletedResponse() {
        DeveloperResponse response = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Java Array Sum Method",
                "Implemented ArrayMath.sum and JUnit 5 tests.",
                null,
                List.of(new GeneratedFile(
                        "src/main/java/com/example/ArrayMath.java",
                        "java",
                        "package com.example; public class ArrayMath { public static long sum(int[] arr) { return 0L; } }",
                        "Core sum utility")),
                List.of(new GeneratedFile(
                        "src/test/java/com/example/ArrayMathTest.java",
                        "java",
                        "package com.example; class ArrayMathTest {}",
                        "Unit tests")),
                List.of("mvn test"),
                List.of("FR-1: Implemented in ArrayMath.sum"),
                List.of("Returns 0L on null or empty array"),
                List.of()
        );

        assertThatCode(() -> validator.validate(response)).doesNotThrowAnyException();
    }

    @Test
    void acceptsValidBlockedResponse() {
        DeveloperResponse blocked = new DeveloperResponse(
                DeveloperStatus.BLOCKED,
                "Feature",
                "Blocked by contradictory architecture.",
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of("Component A and Component B define conflicting schemas")
        );

        assertThatCode(() -> validator.validate(blocked)).doesNotThrowAnyException();
    }

    @Test
    void rejectsUnsafeOrDuplicateFilePaths() {
        DeveloperResponse traversal = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Feature",
                "Summary",
                null,
                List.of(new GeneratedFile("../secret.txt", "text", "bad", "bad")),
                List.of(new GeneratedFile("src/test/Test.java", "java", "class Test {}", "test")),
                List.of(), List.of(), List.of(), List.of());

        assertThatThrownBy(() -> validator.validate(traversal))
                .isInstanceOf(InvalidDeveloperResponseException.class)
                .hasMessageContaining("Unsafe generated file path");

        DeveloperResponse duplicate = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Feature",
                "Summary",
                null,
                List.of(new GeneratedFile("src/Main.java", "java", "class Main {}", "main")),
                List.of(new GeneratedFile("src/main.java", "java", "class Main2 {}", "dup")),
                List.of(), List.of(), List.of(), List.of());

        assertThatThrownBy(() -> validator.validate(duplicate))
                .isInstanceOf(InvalidDeveloperResponseException.class)
                .hasMessageContaining("Duplicate generated file path");
    }

    @Test
    void rejectsCompletedWithoutSourceFilesOrWithBlockers() {
        DeveloperResponse missingFiles = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Feature",
                "Summary",
                null,
                List.of(),
                List.of(new GeneratedFile("src/MainTest.java", "java", "class MainTest {}", "test")),
                List.of(), List.of(), List.of(), List.of());

        assertThatThrownBy(() -> validator.validate(missingFiles))
                .isInstanceOf(InvalidDeveloperResponseException.class)
                .hasMessageContaining("source file");

        DeveloperResponse withBlocker = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Feature",
                "Summary",
                null,
                List.of(new GeneratedFile("src/Main.java", "java", "class Main {}", "main")),
                List.of(new GeneratedFile("src/MainTest.java", "java", "class MainTest {}", "test")),
                List.of(), List.of(), List.of(), List.of("Still missing dependency"));

        assertThatThrownBy(() -> validator.validate(withBlocker))
                .isInstanceOf(InvalidDeveloperResponseException.class)
                .hasMessageContaining("blocker reasons");
    }

    @Test
    void acceptsCompletedWithSourceFilesEvenWhenTestFilesEmpty() {
        DeveloperResponse withoutTests = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Feature",
                "Summary",
                null,
                List.of(new GeneratedFile("src/Main.java", "java", "class Main {}", "main")),
                List.of(),
                List.of(), List.of(), List.of(), List.of());

        assertThatCode(() -> validator.validate(withoutTests)).doesNotThrowAnyException();
    }

    @Test
    void rejectsBlockedWithoutBlockerReasons() {
        DeveloperResponse blocked = new DeveloperResponse(
                DeveloperStatus.BLOCKED,
                "Feature",
                "Summary",
                null,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

        assertThatThrownBy(() -> validator.validate(blocked))
                .isInstanceOf(InvalidDeveloperResponseException.class)
                .hasMessageContaining("blocker reason");
    }
}
