// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.clients.jira.JiraRestClient;

/** The clients of the external services that the test case design agent builds once per process. */
@Factory
class TestCaseDesignBeanFactory {

    @Bean
    JiraRestClient jiraRestClient(TestCaseDesignAgentConfig config) {
        return new JiraRestClient(config.jira(), new DocumentConversionClient(config));
    }
}
