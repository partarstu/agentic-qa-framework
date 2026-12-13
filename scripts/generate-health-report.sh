#!/usr/bin/env bash
#
# Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
# SPDX-License-Identifier: AGPL-3.0-only
# Full license text and warranty disclaimer: LICENSE in the repository root.
#

set -euo pipefail

if [ -z "${JAVA_HOME:-}" ]; then
    echo "ERROR: JAVA_HOME is not set. Please configure Java 27."
    exit 1
fi

OUTPUT_ARG=""
if [ "${1:-}" = "--output" ] && [ -n "${2:-}" ]; then
    OUTPUT_ARG="--output $2"
fi

cd "$(dirname "$0")/.."
mvn exec:java -pl ui_test_execution_agent \
    -Dexec.mainClass=org.quaia.knowledge_graph.service.GraphHealthReportCli \
    -Dexec.args="$OUTPUT_ARG"
