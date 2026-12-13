@REM
@REM Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
@REM SPDX-License-Identifier: AGPL-3.0-only
@REM Full license text and warranty disclaimer: LICENSE in the repository root.
@REM

@echo off

REM IMPORTANT: Set PANEL_PASSWORD (at least 16 characters) before running this script; it is the operator panel login.
IF NOT DEFINED PANEL_PASSWORD (
    echo PANEL_PASSWORD is not set. Set it to a password of at least 16 characters, then run this script again.
    exit /b 1
)

echo Building UI agent module with Maven...
pushd ..\..\..\
call mvn clean package -P linux -pl ui_test_execution_agent -am -DskipTests
IF %ERRORLEVEL% NEQ 0 (
    echo Maven build failed. Exiting.
    popd
    exit /b 1
)
popd

REM Change to the ui_test_execution_agent directory for Docker builds
pushd ..\..\

echo Building base Docker image (Ubuntu 26.04 + VNC + Chrome)...
docker build -t ui-testing-agent-base -f deployment/Dockerfile.base deployment/

IF %ERRORLEVEL% NEQ 0 (
    echo Base Docker image build failed. Exiting.
    popd
    exit /b 1
)

echo Building application Docker image...
REM The repository root is the context, since the image also holds the embedding model of knowledge_graph_core.
docker build -t ui-test-execution-agent -f deployment/local/Dockerfile ..

IF %ERRORLEVEL% NEQ 0 (
    echo Docker image build failed. Exiting.
    popd
    exit /b 1
)

popd

echo Stopping and removing any existing container named 'ui-agent'...
docker stop ui-agent >nul 2>&1
docker rm ui-agent >nul 2>&1

echo Running Docker container...
REM The OTEL_* variables are passed through from the calling shell: without an OTLP endpoint the agent exports no metrics.
docker run -d -p 127.0.0.1:8005:8005 -p 127.0.0.1:8443:8443 -e PANEL_PASSWORD -e VNC_RESOLUTION=1920x1080 -e PORT=8005 -e AGENT_HOST=0.0.0.0 -e ANTHROPIC_API_KEY -e GOOGLE_API_KEY -e GROQ_API_KEY -e VECTOR_DB_URL -e VECTOR_DB_KEY -e HCOMPANY_ENDPOINT -e QWEN_ENDPOINT -e OTEL_SERVICE_NAME -e OTEL_EXPORTER_OTLP_ENDPOINT -e OTEL_METRICS_EXPORTER -e OTEL_METRIC_EXPORT_INTERVAL --shm-size=4g --name ui-agent ui-test-execution-agent /app/agent_startup.sh

IF %ERRORLEVEL% NEQ 0 (
    echo Docker container failed to start. Exiting.
        exit /b 1
)

echo Docker container 'ui-agent' is running.
echo Open the operator panel at http://localhost:8443 and log in with PANEL_PASSWORD.

pause
