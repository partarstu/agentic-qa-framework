# SPDX-FileCopyrightText: 2025-2026 Taras Paruta (partarstu@gmail.com)
#
# SPDX-License-Identifier: AGPL-3.0-only

"""Applies a deployment plan through Cloud Build (cloudbuild.yaml next to this file), waits for it and reports the failed workloads."""

import base64
import json
import subprocess
import sys
import tarfile
import tempfile
import time
from pathlib import Path

from gcp import SYNC_JOB, gcloud

REPOSITORY = Path(__file__).resolve().parents[3]
BUILD_CONFIG = Path(__file__).resolve().with_name("cloudbuild.yaml")
POLL_SECONDS = 30
MAX_FAILED_READINGS = 10
FINISHED = {"SUCCESS", "FAILURE", "INTERNAL_ERROR", "TIMEOUT", "CANCELLED", "EXPIRED"}


def main() -> None:
    plan_path = Path(sys.argv[1]).resolve()
    plan = json.loads(plan_path.read_text(encoding="utf-8"))
    if not plan["actions"] and SYNC_JOB not in plan["workloads"]:
        return
    project = next(iter(plan["workloads"].values()))["target"]["project"]
    relative_plan = plan_path.relative_to(REPOSITORY).as_posix()
    with tempfile.TemporaryDirectory() as directory:
        source = _source_archive(plan_path, relative_plan, Path(directory))
        build_id = gcloud("builds", "submit", "--async", f"--project={project}", f"--config={BUILD_CONFIG}",
                          f"--substitutions=_PLAN={relative_plan}", "--format=value(id)", str(source)).stdout.strip()
    print(f"Submitted Cloud Build {build_id}: {', '.join(a['action'] + ' ' + a['workload'] for a in plan['actions']) or 'no deployment, only the sync job grant'}")
    print(f"Logs: {gcloud('builds', 'describe', build_id, f'--project={project}', '--format=value(logUrl)', check=False).stdout.strip()}")
    build = _await(build_id, project)
    if build["status"] == "SUCCESS":
        print(f"Cloud Build {build_id} succeeded.")
        return
    report = _step_output(build)
    if not report.get("error"):
        report = {"failed": report.get("failed") or [action["workload"] for action in plan["actions"]]}
    (plan_path.parent / "result.json").write_text(json.dumps(report), encoding="utf-8")
    print(f"Cloud Build {build_id} ended with {build['status']}.", file=sys.stderr)
    sys.exit(1)


def _source_archive(plan_path: Path, relative_plan: str, directory: Path) -> Path:
    """The build's source: the repository's tracked files as the working tree holds them, and the plan; nothing git ignores or doesn't track."""
    names = subprocess.run(["git", "ls-files", "-z"], cwd=REPOSITORY, capture_output=True, check=True).stdout.decode("utf-8").split("\0")
    archive = directory / "source.tgz"
    with tarfile.open(archive, "w:gz") as tar:
        for name in names:
            if name and (REPOSITORY / name).is_file():
                tar.add(REPOSITORY / name, arcname=name)
        tar.add(plan_path, arcname=relative_plan)
    return archive


def _await(build_id: str, project: str) -> dict:
    """The finished build; a reading of its state may fail now and then, but not MAX_FAILED_READINGS times in a row."""
    failed_readings = 0
    while True:
        described = gcloud("builds", "describe", build_id, f"--project={project}", "--format=json", check=False)
        if described.returncode == 0:
            failed_readings = 0
            build = json.loads(described.stdout)
            if build.get("status") in FINISHED:
                return build
        else:
            failed_readings += 1
            if failed_readings == MAX_FAILED_READINGS:
                sys.exit(f"The state of Cloud Build {build_id} could not be read {MAX_FAILED_READINGS} times in a row: "
                         f"{described.stderr.strip()}")
            print(f"Reading the state of Cloud Build {build_id} failed, retrying: {described.stderr.strip()}", file=sys.stderr)
        time.sleep(POLL_SECONDS)


def _step_output(build: dict) -> dict:
    """The refusal of the preflight step or the failed workloads of the apply step, whichever the build got to report."""
    for output in build.get("results", {}).get("buildStepOutputs", []):
        if output:
            return json.loads(base64.b64decode(output))
    return {}


if __name__ == "__main__":
    main()
