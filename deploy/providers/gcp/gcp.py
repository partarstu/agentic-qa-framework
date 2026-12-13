# SPDX-FileCopyrightText: 2025-2026 Taras Paruta (partarstu@gmail.com)
#
# SPDX-License-Identifier: AGPL-3.0-only

"""What the Google Cloud provider's commands share: the resource names of the workloads and the gcloud calls that read them."""

import json
import shutil
import subprocess
from collections.abc import Mapping

MARKER_LABEL = "quaia_deploy_marker"
SYNC_JOB = "rag-sync-job"
VM_NAMES = {"ui-test-execution-agent": "ui-test-execution-agent-vm", "neo4j-vm": "neo4j-knowledge-vm-reliable"}
THIRD_PARTY_IMAGE_NAMES = {"atlassian-mcp-server": "mcp-atlassian"}
_NOT_FOUND = ("NOT_FOUND", "could not be found", "was not found", "cannot be found")


def gcloud(*args: str, check: bool = True) -> subprocess.CompletedProcess:
    # On Windows the CLI is gcloud.cmd, which a process started without a shell finds only by its full path.
    executable = shutil.which("gcloud") or "gcloud"
    return subprocess.run([executable, *args], capture_output=True, text=True, encoding="utf-8", check=check)


def vm_name(workload: str) -> str:
    return VM_NAMES.get(workload, workload)


def image_of(name: str, workload: Mapping, project: str) -> str:
    """The image a workload runs: published for the commit, mirrored from a third-party registry, or third-party as it is."""
    if workload.get("commit"):
        return f"gcr.io/{project}/{name}:{workload['commit']}"
    image = workload["deployment"]["image"]
    if name in THIRD_PARTY_IMAGE_NAMES:
        return f"gcr.io/{project}/{THIRD_PARTY_IMAGE_NAMES[name]}:{workload['version']}"
    return image if ":" in image.rsplit("/", 1)[-1] else f"{image}:{workload['version']}"


def describe(name: str, workload: Mapping) -> dict | None:
    """The deployed state of a workload in its target: its marker, whether it serves and whether its latest deployment failed."""
    target = workload["target"]
    if workload["kind"] == "vm":
        command = ["compute", "instances", "describe", vm_name(name), f"--zone={target['zone']}"]
    else:
        command = ["run", "jobs" if workload["kind"] == "job" else "services", "describe", name, f"--region={target['region']}"]
    result = gcloud(*command, f"--project={target['project']}", "--format=json", check=False)
    if result.returncode != 0:
        if any(text in result.stderr for text in _NOT_FOUND):
            return None
        return {"marker": None, "readable": False, "serving": False, "latestFailed": False, "version": None}
    resource = json.loads(result.stdout)
    if workload["kind"] == "vm":
        labels = resource.get("labels", {})
        return {"marker": labels.get(MARKER_LABEL), "readable": True, "serving": True, "latestFailed": False, "version": None}
    labels = resource.get("metadata", {}).get("labels", {})
    status = resource.get("status", {})
    ready = any(condition.get("type") == "Ready" and condition.get("status") == "True" for condition in status.get("conditions", []))
    latest_failed = workload["kind"] == "service" and (
            not ready or status.get("latestCreatedRevisionName") != status.get("latestReadyRevisionName"))
    containers = resource.get("spec", {}).get("template", {}).get("spec", {}).get("containers", [{}])
    image = containers[0].get("image", "") if containers else ""
    return {"marker": labels.get(MARKER_LABEL), "readable": True, "serving": ready or workload["kind"] == "job",
            "latestFailed": latest_failed, "version": image.rsplit(":", 1)[-1] if ":" in image else None}
