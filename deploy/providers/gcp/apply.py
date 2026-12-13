# SPDX-FileCopyrightText: 2025-2026 Taras Paruta (partarstu@gmail.com)
#
# SPDX-License-Identifier: AGPL-3.0-only

"""Applies a deployment plan in Cloud Build: ``preflight`` checks what the actions need, ``mirror`` lists the third-party images to copy
into the project's registry, ``apply`` runs every action at once and records the failed workloads as the step's output.

The provider-neutral deployment properties become gcloud options here: ingress internal/public, egress private/all/none, sizing,
timeouts, ports, startup probes, container arguments, the service account and the bucket volumes whose bucket, folder and mount path come from settings.
"""

import json
import os
import re
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from gcp import MARKER_LABEL, SYNC_JOB, THIRD_PARTY_IMAGE_NAMES, gcloud, image_of

NETWORK = "agent-network"
ORCHESTRATOR = "orchestrator"

DATABASE_ADDRESS_SECRET = "VECTOR_DB_URL"
UI_AGENT = "ui-test-execution-agent"
DATABASE = "neo4j-vm"
VM_SCRIPTS = {UI_AGENT: "ui_test_execution_agent/deployment/cloud/deploy_vm.sh",
              DATABASE: "ui_test_execution_agent/deployment/neo4j/deploy_neo4j_vm.sh"}
DATABASE_WAIT_SECONDS = 1200
DATABASE_POLL_SECONDS = 15
RESULT_FILE = Path("deploy/rendered/apply-result.json")
_BOLT_HOST = re.compile(r"^[a-z+]+://([^:/]+)")


def main() -> None:
    command, plan_path = sys.argv[1], Path(sys.argv[2])
    plan = json.loads(plan_path.read_text(encoding="utf-8"))
    {"preflight": preflight, "mirror": mirror, "apply": apply}[command](plan, plan_path)


def preflight(plan: dict, _: Path) -> None:
    """Stops the build before anything changes when a published image is missing or a secret that a deployed workload references
    has no accessible, non-empty latest version, also for the deployments the run hands over later (the orchestrator's)."""
    missing = []
    referenced = {}
    for action in plan["actions"] + plan["later"]:
        if action["action"] != "deploy":
            continue
        name, workload = action["workload"], plan["workloads"][action["workload"]]
        project = workload["target"]["project"]
        if workload.get("commit"):
            image = image_of(name, workload, project)
            if gcloud("container", "images", "describe", image, check=False).returncode != 0:
                missing.append(f"the image {image}")
        referenced |= {secret: project for secret in workload["secrets"].values()}
    secrets = sorted(referenced.items())
    with ThreadPoolExecutor(max_workers=max(1, len(secrets))) as pool:
        values = list(pool.map(lambda entry: _latest_secret_value(*entry), secrets))
    unusable = [secret for (secret, _), value in zip(secrets, values) if not value]
    if unusable:
        missing.append(f"an accessible, non-empty latest version of the secrets {', '.join(unusable)}")
    if missing:
        message = "The deployment needs " + "; ".join(missing) + "."
        _write_step_output({"error": message})
        sys.exit(message)


def mirror(plan: dict, plan_path: Path) -> None:
    """Writes ``<source> <copy>`` lines for the third-party images the docker step copies into the project's registry."""
    lines = []
    for action in plan["actions"]:
        name = action["workload"]
        if action["action"] == "deploy" and name in THIRD_PARTY_IMAGE_NAMES:
            workload = plan["workloads"][name]
            source = f"{workload['deployment']['image']}:{workload['version']}"
            lines.append(f"{source} {image_of(name, workload, workload['target']['project'])}")
    (plan_path.parent / "mirror.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")


def apply(plan: dict, plan_path: Path) -> None:
    """Runs the actions at once, a service that reads the database after a database replacement; a failure lets the others finish and is the
    step's output."""
    actions = plan["actions"]
    # Such a service starts and awaits the database's VM, which a replacement in the same plan deletes and recreates meanwhile.
    database_replaced = any(action["workload"] == DATABASE for action in actions)
    after_database = [action for action in actions if database_replaced and _reads_database(plan["workloads"][action["workload"]])]
    failed = _run_all([action for action in actions if action not in after_database], plan, plan_path)
    if after_database and DATABASE in failed:
        print(f"Not deploying {', '.join(action['workload'] for action in after_database)}: the deployment of the knowledge database failed.")
    elif after_database:
        failed += _run_all(after_database, plan, plan_path)
    if SYNC_JOB in plan["workloads"] and not _grant_sync_job(plan):
        failed.append(SYNC_JOB)
    result = json.dumps({"failed": failed})
    RESULT_FILE.write_text(result, encoding="utf-8")
    _write_step_output({"failed": failed})
    print("Failed deployments: " + ", ".join(failed) if failed else "Every action of the plan succeeded.")


def _write_step_output(output: dict) -> None:
    """Hands the step's outcome to submit.py, which reads it from the finished build."""
    output_dir = os.environ.get("BUILDER_OUTPUT")
    if output_dir:
        Path(output_dir, "output").write_text(json.dumps(output), encoding="utf-8")


def _run_all(actions: list[dict], plan: dict, plan_path: Path) -> list[str]:
    """Runs the actions at once and returns the workloads whose action failed."""
    with ThreadPoolExecutor(max_workers=max(1, len(actions))) as pool:
        outcomes = list(pool.map(lambda action: _run(action, plan, plan_path), actions))
    return [action["workload"] for action, succeeded in zip(actions, outcomes) if not succeeded]


def _run(action: dict, plan: dict, plan_path: Path) -> bool:
    name = action["workload"]
    workload = plan["workloads"][name]
    try:
        if action["action"] == "restart":
            _restart(name, workload)
        elif action["action"] == "update-image":
            _update_image(name, workload, action["version"])
        elif workload["kind"] == "vm":
            _deploy_vm(name, workload, plan_path)
        elif workload["kind"] == "job":
            _deploy_job(name, workload)
        else:
            if _reads_database(workload):
                _await_database(workload["target"]["project"])
            _deploy_service(name, workload)
        print(f"== {name}: {action['action']} done")
        return True
    # Whatever fails, a failed gcloud call included, fails this workload alone and is reported as its failure.
    except Exception as exc:
        print(f"== {name}: {action['action']} FAILED: {exc}")
        return False


def _call(*args: str) -> None:
    result = gcloud(*args, check=False)
    print(result.stdout + result.stderr)
    if result.returncode != 0:
        raise RuntimeError(f"gcloud {args[0]} {args[1]} {args[2]} ended with {result.returncode}")


def _env_file(name: str, workload: dict) -> str:
    path = Path(f"deploy/rendered/{name}.env.json")
    path.write_text(json.dumps(workload["env"]), encoding="utf-8")
    return str(path)


def _secrets_value(workload: dict) -> str:
    return ",".join(f"{key}={secret}:latest" for key, secret in sorted(workload["secrets"].items()))


def _deploy_service(name: str, workload: dict) -> None:
    deployment, target = workload["deployment"], workload["target"]
    options = [f"--image={image_of(name, workload, target['project'])}", f"--project={target['project']}",
               f"--region={target['region']}", "--platform=managed", "--allow-unauthenticated",
               f"--ingress={'all' if deployment['ingress'] == 'public' else 'internal'}",
               f"--memory={deployment['memory']}", f"--cpu={deployment['cpu']}", f"--min-instances={deployment['min_instances']}",
               f"--max-instances={deployment['max_instances']}", f"--concurrency={deployment['concurrency']}",
               f"--timeout={deployment['timeout']}", f"--port={deployment['port']}", f"--env-vars-file={_env_file(name, workload)}",
               f"--update-labels={MARKER_LABEL}={workload['marker']}"]
    options += _egress_options(deployment["egress"])
    if deployment.get("service_account"):
        options.append(f"--service-account={_service_account(deployment['service_account'], target['project'])}")
    if workload["secrets"]:
        options.append(f"--set-secrets={_secrets_value(workload)}")
    if deployment.get("args"):
        options.append("--args=" + ",".join(deployment["args"]))
    probe = deployment.get("startup_probe")
    if probe:
        options.append(f"--startup-probe=httpGet.path={probe['path']},periodSeconds={probe['period_seconds']},"
                       f"failureThreshold={probe['failure_threshold']},timeoutSeconds={probe['timeout_seconds']}")
    options += _volume_options(deployment.get("volumes", []), workload["env"])
    _call("beta", "run", "deploy", name, *options)


def _deploy_job(name: str, workload: dict) -> None:
    deployment, target = workload["deployment"], workload["target"]
    options = [f"--image={image_of(name, workload, target['project'])}", f"--project={target['project']}",
               f"--region={target['region']}", f"--tasks={deployment['tasks']}", f"--max-retries={deployment['max_retries']}",
               f"--task-timeout={deployment['timeout']}", f"--memory={deployment['memory']}", f"--cpu={deployment['cpu']}",
               f"--env-vars-file={_env_file(name, workload)}", f"--labels={MARKER_LABEL}={workload['marker']}"]
    options += _egress_options(deployment["egress"])
    if workload["secrets"]:
        options.append(f"--set-secrets={_secrets_value(workload)}")
    _call("run", "jobs", "deploy", name, *options)


def _egress_options(egress: str) -> list[str]:
    if egress == "none":
        return []
    route = "private-ranges-only" if egress == "private" else "all-traffic"
    return [f"--network={NETWORK}", f"--subnet={NETWORK}", f"--vpc-egress={route}"]


def _volume_options(volumes: list[dict], env: dict) -> list[str]:
    """Cloud Storage volumes whose bucket and mount path have values; a volume without them is left out."""
    options = []
    for volume in volumes:
        bucket = env.get(volume.get("bucket_setting", ""), "")
        mount_path = volume.get("mount_path") or env.get(volume.get("mount_path_setting", ""), "")
        if not bucket or not mount_path:
            continue
        folder = env.get(volume.get("folder_setting", ""), "")
        mount_options = f",mount-options=only-dir={folder}" if folder else ""
        options += [f"--add-volume=type=cloud-storage,name={volume['name']},bucket={bucket}{mount_options}",
                    f"--add-volume-mount=volume={volume['name']},mount-path={mount_path}"]
    return options


def _update_image(name: str, workload: dict, version: str) -> None:
    """Copies Qdrant's storage into the backups of its bucket, then gives the service the new image and nothing else."""
    target, env = workload["target"], workload["env"]
    bucket, folder = env["BUCKET_NAME"], env["QDRANT_STORAGE_FOLDER"]
    build = os.environ.get("BUILD_ID", "manual")
    _call("storage", "cp", "--recursive", f"gs://{bucket}/{folder}", f"gs://{bucket}/qdrant-backups/{build}/",
          f"--project={target['project']}")
    print(f"Copied the Qdrant storage to gs://{bucket}/qdrant-backups/{build}/")
    _call("run", "services", "update", name, f"--project={target['project']}", f"--region={target['region']}",
          f"--image={workload['deployment']['image']}:{version}",
          f"--update-labels={MARKER_LABEL}={workload['marker']}")


def _restart(name: str, workload: dict) -> None:
    target = workload["target"]
    print("Restarting the orchestrator, so that its discovery fetches the agents' new cards.")
    _call("run", "services", "update", name, f"--project={target['project']}", f"--region={target['region']}",
          f"--update-env-vars=QUAIA_AGENTS_DEPLOYED_BY_BUILD={os.environ.get('BUILD_ID', 'manual')}")


def _deploy_vm(name: str, workload: dict, plan_path: Path) -> None:
    """Runs the VM's deploy script with the workload's rendered part of the plan; the script replaces the VM and labels it."""
    workload_file = plan_path.parent / f"{name}.workload.json"
    workload_file.write_text(json.dumps(workload | {"name": name}), encoding="utf-8")
    result = subprocess.run(["bash", VM_SCRIPTS[name], str(workload_file)], check=False)
    if result.returncode != 0:
        raise RuntimeError(f"{VM_SCRIPTS[name]} ended with {result.returncode}")


def _service_account(name: str, project: str) -> str:
    return f"{name}@{project}.iam.gserviceaccount.com"


def _grant_sync_job(plan: dict) -> bool:
    """Lets the orchestrator's identity (the one this run deploys it with, else the deployed one, else the default compute identity)
    run the sync job with overrides."""
    target = plan["workloads"][SYNC_JOB]["target"]
    declared = plan["workloads"].get(ORCHESTRATOR, {}).get("deployment", {}).get("service_account")
    if declared:
        identity = _service_account(declared, target["project"])
    else:
        described = gcloud("run", "services", "describe", ORCHESTRATOR, f"--project={target['project']}",
                           f"--region={target['region']}", "--format=value(spec.template.spec.serviceAccountName)", check=False)
        identity = described.stdout.strip() if described.returncode == 0 else ""
    if not identity:
        number = gcloud("projects", "describe", target["project"], "--format=value(projectNumber)", check=False)
        if number.returncode != 0:
            print(f"The project number of {target['project']} cannot be read: {number.stderr.strip()}")
            return False
        identity = f"{number.stdout.strip()}-compute@developer.gserviceaccount.com"
    result = gcloud("run", "jobs", "add-iam-policy-binding", SYNC_JOB, f"--project={target['project']}",
                    f"--region={target['region']}", f"--member=serviceAccount:{identity}",
                    "--role=roles/run.jobsExecutorWithOverrides", check=False)
    print(result.stdout + result.stderr)
    return result.returncode == 0


def _latest_secret_value(secret: str, project: str) -> str:
    """The latest version of a secret, empty when it is missing, not accessible or blank; the value is never printed."""
    result = gcloud("secrets", "versions", "access", "latest", f"--secret={secret}", f"--project={project}", check=False)
    return result.stdout.strip() if result.returncode == 0 else ""


def _reads_database(workload: dict) -> bool:
    return workload["kind"] == "service" and DATABASE_ADDRESS_SECRET in workload["secrets"].values()


def _await_database(project: str) -> None:
    """Starts the knowledge database's VM when it is stopped and waits until Neo4j reports that it runs at the stored address."""
    match = _BOLT_HOST.match(_latest_secret_value(DATABASE_ADDRESS_SECRET, project))
    if not match:
        raise ValueError(f"The secret {DATABASE_ADDRESS_SECRET} holds no Bolt address.")
    host = match.group(1)
    listed = gcloud("compute", "instances", "list", f"--project={project}", f"--filter=networkInterfaces[0].networkIP={host}",
                    "--format=value(name,zone.basename(),status)").stdout.split()
    if len(listed) < 3:
        raise ValueError(f"No VM of the project has the internal address {host} of the knowledge database.")
    vm, zone, status = listed[:3]
    if status != "RUNNING":
        print(f"Starting the knowledge database's VM {vm} ({status})...")
        _call("compute", "instances", "start", vm, f"--zone={zone}", f"--project={project}")
    deadline = time.monotonic() + DATABASE_WAIT_SECONDS
    while time.monotonic() < deadline:
        serial = gcloud("compute", "instances", "get-serial-port-output", vm, f"--zone={zone}", f"--project={project}", check=False)
        if f"Neo4j is running on bolt://{host}:" in serial.stdout:
            print(f"Neo4j is running on the VM {vm}.")
            return
        time.sleep(DATABASE_POLL_SECONDS)
    raise RuntimeError(f"Neo4j on the VM {vm} did not report running within {DATABASE_WAIT_SECONDS // 60} minutes.")


if __name__ == "__main__":
    main()
