// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import org.junit.jupiter.api.Test;

import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.net.http.HttpClient.Version.HTTP_2;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.model.OpenAiCompatibleHttpClients.httpClientBuilderFor;
import static org.quaia.core.model.OpenAiCompatibleHttpClients.httpVersionFor;

class OpenAiCompatibleHttpClientsTest {

    @Test
    void httpVersionFor_shouldBeHttp11_whenEndpointIsCleartext() {
        assertThat(httpVersionFor("http://localhost:18000/v1/")).isEqualTo(HTTP_1_1);
        assertThat(httpVersionFor("HTTP://10.0.0.5:8000/v1")).isEqualTo(HTTP_1_1);
        assertThat(httpVersionFor(" http://vllm:8000/v1/ ")).isEqualTo(HTTP_1_1);
    }

    @Test
    void httpVersionFor_shouldKeepJdkDefault_whenEndpointIsNotCleartext() {
        assertThat(httpVersionFor("https://model-service-abc123-ez.a.run.app/v1/")).isEqualTo(HTTP_2);
        assertThat(httpVersionFor("YOUR_QWEN_ENDPOINT_HERE")).isEqualTo(HTTP_2);
        assertThat(httpVersionFor("")).isEqualTo(HTTP_2);
    }

    @Test
    void httpClientBuilderFor_shouldBuildClientSpeakingHttp11_whenEndpointIsCleartext() {
        var httpClient = httpClientBuilderFor("http://localhost:18000/v1/").httpClientBuilder().build();

        assertThat(httpClient.version()).isEqualTo(HTTP_1_1);
    }

    @Test
    void httpClientBuilderFor_shouldBuildClientSpeakingHttp2_whenEndpointIsTls() {
        var httpClient = httpClientBuilderFor("https://api.openai.com/v1/").httpClientBuilder().build();

        assertThat(httpClient.version()).isEqualTo(HTTP_2);
    }
}
