#!/bin/bash
#
# Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
# SPDX-License-Identifier: AGPL-3.0-only
# Full license text and warranty disclaimer: LICENSE in the repository root.
#

set -euo pipefail

# Replaces the UI agent's VM with a new one that runs the published image of the plan's commit. Called by the Google Cloud
# provider (deploy/providers/gcp/apply.py) with the agent's rendered part of the deployment plan; the VM gets the marker label only
# after it was created, so a failed deployment is deployed again by the next run.
# Usage: deploy_vm.sh <workload.json>

WORKLOAD_FILE="$1"
field() {
    python3 -c 'import functools, json, sys; print(functools.reduce(lambda v, k: v[k], sys.argv[2:], json.load(open(sys.argv[1]))))' \
        "${WORKLOAD_FILE}" "$@"
}
lines() {
    python3 -c 'import json, sys; print("\n".join(f"{k}={v}" for k, v in sorted(json.load(open(sys.argv[1]))[sys.argv[2]].items())))' \
        "${WORKLOAD_FILE}" "$1"
}

PROJECT_ID=$(field target project)
ZONE=$(field target zone)
REGION="${ZONE%-*}"
IMAGE_TAG=$(field commit)
MARKER=$(field marker)
MACHINE_TYPE=$(field deployment machine_type)
BOOT_DISK_SIZE=$(field deployment disk_size)
PROVISIONING_MODEL=$(field deployment provisioning_model | tr '[:lower:]' '[:upper:]')
MAX_VM_RUN_DURATION="$(( $(field deployment max_run_hours) * 3600 ))s"
AGENT_SERVER_PORT=$(field env PORT)
PANEL_PORT=$(field deployment panel_port)
FIREWALL_PANEL_SOURCE_RANGES=$(field env PANEL_SOURCE_RANGES)

INSTANCE_NAME="ui-test-execution-agent-vm"
SERVICE_NAME="ui-test-execution-agent"
NETWORK_NAME="agent-network"
# The VM's network tag, which its firewall rules target, so that they open no port of another VM in the network.
NETWORK_TAG="ui-test-execution-agent"
STATIC_IP_ADDRESS_NAME="ui-agent-ip"
INTERNAL_IP_ADDRESS_NAME="ui-agent-internal-ip"
INTERNAL_SOURCE_RANGES="10.128.0.0/9"
IAP_SOURCE_RANGES="35.235.240.0/20"
GCE_IMAGE_FAMILY="cos-129-lts"
GCE_IMAGE_PROJECT="cos-cloud"
STARTUP_SCRIPT="ui_test_execution_agent/deployment/cloud/vm_startup_script.sh"
RENDERED_DIR=$(dirname "${WORKLOAD_FILE}")

if ! [[ "${IMAGE_TAG}" =~ ^[0-9a-f]{40}$ ]]; then
    echo "Error: the plan gives the UI agent no full commit ID, but '${IMAGE_TAG}'." >&2
    exit 1
fi
lines env > "${RENDERED_DIR}/ui-agent.env"
# ENV=SECRET_NAME lines, with "=optional" appended for a secret the agent may boot without.
python3 -c 'import json, sys; w = json.load(open(sys.argv[1])); print("\n".join(
    f"{k}={v}" + ("=optional" if k in w["optional_secrets"] else "") for k, v in sorted(w["secrets"].items())))' \
    "${WORKLOAD_FILE}" > "${RENDERED_DIR}/ui-agent.secrets"

echo "Step 1: Enabling the necessary GCP services..."
source "$(dirname "$0")/../gcp_services.sh"
enable_missing_gcp_services "${PROJECT_ID}" compute.googleapis.com containerregistry.googleapis.com secretmanager.googleapis.com

echo "Step 2: Network, addresses and firewall rules..."
if ! gcloud compute networks describe "${NETWORK_NAME}" --project="${PROJECT_ID}" &>/dev/null; then
    gcloud compute networks create "${NETWORK_NAME}" --subnet-mode=auto --mtu=1460 --bgp-routing-mode=regional --project="${PROJECT_ID}"
fi
if ! gcloud compute addresses describe "${STATIC_IP_ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}" &>/dev/null; then
    gcloud compute addresses create "${STATIC_IP_ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}" --network-tier=STANDARD
fi
# The reserved internal address keeps the agent where the orchestrator finds it after every replacement.
if ! gcloud compute addresses describe "${INTERNAL_IP_ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}" &>/dev/null; then
    gcloud compute addresses create "${INTERNAL_IP_ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}" --subnet="${NETWORK_NAME}"
fi
INTERNAL_IP=$(gcloud compute addresses describe "${INTERNAL_IP_ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}" \
    --format='value(address)')

# Only the task port (from the internal network), the operator panel (from the given ranges) and SSH (through Identity-Aware Proxy)
# are open; a rule for noVNC or one that opens other ports of the VM is deleted.
for obsolete in allow-novnc allow-app-internal; do
    if gcloud compute firewall-rules describe "${obsolete}" --project="${PROJECT_ID}" &>/dev/null; then
        echo "Deleting the firewall rule '${obsolete}'..."
        gcloud compute firewall-rules delete "${obsolete}" --project="${PROJECT_ID}" --quiet
    fi
done
upsert_rule() {
    local rule="$1" port="$2" ranges="$3"
    if gcloud compute firewall-rules describe "${rule}" --project="${PROJECT_ID}" &>/dev/null; then
        gcloud compute firewall-rules update "${rule}" --allow="tcp:${port}" --source-ranges="${ranges}" --target-tags="${NETWORK_TAG}" \
            --project="${PROJECT_ID}"
    else
        gcloud compute firewall-rules create "${rule}" --network="${NETWORK_NAME}" --allow="tcp:${port}" --source-ranges="${ranges}" \
            --target-tags="${NETWORK_TAG}" --project="${PROJECT_ID}"
    fi
}
upsert_rule allow-agent-server "${AGENT_SERVER_PORT}" "${INTERNAL_SOURCE_RANGES}"
upsert_rule allow-panel "${PANEL_PORT}" "${FIREWALL_PANEL_SOURCE_RANGES}"
upsert_rule allow-ssh 22 "${IAP_SOURCE_RANGES}"

echo "Step 3: Replacing the VM..."
COMPUTE_ACCOUNT="$(gcloud projects describe "${PROJECT_ID}" --format='value(projectNumber)')-compute@developer.gserviceaccount.com"
gcloud projects add-iam-policy-binding "${PROJECT_ID}" --member="serviceAccount:${COMPUTE_ACCOUNT}" \
    --role=roles/secretmanager.secretAccessor --condition=None > /dev/null
if gcloud compute instances describe "${INSTANCE_NAME}" --project="${PROJECT_ID}" --zone="${ZONE}" &>/dev/null; then
    echo "Deleting the VM '${INSTANCE_NAME}'..."
    gcloud compute instances delete "${INSTANCE_NAME}" --zone="${ZONE}" --project="${PROJECT_ID}" --quiet
fi
# OS Login lets the deployment check reach the container over IAP SSH with its service account's IAM roles, without stored keys.
METADATA="enable-osconfig=TRUE,enable-oslogin=TRUE,gcp-project-id=${PROJECT_ID},gcp-service-name=${SERVICE_NAME},gcp-image-tag=${IMAGE_TAG}"
gcloud beta compute instances create "${INSTANCE_NAME}" \
    --project="${PROJECT_ID}" \
    --zone="${ZONE}" \
    --machine-type="${MACHINE_TYPE}" \
    --network-interface="network-tier=STANDARD,subnet=${NETWORK_NAME},address=${STATIC_IP_ADDRESS_NAME},private-network-ip=${INTERNAL_IP}" \
    --tags="${NETWORK_TAG}" \
    --provisioning-model="${PROVISIONING_MODEL}" \
    --instance-termination-action=STOP \
    --max-run-duration="${MAX_VM_RUN_DURATION}" \
    --service-account="${COMPUTE_ACCOUNT}" \
    --scopes=https://www.googleapis.com/auth/cloud-platform \
    --image-family="${GCE_IMAGE_FAMILY}" \
    --image-project="${GCE_IMAGE_PROJECT}" \
    --boot-disk-size="${BOOT_DISK_SIZE}" \
    --boot-disk-type=pd-balanced \
    --boot-disk-device-name="${INSTANCE_NAME}" \
    --metadata="${METADATA}" \
    --metadata-from-file="startup-script=${STARTUP_SCRIPT},quaia-env=${RENDERED_DIR}/ui-agent.env,quaia-secrets=${RENDERED_DIR}/ui-agent.secrets" \
    --labels="container-vm=${GCE_IMAGE_FAMILY}"
gcloud compute instances add-labels "${INSTANCE_NAME}" --zone="${ZONE}" --project="${PROJECT_ID}" --labels="quaia_deploy_marker=${MARKER}"

EXTERNAL_IP=$(gcloud compute instances describe "${INSTANCE_NAME}" --zone="${ZONE}" --project="${PROJECT_ID}" \
    --format='value(networkInterfaces[0].accessConfigs[0].natIP)')
echo "--- Deployment Summary ---"
echo "The VM '${INSTANCE_NAME}' runs the image tag ${IMAGE_TAG}; its task port is https://${INTERNAL_IP}:${AGENT_SERVER_PORT}."
echo "Operator panel: https://${EXTERNAL_IP}:${PANEL_PORT}"
