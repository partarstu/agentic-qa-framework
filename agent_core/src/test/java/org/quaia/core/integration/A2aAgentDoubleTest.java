// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import org.a2aproject.sdk.spec.AgentSkill;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.integration.A2aAgentDouble.CardInfo;

import java.time.Duration;
import java.util.List;

import static org.a2aproject.sdk.spec.A2AMethods.SEND_STREAMING_MESSAGE_METHOD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.integration.A2aAgentDouble.completedWith;
import static org.quaia.core.integration.A2aAgentDouble.inTask;
import static org.quaia.core.integration.A2aAgentDouble.logUpdate;
import static org.quaia.core.integration.A2aAgentDouble.usageUpdate;
import static org.quaia.core.integration.A2aTaskEvents.artifactLines;
import static org.quaia.core.integration.A2aTaskEvents.artifactText;
import static org.quaia.core.integration.A2aTaskEvents.readJson;
import static org.quaia.core.integration.A2aTaskEvents.taskIdOf;
import static org.quaia.core.integration.A2aTestClient.freePort;

class A2aAgentDoubleTest {
    private static final AgentSkill SKILL = AgentSkill.builder().id("review").name("Review").description("Reviews").tags(List.of("qa"))
            .build();

    private A2aAgentDouble agent;

    @AfterEach
    void stop() {
        agent.close();
    }

    @Test
    void onPort_shouldServeItsCardOnThePort() {
        int port = freePort();
        agent = A2aAgentDouble.onPort(port, new CardInfo("Reviewer", "Model: m, Version: 2.0, Skill: Review", "2.0", List.of(SKILL)));

        var card = readJson(new A2aTestClient(agent.baseUrl()).get("/.well-known/agent-card.json", null).body());

        assertThat(agent.baseUrl()).endsWith(":%d".formatted(port));
        assertThat(card.path("name").asText()).isEqualTo("Reviewer");
        assertThat(card.path("version").asText()).isEqualTo("2.0");
        assertThat(card.path("description").asText()).isEqualTo("Model: m, Version: 2.0, Skill: Review");
        assertThat(card.path("skills").get(0).path("id").asText()).isEqualTo("review");
    }

    @Test
    void answerEachMessage_shouldStreamTheEventsOfTheMessageInItsOwnTask_withLogAndUsageArtifacts() {
        agent = new A2aAgentDouble();
        agent.answerEachMessage(message -> inTask("task-%s".formatted(message.path("messageId").asText()), completedWith(
                logUpdate("Reviewer", "Review started", "Review done"), usageUpdate("{\"inputTokens\": 3}"))));

        // The double serves A2A 1.0's method name, as the agents it stands for do, not the 0.3 one of A2aTestClient#messageStreamRequest.
        var request = """
                {"jsonrpc": "2.0", "id": "1", "method": "%s", "params": {"message": {"messageId": "m-7", "role": "ROLE_USER",
                "parts": [{"text": "Review"}]}}}""".formatted(SEND_STREAMING_MESSAGE_METHOD);

        var events = new A2aTestClient(agent.baseUrl()).runToTheEnd(request, null, "TASK_STATE_COMPLETED", Duration.ofSeconds(5));

        assertThat(taskIdOf(events)).isEqualTo("task-m-7");
        assertThat(artifactLines(events, "logs")).extracting(line -> "%s|%s|%s".formatted(line.path("agentName").asText(),
                line.path("level").asText(), line.path("message").asText())).containsExactly("Reviewer|INFO|Review started",
                "Reviewer|INFO|Review done");
        assertThat(artifactText(events, "agentUsage")).isEqualTo("{\"inputTokens\": 3}");
        assertThat(agent.sentMessages()).extracting(message -> message.path("messageId").asText()).containsExactly("m-7");
    }
}
