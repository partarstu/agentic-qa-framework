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
# Copy your Java application JAR file into the container, create logs folder with corresponding access rights.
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
# Only static/essential environment variables are defined here.
# All agent-specific configuration is passed at runtime via deployment scripts.
ENV APP_JAR_PATH=${DESTINATION_JAR_PATH}
ENV DISPLAY=:1
ENV BROWSER_COMMAND="google-chrome-stable"
ENV SCREENSHOTS_SAVE_FOLDER="${APP_SCREENSHOTS_DIR}"
ENV LOG_DIR=${APP_LOG_DIR}
ENV KNOWLEDGE_EMBEDDING_MODEL_PATH=${MODEL_DIR}
ENV DEPLOYMENT_ENV="cloud"
ENV SCREEN_RECORDING_FOLDER="${APP_DIR}/log/videos"