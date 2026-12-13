#!/bin/bash
#
# Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
# SPDX-License-Identifier: AGPL-3.0-only
# Full license text and warranty disclaimer: LICENSE in the repository root.
#

set -e

# Runs on the UI agent's VM at every boot. The deployment puts the agent's resolved settings (quaia-env, KEY=VALUE lines) and its
# secret references (quaia-secrets, ENV=SECRET_NAME lines, ENV=SECRET_NAME=optional for an optional one) into the VM's metadata; the
# values of the secrets are read from Secret Manager here, in their latest version, so no secret value is part of the metadata, the
# image or a command line.

METADATA_URL="http://metadata.google.internal/computeMetadata/v1/instance"
metadata() {
    curl -s -f "${METADATA_URL}/$1" -H "Metadata-Flavor: Google"
}

PROJECT_ID=$(metadata attributes/gcp-project-id)
SERVICE_NAME=$(metadata attributes/gcp-service-name)
IMAGE_TAG=$(metadata attributes/gcp-image-tag)
AGENT_INTERNAL_IP=$(metadata network-interfaces/0/ip)
AGENT_EXTERNAL_IP=$(metadata network-interfaces/0/access-configs/0/external-ip)
ENV_FILE=/var/lib/quaia/agent.env
mkdir -p /var/lib/quaia
metadata attributes/quaia-env > "${ENV_FILE}"
SECRET_REFERENCES=$(metadata attributes/quaia-secrets)
AGENT_SERVER_PORT=$(grep '^PORT=' "${ENV_FILE}" | cut -d= -f2-)
PANEL_PORT=$(grep '^PANEL_PORT=' "${ENV_FILE}" | cut -d= -f2-)

# --- Docker Authentication ---
echo "Configuring Docker to authenticate with Google Container Registry..."
mkdir -p /tmp/.docker
export DOCKER_CONFIG=/tmp/.docker
docker-credential-gcr configure-docker

# Registry pulls on a freshly booted VM fail transiently while the network and the credential helper settle, and with
# `set -e` a single failed pull would abort the whole boot.
PULL_ATTEMPTS=10
PULL_RETRY_DELAY_SECONDS=15
retry() {
    local attempt
    for ((attempt = 1; attempt <= PULL_ATTEMPTS; attempt++)); do
        if "$@"; then
            return 0
        fi
        if ((attempt == PULL_ATTEMPTS)); then
            break
        fi
        echo "Attempt ${attempt}/${PULL_ATTEMPTS} of '$*' failed, retrying in ${PULL_RETRY_DELAY_SECONDS}s..."
        sleep "${PULL_RETRY_DELAY_SECONDS}"
    done
    echo "'$*' failed after ${PULL_ATTEMPTS} attempts." | tee /dev/ttyS0
    return 1
}

# The image is only used to read secrets, so the tiny :alpine variant (core gcloud) is enough. The image from Google's own
# registry avoids Docker Hub, which rate-limits anonymous pulls.
CLOUD_SDK_IMAGE="gcr.io/google.com/cloudsdktool/google-cloud-cli:alpine"
retry docker pull "${CLOUD_SDK_IMAGE}"

# --- Secrets: a missing or empty one stops the boot, unless it is optional (a model provider's key the agent may not use) ---
echo "Fetching secrets from Secret Manager..."
SECRET_ARGS=()
while IFS='=' read -r ENV_NAME SECRET_NAME REQUIREMENT; do
    [ -n "${ENV_NAME}" ] || continue
    VALUE=$(docker run --rm "${CLOUD_SDK_IMAGE}" gcloud secrets versions access latest --secret="${SECRET_NAME}" \
        --project="${PROJECT_ID}" 2>/dev/null || echo "")
    if [ -z "${VALUE}" ] && [ "${REQUIREMENT}" = "optional" ]; then
        echo "WARNING: The optional secret ${SECRET_NAME} is missing or empty in Secret Manager; the agent starts without it." \
            | tee /dev/ttyS0 >&2
        continue
    fi
    if [ -z "${VALUE}" ]; then
        echo "ERROR: The secret ${SECRET_NAME} is missing or empty in Secret Manager." | tee /dev/ttyS0 >&2
        exit 1
    fi
    # Secrets reach the container by name (-e NAME without a value), so no secret appears in the docker run arguments.
    export "${ENV_NAME}=${VALUE}"
    SECRET_ARGS+=(-e "${ENV_NAME}")
done <<< "${SECRET_REFERENCES}"

# --- Run the agent ---
mkdir -p /var/log/ui-test-execution-agent
chmod 777 /var/log/ui-test-execution-agent
docker rm -f "${SERVICE_NAME}" >/dev/null 2>&1 || true
AGENT_IMAGE="gcr.io/${PROJECT_ID}/${SERVICE_NAME}:${IMAGE_TAG}"
retry docker pull "${AGENT_IMAGE}"
echo "Running the Docker container..."
docker run -d --name "${SERVICE_NAME}" --shm-size=4g --log-driver=gcplogs \
    -p "${AGENT_SERVER_PORT}:${AGENT_SERVER_PORT}" \
    -p "${PANEL_PORT}:${PANEL_PORT}" \
    -v /var/log/ui-test-execution-agent:/app/log \
    --env-file "${ENV_FILE}" \
    "${SECRET_ARGS[@]}" \
    -e AGENT_HOST="0.0.0.0" \
    -e EXTERNAL_URL="https://${AGENT_INTERNAL_IP}:${AGENT_SERVER_PORT}" \
    -e PANEL_HOST="0.0.0.0" \
    -e PANEL_EXTERNAL_URL="https://${AGENT_EXTERNAL_IP}:${PANEL_PORT}" \
    -e VNC_SOCKET_PATH="/tmp/xvnc.sock" \
    -e SCREEN_RECORDING_FOLDER="/app/log/videos" \
    -e logging.level.dev.langchain4j="INFO" \
    "${AGENT_IMAGE}" /app/agent_startup.sh
echo "Container '${SERVICE_NAME}' is starting."

# Reclaim boot-disk space now that the agent container runs and its image is referenced (so it is kept): drop the spent
# cloud-sdk image used for secrets and any superseded versions.
echo "Pruning unused Docker images to reclaim boot-disk space..."
docker image prune -af || true
