@REM
@REM Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
@REM SPDX-License-Identifier: AGPL-3.0-only
@REM Full license text and warranty disclaimer: LICENSE in the repository root.
@REM

@echo off
setlocal

if "%JAVA_HOME%"=="" (
    echo ERROR: JAVA_HOME is not set. Please configure Java 27.
    exit /b 1
)

set OUTPUT_ARG=
if not "%1"=="" (
    if "%1"=="--output" (
        set OUTPUT_ARG=--output %2
    )
)

cd /d "%~dp0\.."
mvn exec:java -pl ui_test_execution_agent ^
    -Dexec.mainClass=org.quaia.knowledge_graph.service.GraphHealthReportCli ^
    -Dexec.args="%OUTPUT_ARG%"

endlocal
