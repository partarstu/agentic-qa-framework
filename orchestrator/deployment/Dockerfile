#
# Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
# SPDX-License-Identifier: AGPL-3.0-only
# Full license text and warranty disclaimer: LICENSE in the repository root.
#

# The dashboard UI, built from its own sources; .npmrc keeps the packages' lifecycle scripts disabled.
FROM node:24.21.0-alpine3.24 AS ui-builder
WORKDIR /ui
COPY orchestrator/ui/package*.json orchestrator/ui/.npmrc ./
RUN npm ci
COPY orchestrator/ui/ ./
RUN npm run build

# The Allure command line, which generates the HTML report of the execution results, checked against its published checksum.
FROM amazoncorretto:27.0.1-al2023-headless@sha256:50eb062ff2ecbaad147774908765c75bf33480dd80b6955b7b70b13a9457eff2 AS allure-downloader
ARG ALLURE_VERSION=2.46.2
ARG ALLURE_SHA256=43da085ce226c239c886d2818e4eec7be2a9a09ac0f3f42a6b092cdb27be696e
RUN dnf install -y unzip && dnf clean all
RUN curl -fsSL "https://github.com/allure-framework/allure2/releases/download/${ALLURE_VERSION}/allure-${ALLURE_VERSION}.zip" -o /tmp/allure.zip \
    && echo "${ALLURE_SHA256}  /tmp/allure.zip" | sha256sum -c - \
    && unzip -q /tmp/allure.zip -d /opt \
    && rm /tmp/allure.zip

FROM amazoncorretto:27.0.1-al2023-headless@sha256:50eb062ff2ecbaad147774908765c75bf33480dd80b6955b7b70b13a9457eff2

ARG ALLURE_VERSION=2.46.2
ARG APP_DIR=/app
ARG APP_LOG_DIR=${APP_DIR}/log
ARG SOURCE_JAR_PATH=orchestrator/target/orchestrator-*.jar
ARG DESTINATION_JAR_PATH=${APP_DIR}/app.jar

# The Allure command line's launcher script needs xargs (findutils).
RUN dnf install -y shadow-utils ca-certificates findutils && dnf clean all
RUN groupadd -r appgroup && useradd -r -g appgroup appuser

ENV ALLURE_HOME=/opt/allure-${ALLURE_VERSION}
ENV PATH="${ALLURE_HOME}/bin:${PATH}"
COPY --from=allure-downloader ${ALLURE_HOME} ${ALLURE_HOME}
RUN allure --version

# The report generation writes into allure-results and allure-report of the working directory; the UI is served from static next to the jar.
RUN mkdir -p ${APP_DIR} ${APP_LOG_DIR} ${APP_DIR}/allure-results ${APP_DIR}/allure-report
COPY ${SOURCE_JAR_PATH} ${DESTINATION_JAR_PATH}
COPY --from=ui-builder /ui/dist ${APP_DIR}/static
RUN chown -R appuser:appgroup ${APP_DIR}
USER appuser
WORKDIR ${APP_DIR}

ENV APP_JAR_PATH=${DESTINATION_JAR_PATH}
ENV LOG_DIR=${APP_LOG_DIR}
ENV DEPLOYMENT_ENV="cloud"
ENV TZ="Europe/Vienna"
# The orchestrator listens on AGENT_HOST and PORT, which Cloud Run sets, like every service.
ENV AGENT_HOST="0.0.0.0"
EXPOSE 8000
# Dependencies still call the deprecated sun.misc.Unsafe memory-access methods, which JDK 27 otherwise warns about (JEP 498), and
# the native libraries (ONNX Runtime, tokenizers) load through restricted methods, which a later JDK blocks without native access (JEP 472).
ENTRYPOINT ["java", "--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED", "-jar", "/app/app.jar"]
