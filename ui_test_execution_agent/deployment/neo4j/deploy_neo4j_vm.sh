#!/bin/bash
#
# Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
# SPDX-License-Identifier: AGPL-3.0-only
# Full license text and warranty disclaimer: LICENSE in the repository root.
#

set -euo pipefail

# Replaces the knowledge database's VM: the data disk is created only when it is missing and never deleted, a snapshot of
# it is taken while no VM has it attached, the credentials are created on the first deployment only, and every deployment stores the
# database's internal address as the latest version of VECTOR_DB_URL. Called by the Google Cloud provider
# (deploy/providers/gcp/apply.py) with the database's rendered part of the deployment plan; the VM gets the marker label only after it
# was created, so a failed deployment is deployed again by the next run.
# Usage: deploy_neo4j_vm.sh <workload.json>

WORKLOAD_FILE="$1"
field() {
    python3 -c 'import functools, json, sys; print(functools.reduce(lambda v, k: v[k], sys.argv[2:], json.load(open(sys.argv[1]))))' \
        "${WORKLOAD_FILE}" "$@"
}

PROJECT_ID=$(field target project)
ZONE=$(field target zone)
REGION="${ZONE%-*}"
MARKER=$(field marker)
NEO4J_IMAGE=$(field deployment image)
MACHINE_TYPE=$(field deployment machine_type)
BOOT_DISK_SIZE=$(field deployment disk_size)
DATA_DISK_SIZE=$(field deployment data_disk_size)
PROVISIONING_MODEL=$(field deployment provisioning_model | tr '[:lower:]' '[:upper:]')
MAX_VM_RUN_DURATION="$(( $(field deployment max_run_hours) * 3600 ))s"
NEO4J_HEAP_SIZE=$(field env NEO4J_HEAP_SIZE)
NEO4J_PAGECACHE_SIZE=$(field env NEO4J_PAGECACHE_SIZE)

INSTANCE_NAME="neo4j-knowledge-vm-reliable"
DATA_DISK_NAME="neo4j-data-disk-reliable"
NETWORK_NAME="agent-network"
# The VM's network tag, which its firewall rule targets, so that the rule opens no port of another VM in the network.
NETWORK_TAG="neo4j-knowledge"
STATIC_IP_ADDRESS_NAME="neo4j-knowledge-ip"
INTERNAL_IP_ADDRESS_NAME="neo4j-knowledge-internal-ip"
NEO4J_BOLT_PORT=7687
NEO4J_HTTP_PORT=7474
# The internal network and, for operators, Identity-Aware Proxy TCP forwarding; every deployment resets the rule to these.
NEO4J_SOURCE_RANGES="10.128.0.0/9,35.235.240.0/20"
DATA_DISK_SNAPSHOTS_TO_KEEP=5
GCE_IMAGE_FAMILY="cos-129-lts"
ADDRESS_SECRET="VECTOR_DB_URL"

secret_has_version() {
    gcloud secrets versions access latest --secret="$1" --project="${PROJECT_ID}" &>/dev/null
}
secret_exists() {
    gcloud secrets describe "$1" --project="${PROJECT_ID}" &>/dev/null
}

echo "Step 1: Checking GCP services..."
source "$(dirname "$0")/../gcp_services.sh"
enable_missing_gcp_services "${PROJECT_ID}" compute.googleapis.com secretmanager.googleapis.com

echo "Step 2: Credentials..."
DATA_DISK_EXISTED=false
if gcloud compute disks describe "${DATA_DISK_NAME}" --project="${PROJECT_ID}" --zone="${ZONE}" &>/dev/null; then
    DATA_DISK_EXISTED=true
fi
# Credentials without a data disk in this zone mean the database lives elsewhere (another zone, or a disk to restore); a new empty
# disk would silently replace it as VECTOR_DB_URL.
if [ "${DATA_DISK_EXISTED}" = false ] && secret_exists VECTOR_DB_KEY; then
    echo "Error: the secret VECTOR_DB_KEY exists, but the zone ${ZONE} has no data disk ${DATA_DISK_NAME}. Restore the database's disk" \
        "into this zone (README.md, Moving to another region or zone) or delete NEO4J_USERNAME and VECTOR_DB_KEY to start an empty" \
        "database." >&2
    exit 1
fi
for secret in NEO4J_USERNAME VECTOR_DB_KEY; do
    if secret_exists "${secret}" && ! secret_has_version "${secret}"; then
        echo "Error: the secret ${secret} exists but has no accessible version." >&2
        exit 1
    fi
    # The database on an existing disk keeps the password it was created with and ignores a new one.
    if [ "${DATA_DISK_EXISTED}" = true ] && ! secret_exists "${secret}"; then
        echo "Error: the secret ${secret} is missing while the data disk ${DATA_DISK_NAME} holds a database. Restore the credentials" \
            "that the database holds into ${secret}; no new ones are generated." >&2
        exit 1
    fi
done
if ! secret_exists NEO4J_USERNAME; then
    echo -n "neo4j" | gcloud secrets create NEO4J_USERNAME --project="${PROJECT_ID}" --replication-policy=automatic --data-file=-
fi
if ! secret_exists VECTOR_DB_KEY; then
    head -c 32 /dev/urandom | base64 | tr -dc 'a-zA-Z0-9' | head -c 24 \
        | gcloud secrets create VECTOR_DB_KEY --project="${PROJECT_ID}" --replication-policy=automatic --data-file=-
    echo "Created the generated password in VECTOR_DB_KEY."
fi
COMPUTE_ACCOUNT="$(gcloud projects describe "${PROJECT_ID}" --format='value(projectNumber)')-compute@developer.gserviceaccount.com"
gcloud projects add-iam-policy-binding "${PROJECT_ID}" --member="serviceAccount:${COMPUTE_ACCOUNT}" \
    --role=roles/secretmanager.secretAccessor --condition=None > /dev/null

echo "Step 3: Data disk, addresses and firewall rule..."
if [ "${DATA_DISK_EXISTED}" = false ]; then
    gcloud compute disks create "${DATA_DISK_NAME}" --project="${PROJECT_ID}" --zone="${ZONE}" --size="${DATA_DISK_SIZE}" --type=pd-balanced
fi
if ! gcloud compute addresses describe "${STATIC_IP_ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}" &>/dev/null; then
    gcloud compute addresses create "${STATIC_IP_ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}" --network-tier=STANDARD
fi
if ! gcloud compute addresses describe "${INTERNAL_IP_ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}" &>/dev/null; then
    gcloud compute addresses create "${INTERNAL_IP_ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}" --subnet="${NETWORK_NAME}"
fi
INTERNAL_IP=$(gcloud compute addresses describe "${INTERNAL_IP_ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}" \
    --format='value(address)')
if gcloud compute firewall-rules describe allow-neo4j --project="${PROJECT_ID}" &>/dev/null; then
    gcloud compute firewall-rules update allow-neo4j --allow="tcp:${NEO4J_BOLT_PORT},tcp:${NEO4J_HTTP_PORT}" --source-ranges="${NEO4J_SOURCE_RANGES}" \
        --target-tags="${NETWORK_TAG}" --project="${PROJECT_ID}"
else
    gcloud compute firewall-rules create allow-neo4j --network="${NETWORK_NAME}" --allow="tcp:${NEO4J_BOLT_PORT},tcp:${NEO4J_HTTP_PORT}" \
        --source-ranges="${NEO4J_SOURCE_RANGES}" --target-tags="${NETWORK_TAG}" --project="${PROJECT_ID}"
fi

echo "Step 4: Replacing the VM..."
if gcloud compute instances describe "${INSTANCE_NAME}" --project="${PROJECT_ID}" --zone="${ZONE}" &>/dev/null; then
    gcloud compute instances delete "${INSTANCE_NAME}" --zone="${ZONE}" --project="${PROJECT_ID}" --quiet
fi
if [ "${DATA_DISK_EXISTED}" = true ]; then
    SNAPSHOT_NAME="neo4j-data-${BUILD_ID:-$(date -u +%Y%m%d-%H%M%S)}"
    gcloud compute snapshots create "${SNAPSHOT_NAME}" --project="${PROJECT_ID}" --source-disk="${DATA_DISK_NAME}" --source-disk-zone="${ZONE}"
fi
METADATA="enable-osconfig=TRUE,gcp-project-id=${PROJECT_ID},NEO4J_IMAGE=${NEO4J_IMAGE},NEO4J_HEAP_SIZE=${NEO4J_HEAP_SIZE}"
METADATA+=",NEO4J_PAGECACHE_SIZE=${NEO4J_PAGECACHE_SIZE},NEO4J_BOLT_PORT=${NEO4J_BOLT_PORT},DATA_DISK_NAME=${DATA_DISK_NAME}"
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
    --image-project=cos-cloud \
    --boot-disk-size="${BOOT_DISK_SIZE}" \
    --boot-disk-type=pd-balanced \
    --boot-disk-device-name="${INSTANCE_NAME}" \
    --disk="name=${DATA_DISK_NAME},device-name=${DATA_DISK_NAME},mode=rw,boot=no" \
    --metadata-from-file=startup-script=ui_test_execution_agent/deployment/neo4j/neo4j_vm_startup.sh \
    --metadata="${METADATA}" \
    --labels="container-vm=${GCE_IMAGE_FAMILY}"
gcloud compute instances add-labels "${INSTANCE_NAME}" --zone="${ZONE}" --project="${PROJECT_ID}" --labels="quaia_deploy_marker=${MARKER}"

echo "Step 5: Publishing the database's address..."
ADDRESS="bolt://${INTERNAL_IP}:${NEO4J_BOLT_PORT}"
if ! secret_exists "${ADDRESS_SECRET}"; then
    gcloud secrets create "${ADDRESS_SECRET}" --project="${PROJECT_ID}" --replication-policy=automatic
fi
if [ "$(gcloud secrets versions access latest --secret="${ADDRESS_SECRET}" --project="${PROJECT_ID}" 2>/dev/null || true)" != "${ADDRESS}" ]; then
    echo -n "${ADDRESS}" | gcloud secrets versions add "${ADDRESS_SECRET}" --project="${PROJECT_ID}" --data-file=-
fi

echo "Keeping the newest ${DATA_DISK_SNAPSHOTS_TO_KEEP} snapshots of '${DATA_DISK_NAME}'..."
gcloud compute snapshots list --project="${PROJECT_ID}" --filter="name~^neo4j-data- AND sourceDisk~/disks/${DATA_DISK_NAME}\$" \
    --sort-by=~creationTimestamp --format='value(name)' \
    | tail -n +$((DATA_DISK_SNAPSHOTS_TO_KEEP + 1)) \
    | while read -r OLD_SNAPSHOT; do gcloud compute snapshots delete "${OLD_SNAPSHOT}" --project="${PROJECT_ID}" --quiet; done \
    || echo "WARNING: Pruning the old snapshots failed; delete them manually." >&2

echo "--- Neo4j Deployment Summary ---"
echo "Bolt URI (internal, stored in ${ADDRESS_SECRET}): ${ADDRESS}"
echo "Operators reach both database ports through Identity-Aware Proxy tunnels (Bolt, and the HTTP Browser):"
for PORT in "${NEO4J_BOLT_PORT}" "${NEO4J_HTTP_PORT}"; do
    echo "  gcloud compute start-iap-tunnel ${INSTANCE_NAME} ${PORT} --local-host-port=localhost:${PORT} --zone=${ZONE} --project=${PROJECT_ID}"
done
