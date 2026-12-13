// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentExtension;
import org.a2aproject.sdk.spec.AgentInterface;

import java.util.List;

/** Agent cards of streaming test agents. */
final class TestAgentCards {
    private TestAgentCards() {
    }

    static AgentCard card(String name, String url) {
        return cardBuilder(name, List.of(), List.of(new AgentInterface("JSONRPC", url))).build();
    }

    static AgentCard.Builder cardBuilder(String name, List<AgentExtension> extensions, List<AgentInterface> interfaces) {
        return AgentCard.builder()
                .name(name)
                .description("A test agent")
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder().streaming(true).extensions(extensions).build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .supportedInterfaces(interfaces);
    }
}
