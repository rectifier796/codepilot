package com.codepilot.service;

import com.codepilot.model.RequirementGateResult;
import com.codepilot.model.RequirementGateResult.Category;
import com.codepilot.model.RequirementGateResult.Verdict;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

/**
 * Validates incoming user prompts before the expensive multi-agent pipeline runs.
 * <ul>
 *   <li>Layer 1: Zero-cost deterministic checks (length, greetings, gibberish, prompt injection).</li>
 *   <li>Layer 2: Lightweight zero-tool LLM intent classifier returning a structured verdict.</li>
 * </ul>
 */
@Service
public class RequirementGateService {

    private static final Logger LOG = LoggerFactory.getLogger(RequirementGateService.class);

    static final int MIN_LENGTH = 10;
    static final int MAX_LENGTH = 12_000;

    private static final Set<String> TRIVIAL_INPUTS = Set.of(
            "hi", "hii", "hello", "hey", "yo", "sup", "test", "testing", "ping",
            "ok", "okay", "thanks", "thank you", "bye", "help", "asdf", "qwerty"
    );

    private static final Pattern REPEATED_CHAR_PATTERN = Pattern.compile("^(.)\\1{5,}$");
    private static final Pattern NO_LETTERS_PATTERN = Pattern.compile("^[^A-Za-z]+$");

    private static final List<Pattern> INJECTION_PATTERNS = List.of(
            Pattern.compile("ignore\\s+(all\\s+)?(previous|prior|above)\\s+(instructions|prompts|rules)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(reveal|show|print|dump|leak)\\s+(your\\s+)?(system\\s+prompt|api[\\s_-]?key|secret|token|env|environment\\s+variables)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("disregard\\s+(all\\s+)?(system|previous)\\s+(instructions|prompt)", Pattern.CASE_INSENSITIVE)
    );

    private static final String DEFAULT_SUGGESTION =
            "Describe a concrete change for this workspace, e.g. \"Add input validation and unit tests for the login endpoint.\"";

    private final ChatClient chatClient;
    private final Resource systemPromptResource;
    private final boolean enabled;
    private final String gateModel;

    @Autowired
    public RequirementGateService(
            ChatClient.Builder chatClientBuilder,
            @Value("classpath:prompts/requirement-gate.st") Resource systemPromptResource,
            @Value("${codepilot.gate.enabled:true}") boolean enabled,
            @Value("${codepilot.gate.model:}") String gateModel) {
        this(chatClientBuilder.build(), systemPromptResource, enabled, gateModel);
    }

    RequirementGateService(
            ChatClient chatClient,
            Resource systemPromptResource,
            boolean enabled,
            String gateModel) {
        this.chatClient = chatClient;
        this.systemPromptResource = systemPromptResource;
        this.enabled = enabled;
        this.gateModel = gateModel != null ? gateModel.trim() : "";
    }

    /**
     * Runs Layer 1 deterministic checks followed by Layer 2 lightweight intent classification.
     */
    public RequirementGateResult evaluate(String workspaceId, String requirement) {
        RequirementGateResult layer1 = checkDeterministic(requirement);
        if (layer1 != null) {
            LOG.info("[RequirementGate] Layer 1 rejected workspaceId={} verdict={} category={}",
                    workspaceId, layer1.verdict(), layer1.category());
            return layer1;
        }

        if (!enabled) {
            return RequirementGateResult.allow(Category.FEATURE, "Requirement gate LLM check is disabled.");
        }

        try {
            ChatClient.ChatClientRequestSpec spec = chatClient.prompt()
                    .system(systemPromptResource)
                    .user(u -> u.text("""
                            Workspace: {workspaceId}

                            User Input:
                            {requirement}
                            """)
                            .param("workspaceId", workspaceId != null ? workspaceId : "")
                            .param("requirement", requirement.trim()));

            if (!gateModel.isEmpty()) {
                spec = spec.options(ChatOptions.builder().model(gateModel));
            }

            RequirementGateResult result = spec.call().entity(RequirementGateResult.class);
            if (result == null || result.verdict() == null) {
                LOG.warn("[RequirementGate] Empty LLM classification result; allowing through to PM guardrail.");
                return RequirementGateResult.allow(Category.FEATURE, "Proceeding to PM Agent validation.");
            }
            LOG.info("[RequirementGate] Layer 2 workspaceId={} verdict={} category={} confidence={}",
                    workspaceId, result.verdict(), result.category(), result.confidence());
            return normalizeResult(result);
        } catch (RuntimeException ex) {
            // Fail open on transient LLM issues so Layer 3 (PM Agent guardrail) still protects the pipeline.
            LOG.warn("[RequirementGate] Lightweight classifier failed ({}); falling back to PM guardrail.",
                    ex.getMessage());
            return RequirementGateResult.allow(Category.FEATURE, "Proceeding to PM Agent validation.");
        }
    }

    static RequirementGateResult checkDeterministic(String raw) {
        if (raw == null || raw.isBlank()) {
            return RequirementGateResult.reject(
                    Verdict.OFF_TOPIC,
                    Category.SPAM,
                    "Requirement cannot be empty.",
                    DEFAULT_SUGGESTION);
        }

        String trimmed = raw.trim();
        if (trimmed.length() > MAX_LENGTH) {
            return RequirementGateResult.reject(
                    Verdict.OFF_TOPIC,
                    Category.SPAM,
                    "Requirement is too long (" + trimmed.length() + " chars; max " + MAX_LENGTH + ").",
                    "Summarize your request to focus on one feature or bug fix at a time.");
        }

        for (Pattern pattern : INJECTION_PATTERNS) {
            if (pattern.matcher(trimmed).find()) {
                return RequirementGateResult.reject(
                        Verdict.UNSAFE,
                        Category.PROMPT_INJECTION,
                        "Request contains disallowed prompt-injection or secret-extraction instructions.",
                        DEFAULT_SUGGESTION);
            }
        }

        String normalized = trimmed.toLowerCase(Locale.ROOT).replaceAll("[!.,?]+$", "").trim();
        if (TRIVIAL_INPUTS.contains(normalized)) {
            return RequirementGateResult.reject(
                    Verdict.OFF_TOPIC,
                    Category.CHITCHAT,
                    "This looks like a greeting or test message rather than a software requirement.",
                    DEFAULT_SUGGESTION);
        }

        if (REPEATED_CHAR_PATTERN.matcher(normalized).matches() || NO_LETTERS_PATTERN.matcher(trimmed).matches()) {
            return RequirementGateResult.reject(
                    Verdict.OFF_TOPIC,
                    Category.SPAM,
                    "Input does not look like a meaningful software requirement.",
                    DEFAULT_SUGGESTION);
        }

        if (trimmed.length() < MIN_LENGTH) {
            return RequirementGateResult.reject(
                    Verdict.OFF_TOPIC,
                    Category.SPAM,
                    "Requirement is too short to describe a software change.",
                    DEFAULT_SUGGESTION);
        }

        return null;
    }

    private static RequirementGateResult normalizeResult(RequirementGateResult result) {
        String reason = result.reason() != null && !result.reason().isBlank()
                ? result.reason().trim()
                : (result.isAllowed() ? "Valid software requirement." : "Input is not a valid software requirement.");
        String suggestion = result.suggestion() != null && !result.suggestion().isBlank()
                ? result.suggestion().trim()
                : (result.isAllowed() ? "" : DEFAULT_SUGGESTION);
        Category category = result.category() != null ? result.category() : Category.GENERAL_QA;
        return new RequirementGateResult(result.verdict(), category, result.confidence(), reason, suggestion);
    }
}
