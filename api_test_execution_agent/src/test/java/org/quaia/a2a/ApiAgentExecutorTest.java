// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.avaje.inject.BeanScope;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.ApiAgentRequestScopeFactory;
import org.quaia.ApiTestAgent;
import org.quaia.ApiTestAgentConfig;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.config.TelemetrySettings;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.ModelPricing;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.quaia.core.utils.JsonMappers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;

@ExtendWith(MockitoExtension.class)
class ApiAgentExecutorTest {
    private static final TestCase TEST_CASE = new TestCase("Ping", List.of(), List.of(), List.of(new TestStep("Ping", List.of(), "")));

    @Test
    void executeTestCase_shouldDelegateToApiTestAgent() {
        ApiAgentRequestScopeFactory requestScopeFactory = mock(ApiAgentRequestScopeFactory.class);
        BeanScope requestScope = mock(BeanScope.class);
        ApiTestAgent apiTestAgent = mock(ApiTestAgent.class);
        ApiAgentExecutor executor = executor(requestScopeFactory);
        TestExecutionResult expectedResult = mock(TestExecutionResult.class);

        when(requestScopeFactory.create(any(StreamingEventEmitter.class))).thenReturn(requestScope);
        when(requestScope.get(ApiTestAgent.class)).thenReturn(apiTestAgent);
        when(apiTestAgent.executeTestCase(TEST_CASE)).thenReturn(expectedResult);

        TestExecutionResult result = executor.executeTestCase(TEST_CASE, StreamingEventEmitter.NOOP);

        assertThat(result).isSameAs(expectedResult);
        verify(requestScopeFactory).create(any(StreamingEventEmitter.class));
        verify(requestScope).get(ApiTestAgent.class);
        verify(apiTestAgent).executeTestCase(TEST_CASE);
        verify(requestScope).close();
    }

    @Test
    void execute_shouldStreamTheStepAsStepRunJson_andCompleteWithTheFailedPreconditionAsTheErrorOfTheTestCaseRunJson() throws Exception {
        ApiAgentRequestScopeFactory requestScopeFactory = mock(ApiAgentRequestScopeFactory.class);
        BeanScope requestScope = mock(BeanScope.class);
        ApiTestAgent apiTestAgent = mock(ApiTestAgent.class);
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getTaskId()).thenReturn("task-1");
        when(requestContext.getMessage()).thenReturn(Message.builder().role(Message.Role.ROLE_USER)
                .parts(List.of(new DataPart(JsonMappers.toData(TEST_CASE)))).messageId("m-1").build());
        AgentEmitter emitter = mock(AgentEmitter.class);
        when(emitter.newAgentMessage(anyList(), any())).thenAnswer(invocation -> Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(invocation.<List<Part<?>>>getArgument(0)).messageId("m-2").build());
        var start = Instant.parse("2026-11-18T08:05:03Z");
        var step = new TestStepResult(new TestStep("Send GET /ping", null, "Status 200"), FAILURE, "Status 500", null, start, null);
        var precondition = new PreconditionResult("Create a user", false, "User service down", start, start);
        var result = new TestExecutionResult("Ping", ERROR, List.of(precondition), List.of(step), start, start, "User service down", null,
                null);
        var streamedEmitter = new AtomicReference<StreamingEventEmitter>();
        when(requestScopeFactory.create(any(StreamingEventEmitter.class))).thenAnswer(invocation -> {
            streamedEmitter.set(invocation.getArgument(0));
            return requestScope;
        });
        when(requestScope.get(ApiTestAgent.class)).thenReturn(apiTestAgent);
        when(apiTestAgent.executeTestCase(TEST_CASE)).thenAnswer(_ -> {
            streamedEmitter.get().emitPreconditionResult(precondition);
            streamedEmitter.get().emitStepResult(step);
            return result;
        });

        executor(requestScopeFactory).execute(requestContext, emitter);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> stepParts = ArgumentCaptor.forClass(List.class);
        verify(emitter).addArtifact(stepParts.capture(), isNull(), eq("testStepResult"), isNull());
        var stepJson = ((TextPart) stepParts.getValue().getFirst()).text();
        assertThat(JsonMappers.fromJson(stepJson, StepRun.class)).isEqualTo(new StepRun("Send GET /ping", List.of(), "Status 200", "",
                FAILURE, "Status 500", Instant.parse("2026-11-18T08:05:03+00:00"), null));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> preconditionParts = ArgumentCaptor.forClass(List.class);
        verify(emitter).addArtifact(preconditionParts.capture(), isNull(), eq("preconditionResult"), isNull());
        assertThat(((TextPart) preconditionParts.getValue().getFirst()).text())
                .contains("\"precondition\":\"Create a user\"", "\"errorMessage\":\"User service down\"");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> finalParts = ArgumentCaptor.forClass(List.class);
        verify(emitter).addArtifact(finalParts.capture(), isNull(), eq("agentExecutionResult"), isNull());
        var resultJson = ((TextPart) finalParts.getValue().getFirst()).text();
        assertThat(resultJson).isEqualTo(JsonMappers.toJson(TestCaseRun.of(result)));
        var resultNode = new ObjectMapper().readTree(resultJson);
        assertThat(resultNode.path("testExecutionStatus").textValue()).isEqualTo("ERROR");
        assertThat(resultNode.path("generalErrorMessage").textValue()).isEqualTo("User service down");
        assertThat(resultNode.has("preconditionResults")).isFalse();
    }

    private static ApiAgentExecutor executor(ApiAgentRequestScopeFactory requestScopeFactory) {
        var config = mock(ApiTestAgentConfig.class);
        when(config.getModelName()).thenReturn("google-gla:gemini-3.8-flash");
        when(config.telemetry()).thenReturn(new TelemetrySettings(null, null, new ModelPricing(Map.of())));
        return new ApiAgentExecutor(requestScopeFactory, mock(BudgetManager.class), mock(GenAiMetrics.class), mock(AgentCard.class),
                config);
    }
}
