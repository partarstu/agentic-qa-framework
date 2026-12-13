#
# Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
# SPDX-License-Identifier: AGPL-3.0-only
# Full license text and warranty disclaimer: LICENSE in the repository root.
#

# Use the custom VNC + Chrome base image
# Build the base image first: docker build -t ui-testing-agent-base -f deployment/Dockerfile.base deployment/
FROM ui-testing-agent-base:latest

ARG APP_DIR=/app
ARG APP_LOG_DIR=${APP_DIR}/log
ARG APP_SCREENSHOTS_DIR=${APP_DIR}/screenshots
ARG SOURCE_JAR_PATH=ui_test_execution_agent/target/ui-test-execution-agent-3.1.0-SNAPSHOT.jar
ARG DESTINATION_JAR_PATH=${APP_DIR}/app.jar
ARG SOURCE_MODEL_PATH=knowledge_graph_core/target/model
ARG MODEL_DIR=${APP_DIR}/local_models/granite-embedding-97m-multilingual-r2
ARG SOURCE_START_SCRIPT=ui_test_execution_agent/deployment/agent_startup.sh
ARG DESTINATION_START_SCRIPT=${APP_DIR}/agent_startup.sh
ARG JAVA_VERSION=27
ARG JAVA_PACKAGE_VERSION=1:27.0.1.1.4-1

# Switch to root user to install software
USER 0

# --- Java Installation ---
# Install a Java Runtime Environment (JRE).
# The base image is Ubuntu, so we can use apt-get.
# '-y' answers yes to any prompts.
# '&&' chains commands together.
# 'apt-get clean' removes downloaded package files to keep the image small.
RUN wget -qO - https://apt.corretto.aws/corretto.key | gpg --dearmor -o /usr/share/keyrings/corretto-keyring.gpg \
    && echo "deb [signed-by=/usr/share/keyrings/corretto-keyring.gpg] https://apt.corretto.aws stable main" > /etc/apt/sources.list.d/corretto.list \
    && apt-get update \
    && apt-get install -y java-${JAVA_VERSION}-amazon-corretto-jdk=${JAVA_PACKAGE_VERSION} \
    && apt-get install --reinstall libgtk2.0-0 -y \
    && apt-get clean
RUN java --version
RUN update-alternatives --list java

# --- Application Setup ---
# Copy Java application JAR file into the container.
COPY ${SOURCE_JAR_PATH} ${DESTINATION_JAR_PATH}
COPY ${SOURCE_MODEL_PATH} ${MODEL_DIR}
# The build fetches the model only at package, so files left by a test build alone cannot serve a check.
RUN for file in model.onnx tokenizer.json; do \
        test -s "${MODEL_DIR}/${file}" \
            || { echo "The model lacks ${file}: build it with 'mvn package -pl agent_core,ui_test_execution_agent -am'." >&2; exit 1; }; \
    done
RUN mkdir -p ${APP_LOG_DIR}
RUN chmod 777 -R ${APP_LOG_DIR}
RUN mkdir -p ${APP_SCREENSHOTS_DIR}
RUN chmod 777 -R ${APP_SCREENSHOTS_DIR}

# This script will be executed after the main VNC and desktop services are running.
COPY ${SOURCE_START_SCRIPT} ${DESTINATION_START_SCRIPT}
RUN chmod 777 ${DESTINATION_START_SCRIPT}

# --- Environment Variables ---
ENV APP_JAR_PATH=${DESTINATION_JAR_PATH}
ENV DISPLAY=:1
ENV BROWSER_COMMAND="google-chrome-stable"
ENV SCREENSHOTS_SAVE_FOLDER="${APP_SCREENSHOTS_DIR}"
ENV LOG_DIR=${APP_LOG_DIR}
ENV KNOWLEDGE_EMBEDDING_MODEL_PATH=${MODEL_DIR}
ENV DEPLOYMENT_ENV="local"
ENV SCREEN_RECORDING_FOLDER="${APP_DIR}/log/videos"

# Operator panel: plain HTTP, published on the host's loopback only; PANEL_PASSWORD is passed at runtime
ENV PANEL_HOST="0.0.0.0"
ENV VNC_SOCKET_PATH="/tmp/xvnc.sock"
EXPOSE 8005 8443

# Screenshot and bounding box settings
ENV BBOX_SCREENSHOT_LONGEST_ALLOWED_DIMENSION_PIXELS="2576"
ENV BBOX_SCREENSHOT_MAX_SIZE_MEGAPIXELS="3.7"
ENV BOUNDING_BOX_ALREADY_NORMALIZED="false"

# Debug and logging settings
ENV DEBUG_MODE="true"
ENV LOG_LEVEL="DEBUG"
ENV logging.level.dev.langchain4j="INFO"
ENV EXECUTION_MODE="UNATTENDED"

# DB Element Selection Agent
ENV DB_ELEMENT_SELECTION_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV DB_ELEMENT_SELECTION_AGENT_MODEL_PROVIDER="anthropic"
ENV ELEMENT_CANDIDATE_SELECTION_AGENT_PROMPT_VERSION="v1.0.0"

# Element Bounding Box Agent
ENV ELEMENT_BOUNDING_BOX_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV ELEMENT_BOUNDING_BOX_AGENT_MODEL_PROVIDER="anthropic"
ENV ELEMENT_BOUNDING_BOX_AGENT_PROMPT_VERSION="v1.0.0"

# Element Selection Agent
ENV ELEMENT_SELECTION_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV ELEMENT_SELECTION_AGENT_MODEL_PROVIDER="anthropic"
ENV ELEMENT_SELECTION_AGENT_PROMPT_VERSION="v1.0.0"

# Knowledge Collection Element Resolution Agent
ENV KNOWLEDGE_COLLECTION_ELEMENT_RESOLUTION_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV KNOWLEDGE_COLLECTION_ELEMENT_RESOLUTION_AGENT_MODEL_PROVIDER="anthropic"
ENV KNOWLEDGE_COLLECTION_ELEMENT_RESOLUTION_AGENT_PROMPT_VERSION="v1.0.0"

# Knowledge Suggestion Agent
ENV KNOWLEDGE_SUGGESTION_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV KNOWLEDGE_SUGGESTION_AGENT_MODEL_PROVIDER="anthropic"
ENV KNOWLEDGE_SUGGESTION_AGENT_PROMPT_VERSION="v1.0.0"

# Precondition Agent
ENV PRECONDITION_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV PRECONDITION_AGENT_MODEL_PROVIDER="anthropic"
ENV PRECONDITION_AGENT_PROMPT_VERSION="v1.0.0"

# Precondition Verification Agent
ENV PRECONDITION_VERIFICATION_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV PRECONDITION_VERIFICATION_AGENT_MODEL_PROVIDER="anthropic"
ENV PRECONDITION_VERIFICATION_AGENT_PROMPT_VERSION="v1.0.0"

# Test Case Extraction Agent

# Test Step Action Agent
ENV TEST_STEP_ACTION_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV TEST_STEP_ACTION_AGENT_MODEL_PROVIDER="anthropic"
ENV TEST_STEP_ACTION_AGENT_PROMPT_VERSION="v1.0.0"

# Test Step Verification Agent
ENV TEST_STEP_VERIFICATION_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV TEST_STEP_VERIFICATION_AGENT_MODEL_PROVIDER="anthropic"
ENV TEST_STEP_VERIFICATION_AGENT_PROMPT_VERSION="v1.0.0"

# UI Element Description Extraction Agent
ENV UI_ELEMENT_DESCRIPTION_EXTRACTION_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV UI_ELEMENT_DESCRIPTION_EXTRACTION_AGENT_MODEL_PROVIDER="anthropic"
ENV UI_ELEMENT_DESCRIPTION_EXTRACTION_AGENT_PROMPT_VERSION="v1.0.0"

# UI Element Description Matcher Agent
ENV UI_ELEMENT_DESCRIPTION_MATCHER_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV UI_ELEMENT_DESCRIPTION_MATCHER_AGENT_MODEL_PROVIDER="anthropic"
ENV UI_ELEMENT_DESCRIPTION_MATCHER_AGENT_PROMPT_VERSION="v1.0.0"

# UI State Check Agent
ENV UI_STATE_CHECK_AGENT_MODEL_NAME="claude-haiku-5-5"
ENV UI_STATE_CHECK_AGENT_MODEL_PROVIDER="anthropic"
ENV UI_STATE_CHECK_AGENT_PROMPT_VERSION="v1.0.0"

# API Keys and Endpoints
# ANTHROPIC_API_KEY and GOOGLE_API_KEY passed at runtime from host environment
# GROQ_API_KEY passed at runtime from host environment
# Vector DB (VECTOR_DB_URL and VECTOR_DB_KEY passed at runtime from host environment)
ENV GOOGLE_LOCATION=""
ENV GOOGLE_PROJECT=""
ENV GROQ_ENDPOINT="https://api.groq.com/openai/v1"