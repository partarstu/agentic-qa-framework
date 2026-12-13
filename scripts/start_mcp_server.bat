@REM
@REM Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
@REM SPDX-License-Identifier: AGPL-3.0-only
@REM Full license text and warranty disclaimer: LICENSE in the repository root.
@REM

@echo off
setlocal

REM Starts the local Atlassian MCP server at http://localhost:9000/mcp (ATLASSIAN_MCP_SERVER_URL), the transport the agents use.
REM The image tag matches the deployed server (the version of atlassian-mcp-server in deploy/manifest.yaml); ATLASSIAN_MCP_IMAGE_TAG overrides it.

set ENV_FILE=%~dp0.env.mcp
if not exist "%ENV_FILE%" (
    echo Missing %ENV_FILE%: create it with JIRA_URL, JIRA_USERNAME, JIRA_API_TOKEN and the other server settings, see README.md.
    exit /b 1
)
if not defined ATLASSIAN_MCP_IMAGE_TAG set ATLASSIAN_MCP_IMAGE_TAG=0.24.7

docker rm -f atlassian-mcp-server >nul 2>&1
docker run -d --name atlassian-mcp-server --rm -p 127.0.0.1:9000:9000 --env-file "%ENV_FILE%" ghcr.io/sooperset/mcp-atlassian:%ATLASSIAN_MCP_IMAGE_TAG% --transport streamable-http --port 9000 -v
if errorlevel 1 exit /b 1
echo Started atlassian-mcp-server in the background: docker logs -f atlassian-mcp-server shows its output, docker stop atlassian-mcp-server stops it.
