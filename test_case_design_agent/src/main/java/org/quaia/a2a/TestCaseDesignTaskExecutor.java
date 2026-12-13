// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.input.PromptTemplate;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.TestCaseDesignAgentConfig;
import org.quaia.agents.AcceptanceCriteriaAgent;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriteria;
import org.quaia.agents.ClassificationAgent;
import org.quaia.agents.ClassificationAgent.ClassifiedTestCases;
import org.quaia.agents.DuplicateJudgeAgent;
import org.quaia.agents.DuplicateJudgeAgent.TestCaseDuplicateJudgement;
import org.quaia.agents.TestCaseCreationAgent;
import org.quaia.agents.TestCaseCreationAgent.GeneratedTestCases;
import org.quaia.agents.TestCaseDesignAgent;
import org.quaia.agents.TestCaseFixerAgent;
import org.quaia.agents.TestCaseReviewAgent;
import org.quaia.agents.TestCaseReviewAgent.TestCaseReviewFeedback;
import org.quaia.agents.TestStepsAgent;
import org.quaia.agents.TestStepsAgent.TestStepSequences;
import org.quaia.agents.TestSuiteReviewAgent;
import org.quaia.agents.TestSuiteReviewAgent.TestSuiteReview;
import org.quaia.core.a2a.AgentTaskExecutor;
import org.quaia.core.a2a.TaskRequest;
import org.quaia.core.dto.TestCaseDesignRequest;
import org.quaia.core.dto.TestCaseDesignResult;
import org.quaia.core.dto.TestCaseType;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.design.DesignFailureComment;
import org.quaia.design.DesignPublisher;
import org.quaia.design.DesignSession;
import org.quaia.dto.DesignedTestCase;
import org.quaia.generation.StoryContext;
import org.quaia.generation.TestCaseGenerator;
import org.quaia.core.dto.FinalResult;
import org.quaia.dto.ReviewFinding.FindingCategory;
import org.quaia.generation.DraftRefinement;
import org.quaia.generation.DraftRefinement.Refiner;
import org.quaia.generation.TestCaseGenerator.GenerationAgents;
import org.quaia.generation.TestCaseGenerator.KnownCriteriaResultTool;
import org.quaia.review.TestCaseReviewer;
import org.quaia.review.TestCaseReviewer.ReviewAgents;
import org.quaia.review.TestCaseReviewer.ReviewResultTool;
import org.quaia.tools.DesignTools;
import org.quaia.tools.DesignTools.ClassificationTools;
import org.quaia.tools.DesignTools.DesignResultTool;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toUnmodifiableSet;
import static org.quaia.core.clients.jira.JiraRestClient.COMMENT_RETRY_POLICY;
import static org.quaia.core.clients.jira.JiraRestClient.IssueKeySource.CALLER;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.PromptUtils.PART_SEPARATOR;
import static org.quaia.core.utils.PromptUtils.loadSystemPrompt;

/** Answers each A2A task with the design of the test cases of the user story its data part names, published to test management. */
@Singleton
public class TestCaseDesignTaskExecutor extends AgentTaskExecutor<TestCaseDesignResult> {
    private static final Logger LOG = LoggerFactory.getLogger(TestCaseDesignTaskExecutor.class);
    static final String MAIN_OPERATION = "design_test_cases (lead)";
    static final String CLASSIFICATION_OPERATION = "classify_test_cases";
    static final String AC_EXTRACTOR_OPERATION = "extract_acceptance_criteria";
    static final String STEPS_GENERATOR_OPERATION = "generate_test_steps";
    static final String TEST_CASE_CREATOR_OPERATION = "create_test_cases";
    static final String TEST_CASE_FIXER_OPERATION = "fix_test_case";
    static final String TEST_CASE_REVIEW_OPERATION = "review_test_cases_with_attachments";
    static final String TEST_SUITE_REVIEW_OPERATION = "review_test_suite";
    static final String DUPLICATE_JUDGE_OPERATION = "judge_test_case_duplicates";
    static final String DESIGN_REQUEST_CONTENT = "story key of the design";
    static final String DESIGN_REQUEST_SECTION = "Test case design request";
    static final String EMPTY_REQUEST_MESSAGE = "The request has no text asking for the design.";
    static final String NO_RESULT_MESSAGE = "The agent ended without a test case design result.";
    static final String NO_PROJECT = "The test management system has no project %s.";
    static final String COMMENT_NOT_POSTED = "%s; the failure comment could not be posted: %s";

    private final TestCaseDesignAgentConfig config;
    private final Provider<VectorSearch> vectorSearch;
    private final Provider<TestManagementClient> testManagement;
    private final DesignPublisher publisher;
    private final BudgetManager budgetManager;
    private final AcceptanceCriteriaAgent acceptanceCriteriaAgent;
    private final TestStepsAgent testStepsAgent;
    private final ChatModel testCaseCreatorModel;
    private final ChatModel testCaseFixerModel;
    private final ChatModel testCaseReviewModel;
    private final ChatModel testSuiteReviewModel;
    private final DuplicateJudgeAgent duplicateJudgeAgent;
    private final ChatModel classificationModel;
    private final String classificationPrompt;
    private final StoryContext storyContext;
    private final @Nullable Refiner refiner;
    private final Map<String, String> reviewPromptSlots;
    private final Set<String> findingCategories;
    private final JiraRestClient jira;

    public TestCaseDesignTaskExecutor(@NotNull TestCaseDesignAgentConfig config, @NotNull AgentCard agentCard,
                                      @NotNull BudgetManager budgetManager, @NotNull GenAiMetrics metrics,
                                      @NotNull ModelFactory modelFactory, @NotNull Provider<VectorSearch> vectorSearch,
                                      @NotNull Provider<TestManagementClient> testManagement, @NotNull DesignPublisher publisher,
                                      @NotNull JiraRestClient jira, @NotNull List<DraftRefinement> refinements) {
        super(config, agentCard, TestCaseDesignResult.class, MAIN_OPERATION, budgetManager, metrics, modelFactory);
        this.config = config;
        this.vectorSearch = vectorSearch;
        this.testManagement = testManagement;
        this.publisher = publisher;
        this.budgetManager = budgetManager;
        var generationSettings = config.getGenerationModelSettings();
        Function<String, ChatModel> generationModel = operation -> chatModel(operation, generationSettings);
        this.acceptanceCriteriaAgent = subAgent(AcceptanceCriteriaAgent.class, AC_EXTRACTOR_OPERATION, AcceptanceCriteria.class,
                generationModel.apply(AC_EXTRACTOR_OPERATION), DesignPrompts.acceptanceCriteriaPrompt(config));
        this.testStepsAgent = subAgent(TestStepsAgent.class, STEPS_GENERATOR_OPERATION, TestStepSequences.class,
                generationModel.apply(STEPS_GENERATOR_OPERATION), DesignPrompts.testStepsPrompt(config));
        this.testCaseCreatorModel = generationModel.apply(TEST_CASE_CREATOR_OPERATION);
        this.testCaseFixerModel = generationModel.apply(TEST_CASE_FIXER_OPERATION);
        var reviewSettings = config.getReviewModelSettings();
        Function<String, ChatModel> reviewModel = operation -> chatModel(operation, reviewSettings);
        this.testCaseReviewModel = reviewModel.apply(TEST_CASE_REVIEW_OPERATION);
        this.testSuiteReviewModel = reviewModel.apply(TEST_SUITE_REVIEW_OPERATION);
        this.duplicateJudgeAgent = subAgent(DuplicateJudgeAgent.class, DUPLICATE_JUDGE_OPERATION, TestCaseDuplicateJudgement.class,
                reviewModel.apply(DUPLICATE_JUDGE_OPERATION), DesignPrompts.duplicateJudgePrompt(config));
        this.classificationModel = chatModel(CLASSIFICATION_OPERATION, config.getClassificationModelSettings());
        this.classificationPrompt = DesignPrompts.classificationPrompt(config);
        this.storyContext = new StoryContext(jira);
        this.jira = jira;
        var refinement = refinements.stream().findFirst();
        this.reviewPromptSlots = refinement.map(DraftRefinement::reviewPromptSlots).orElse(Map.of());
        this.findingCategories = Stream.concat(Arrays.stream(FindingCategory.values()).map(Enum::name),
                refinement.map(DraftRefinement::findingCategories).orElse(Set.of()).stream()).collect(toUnmodifiableSet());
        this.refiner = refinement.flatMap(present -> present.refiner(new DesignSubAgents(generationModel))).orElse(null);
    }

    private final class DesignSubAgents implements DraftRefinement.SubAgents {
        private final Function<String, ChatModel> generationModel;

        private DesignSubAgents(Function<String, ChatModel> generationModel) {
            this.generationModel = generationModel;
        }

        @Override
        public @NotNull ChatModel generationModel(@NotNull String operation) {
            return generationModel.apply(operation);
        }

        @Override
        public <A, S extends FinalResult> @NotNull A subAgent(@NotNull Class<A> agentType, @NotNull String operation,
                                                              @NotNull Class<S> resultType, @NotNull ChatModel chatModel,
                                                              @NotNull String systemPrompt, @NotNull List<?> resultTools) {
            return TestCaseDesignTaskExecutor.this.subAgent(agentType, operation, resultType, chatModel, systemPrompt, List.of(),
                    resultTools);
        }
    }

    /**
     * Reads the story and checks its project before the design's model starts, which may only route between the design's steps and
     * cannot end the design itself; a design that fails after the story was read comments the failure on the story.
     */
    @Override
    protected @NotNull TestCaseDesignResult run(@NotNull TaskRequest request) {
        var designData = request.singleData(TestCaseDesignRequest.class, DESIGN_REQUEST_CONTENT);
        var designRequest = request.contentsUnder(DESIGN_REQUEST_SECTION, EMPTY_REQUEST_MESSAGE);
        var storyKey = designData.storyKey();
        var session = new DesignSession(storyKey, designData.existingTestCasesNotUpdated());
        storyContext.readStory(session);
        try {
            if (!testManagement.get().hasProject(session.projectKey())) {
                throw new IllegalStateException(NO_PROJECT.formatted(session.projectKey()));
            }
            var tools = new DesignTools(session, generatorFor(session), reviewerFor(session), publisher,
                    testCaseKeys -> classificationAgentFor(request, session, testCaseKeys), config);
            return runMainAgent(request, new MainAgentRun<>(TestCaseDesignAgent.class, DesignPrompts.designPrompt(config, storyKey),
                    List.of(tools), List.of(new DesignResultTool(session)), Set.of(), agent -> agent.design(designRequest),
                    NO_RESULT_MESSAGE, false));
        } catch (RuntimeException failure) {
            throw reportedFailure(session, failure);
        }
    }

    /**
     * Posts the failure comment on the story, with the interrupt of a cancel cleared meanwhile, and returns the failure whose message is
     * the design's failure reason, which ends with the comment's error when the comment could not be posted.
     */
    private RuntimeException reportedFailure(DesignSession session, RuntimeException failure) {
        boolean isCancelled = Thread.interrupted();
        try {
            var reason = DesignFailureComment.reasonOf(session, failure);
            try {
                var comment = DesignFailureComment.render(session, failure, isCancelled, Instant.now());
                jira.addComment(session.storyKey(), CALLER, comment, COMMENT_RETRY_POLICY);
            } catch (RuntimeException e) {
                LOG.error("The failure comment of the design could not be posted on {}", session.storyKey(), e);
                return new IllegalStateException(COMMENT_NOT_POSTED.formatted(reason, errorMessageOf(e)), failure);
            }
            return reason.equals(errorMessageOf(failure)) ? failure : new IllegalStateException(reason, failure);
        } finally {
            if (isCancelled) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The generator of the session's test cases, whose sub-agents check their results against the session. */
    TestCaseGenerator generatorFor(@NotNull DesignSession session) {
        var testCaseCreation = subAgent(TestCaseCreationAgent.class, TEST_CASE_CREATOR_OPERATION, GeneratedTestCases.class,
                testCaseCreatorModel, DesignPrompts.testCaseCreationPrompt(config), List.of(),
                List.of(new KnownCriteriaResultTool.Creation(session)));
        var testCaseFixer = subAgent(TestCaseFixerAgent.class, TEST_CASE_FIXER_OPERATION, DesignedTestCase.class, testCaseFixerModel,
                DesignPrompts.testCaseFixerPrompt(config), List.of(), List.of(new KnownCriteriaResultTool.Fix(session)));
        var agents = new GenerationAgents(acceptanceCriteriaAgent, testStepsAgent, testCaseCreation, testCaseFixer);
        return new TestCaseGenerator(agents, storyContext, refiner, config.getFixMinSeverity(), budgetManager);
    }

    /** The reviewer of the session's test cases, whose review sub-agents check their findings against the session. */
    TestCaseReviewer reviewerFor(@NotNull DesignSession session) {
        var testCaseReview = subAgent(TestCaseReviewAgent.class, TEST_CASE_REVIEW_OPERATION, TestCaseReviewFeedback.class,
                testCaseReviewModel, DesignPrompts.testCaseReviewPrompt(config, reviewPromptSlots), List.of(),
                List.of(new ReviewResultTool.TestCase(session, findingCategories)));
        var testSuiteReview = subAgent(TestSuiteReviewAgent.class, TEST_SUITE_REVIEW_OPERATION, TestSuiteReview.class,
                testSuiteReviewModel, DesignPrompts.testSuiteReviewPrompt(config, reviewPromptSlots), List.of(),
                List.of(new ReviewResultTool.Suite(session, findingCategories)));
        var agents = new ReviewAgents(testCaseReview, testSuiteReview, duplicateJudgeAgent);
        return new TestCaseReviewer(agents, storyContext, vectorSearch.get(), config, budgetManager);
    }

    /** The classification of the saved test cases, which reports its activity to the task and whose label tool accepts only their keys. */
    ClassificationAgent classificationAgentFor(@NotNull TaskRequest request, @NotNull DesignSession session,
                                               @NotNull List<String> testCaseKeys) {
        var tools = new ClassificationTools(testManagement.get(), testCaseKeys, session);
        var setup = mainAgentSetup(request, classificationPrompt, tools);
        return subAgent(ClassificationAgent.class, CLASSIFICATION_OPERATION, ClassifiedTestCases.class, classificationModel,
                setup.systemPrompt(), setup.tools(), List.of());
    }

    /** The system prompts of the test case design's sub-agents, in the configured versions and with the prompt overrides applied. */
    public static final class DesignPrompts {
        static final String GENERATION_PROMPT_PATH = "test_case_generation";
        static final String ACCEPTANCE_CRITERIA_PROMPT_FILE = "ac_extraction_prompt.md";
        static final String TEST_STEPS_PROMPT_FILE = "steps_generation_prompt.md";
        static final String TEST_CASE_CREATION_PROMPT_FILE = "test_case_creation_prompt.md";
        static final String TEST_CASE_FIXER_PROMPT_FILE = "test_case_fixer_prompt.md";
        static final String REVIEW_PROMPT_PATH = "test_case_review";
        static final String TEST_CASE_REVIEW_PROMPT_FILE = "review_with_attachments_prompt.md";
        static final String TEST_SUITE_REVIEW_PROMPT_FILE = "test_suite_review_prompt.md";
        static final String DUPLICATE_JUDGE_PROMPT_FILE = "test_case_duplicate_judge_prompt.md";
        static final List<String> REVIEW_PROMPT_SLOTS = List.of("review_input_note", "review_instructions", "finding_category_note",
                "severity_note");

        static final String DESIGN_PROMPT_PATH = "test_case_design";
        static final String DESIGN_PROMPT_FILE = "test_case_design_prompt.md";
        static final String CLASSIFICATION_PROMPT_PATH = "test_case_classification";
        static final String CLASSIFICATION_PROMPT_FILE = "test_case_classification_prompt.md";
        static final String STORY_INSTRUCTION = "The key of the Jira user story of this design is %s.";
        private static final String TEST_TYPES = "test_types";
        // The loaded prompts end their lines with the platform's separator, so the parts are joined with it too.

        private DesignPrompts() {
        }

        /** The design workflow, then the sentence naming the story. */
        public static @NotNull String designPrompt(@NotNull TestCaseDesignAgentConfig config, @NotNull String storyKey) {
            var workflow = loadSystemPrompt(config, DESIGN_PROMPT_PATH, config.getAgentPromptVersion(), DESIGN_PROMPT_FILE);
            return String.join(PART_SEPARATOR, workflow, STORY_INSTRUCTION.formatted(storyKey));
        }

        /** The classification instructions with the label of every test type. */
        public static @NotNull String classificationPrompt(@NotNull TestCaseDesignAgentConfig config) {
            var template = loadSystemPrompt(config, CLASSIFICATION_PROMPT_PATH, config.getClassificationPromptVersion(), CLASSIFICATION_PROMPT_FILE);
            var testTypes = Arrays.stream(TestCaseType.values())
                    .map(type -> "- `%s`".formatted(type.label()))
                    .collect(joining(System.lineSeparator()));
            return PromptTemplate.from(template).apply(Map.of(TEST_TYPES, testTypes)).text();
        }

        public static @NotNull String acceptanceCriteriaPrompt(@NotNull TestCaseDesignAgentConfig config) {
            return generationPrompt(config, ACCEPTANCE_CRITERIA_PROMPT_FILE);
        }

        public static @NotNull String testStepsPrompt(@NotNull TestCaseDesignAgentConfig config) {
            return generationPrompt(config, TEST_STEPS_PROMPT_FILE);
        }

        public static @NotNull String testCaseCreationPrompt(@NotNull TestCaseDesignAgentConfig config) {
            return generationPrompt(config, TEST_CASE_CREATION_PROMPT_FILE);
        }

        public static @NotNull String testCaseFixerPrompt(@NotNull TestCaseDesignAgentConfig config) {
            return generationPrompt(config, TEST_CASE_FIXER_PROMPT_FILE);
        }

        /** The test case review instructions with each slot filled with its text, or left empty when it has none. */
        public static @NotNull String testCaseReviewPrompt(@NotNull TestCaseDesignAgentConfig config, @NotNull Map<String, String> slots) {
            return withSlots(reviewPrompt(config, TEST_CASE_REVIEW_PROMPT_FILE), slots);
        }

        /** The test suite review instructions with each slot filled with its text, or left empty when it has none. */
        public static @NotNull String testSuiteReviewPrompt(@NotNull TestCaseDesignAgentConfig config, @NotNull Map<String, String> slots) {
            return withSlots(reviewPrompt(config, TEST_SUITE_REVIEW_PROMPT_FILE), slots);
        }

        private static String withSlots(String prompt, Map<String, String> slots) {
            var filled = prompt;
            for (var slot : REVIEW_PROMPT_SLOTS) {
                filled = filled.replace("{{%s}}".formatted(slot), slots.getOrDefault(slot, ""));
            }
            return filled;
        }

        public static @NotNull String duplicateJudgePrompt(@NotNull TestCaseDesignAgentConfig config) {
            return reviewPrompt(config, DUPLICATE_JUDGE_PROMPT_FILE);
        }

        private static String generationPrompt(TestCaseDesignAgentConfig config, String fileName) {
            return loadSystemPrompt(config, GENERATION_PROMPT_PATH, config.getGenerationPromptVersion(), fileName);
        }

        private static String reviewPrompt(TestCaseDesignAgentConfig config, String fileName) {
            return loadSystemPrompt(config, REVIEW_PROMPT_PATH, config.getReviewPromptVersion(), fileName);
        }
    }
}
