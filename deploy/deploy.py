# SPDX-FileCopyrightText: 2025-2026 Taras Paruta (partarstu@gmail.com)
#
# SPDX-License-Identifier: AGPL-3.0-only

"""Deploys QuAIA's workloads from one provider-neutral configuration through the provider its environment names.

README.md (*Cloud Deployment*) describes the configuration, the resolution order and the provider contract.
"""

import argparse
import hashlib
import json
import os
import re
import string
import subprocess
import sys
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path

import yaml

RUNTIME_OVERRIDE_PREFIX = "QUAIA_DEPLOY_OVERRIDE_"
_SETTING_NAME = re.compile(r"[A-Z][A-Z0-9_]*")
WORKLOAD_SEPARATOR = "__"
ORCHESTRATOR = "orchestrator"
ATLASSIAN_MCP_SERVER = "atlassian-mcp-server"
QDRANT = "qdrant-vector-db"
DEFAULT_CHOICE = "default"
ALL_OPTIONAL_CHOICE = "all-optional"
KINDS = ("service", "job", "vm")
SELECTIONS = ("always", "optional", "single")
IMAGE_ONLY = "image-only"
MAIN_BRANCH_REFS = ("origin/main", "main")
_COMMIT = re.compile(r"[0-9a-f]{40}")
_RELEASE = re.compile(r"v?(\d+)\.(\d+)\.(\d+)")
# Labels on Google Cloud allow lowercase letters, digits, underscores and dashes, up to 63 characters.
_LABEL_INVALID_CHARACTERS = re.compile(r"[^a-z0-9_-]")
_LABEL_MAX_LENGTH = 63
_HASH_LENGTH = 16


class DeploymentError(Exception):
    """An invalid configuration or input, or a failed deployment; its message names the offending items."""


@dataclass(frozen=True, slots=True)
class Provider:
    name: str
    directory: Path
    identity: Mapping[str, str]
    inspect: list[str]
    deploy: list[str]
    unchanged: list[str]


@dataclass(frozen=True, slots=True)
class RunInputs:
    commit: str | None
    versions: Mapping[str, str]
    runtime: Mapping[str, str]
    ci: Mapping[str, str]


def load_configuration(path: Path) -> dict:
    """The configuration, each workload with the settings list ``settings/<workload>.txt`` next to it as its ``reads``."""
    try:
        configuration = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
        for name, workload in configuration.get("services", {}).items():
            settings_list = path.parent / "settings" / f"{name}.txt"
            workload["reads"] = settings_list.read_text(encoding="utf-8").split() if settings_list.exists() else []
        return configuration
    except (OSError, yaml.YAMLError) as exc:
        raise DeploymentError(f"The deployment configuration {path} cannot be read: {exc}") from exc


def provider_of(configuration: Mapping, configuration_dir: Path, environment: Mapping) -> Provider:
    name = str(environment.get("platform", ""))
    location = configuration.get("providers", {}).get(name)
    if not location:
        raise DeploymentError(f"Unknown cloud provider: {name!r}")
    directory = (configuration_dir / str(location)).resolve()
    try:
        definition = yaml.safe_load((directory / "provider.yaml").read_text(encoding="utf-8"))
        return Provider(name, directory, definition["identity"], list(definition["inspect"]), list(definition["deploy"]),
                        list(definition.get("unchanged") or []))
    except (OSError, yaml.YAMLError, TypeError, KeyError) as exc:
        raise DeploymentError(f"The definition of the cloud provider {name!r} in {directory} cannot be read: {exc!r}") from exc


def environment_of(configuration: Mapping, name: str) -> Mapping:
    environment = configuration.get("environments", {}).get(name)
    if environment is None:
        raise DeploymentError(f"Unknown environment: {name!r}")
    return environment


def workload_of(configuration: Mapping, name: str) -> Mapping:
    workload = configuration.get("services", {}).get(name)
    if workload is None:
        raise DeploymentError(f"Unknown workload: {name!r}")
    return workload


def target_of(environment: Mapping, environ: Mapping[str, str]) -> dict[str, str]:
    """The environment's project, region and zone; each may reference an environment variable as ``${NAME}``."""
    target = {}
    for field in ("project", "region", "zone"):
        try:
            target[field] = string.Template(str(environment.get(field) or "")).substitute(environ).strip()
        except KeyError as exc:
            raise DeploymentError(f"The target {field} references the unset variable {exc.args[0]!r}.") from exc
    for field in ("project", "region"):
        if not target[field]:
            raise DeploymentError(f"The environment's target {field} has no value.")
    return target


def ci_variables(path: Path, configuration: Mapping) -> tuple[dict[str, str], list[str]]:
    """The CI system's variables that name a setting of some workload, as run values, and the names of the others."""
    try:
        variables = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise DeploymentError(f"The CI variables file {path} cannot be read: {exc}") from exc
    if not isinstance(variables, dict) or not all(isinstance(value, str) for value in variables.values()):
        raise DeploymentError(f"The CI variables file {path} must hold one JSON object of text values.")
    declared = _declared_keys(configuration)
    return {name: value for name, value in variables.items() if name in declared}, sorted(set(variables) - declared)


def runtime_overrides(environ: Mapping[str, str]) -> dict[str, str]:
    return {key.removeprefix(RUNTIME_OVERRIDE_PREFIX): value for key, value in environ.items()
            if key.startswith(RUNTIME_OVERRIDE_PREFIX)}


def render(configuration: Mapping, name: str, environment: Mapping, target: Mapping[str, str], provider: Provider,
           inputs: RunInputs) -> dict:
    """Resolves one workload for one environment into what its provider deploys."""
    workload = workload_of(configuration, name)
    kind = workload.get("kind")
    if kind not in KINDS:
        raise DeploymentError(f"Workload {name!r} has the kind {kind!r}; the kinds are {', '.join(KINDS)}.")
    version = str(inputs.versions.get(name) or workload.get("version") or "")
    if not version:
        raise DeploymentError(f"Workload {name!r} declares no version.")
    env = _resolved_env(configuration, name, workload, environment, target, provider, inputs, version)
    deployment = _resolved_deployment(workload, environment)
    secrets = _secrets(configuration, name, workload, environment)
    optional = set(configuration.get("optional_secrets", []))
    built_from_commit = workload.get("image") == "commit"
    commit = inputs.commit if built_from_commit else None
    hashed = {"env": env, "secrets": secrets, "deployment": deployment, "commit": commit}
    rendered = {
        "kind": kind,
        "version": version,
        "agent": bool(workload.get("agent", False)),
        "update": workload.get("update", "deploy"),
        "env": env,
        "secrets": secrets,
        "optional_secrets": sorted(key for key, secret in secrets.items() if secret in optional),
        "deployment": deployment,
        "target": _workload_target(name, kind, target),
        "marker": _marker(version, hashed),
    }
    if commit:
        rendered["commit"] = commit
    return rendered


def _resolved_env(configuration: Mapping, name: str, workload: Mapping, environment: Mapping, target: Mapping[str, str],
                  provider: Provider, inputs: RunInputs, version: str) -> dict[str, str]:
    identity = {provider.identity["project"]: target["project"], provider.identity["region"]: target["region"]}
    env = _strings(configuration.get("shared_defaults", {})) | _strings(workload.get("env", {}))
    declared_by_workload = set(env) | set(identity) | _reads(configuration, name, workload)
    declared_by_configuration = _declared_keys(configuration) | set(identity)
    env |= identity
    env |= _applicable("Environment override", environment.get("overrides", {}), declared_by_configuration, declared_by_workload)
    global_values, workload_values = _split_runtime(configuration, inputs.runtime, name)
    env |= _applicable("Run value", global_values, declared_by_configuration, declared_by_workload)
    env |= _applicable("Run value", workload_values, declared_by_configuration, declared_by_workload)
    env |= _applicable("CI variable", inputs.ci, declared_by_configuration, declared_by_workload)
    placeholders = {"{project}": target["project"], "{region}": target["region"], "{version}": version}
    resolved = {}
    for key, value in sorted(env.items()):
        if value:
            for placeholder, replacement in placeholders.items():
                value = value.replace(placeholder, replacement)
            resolved[key] = value
    return resolved


def _split_runtime(configuration: Mapping, runtime: Mapping[str, str], name: str) -> tuple[dict[str, str], dict[str, str]]:
    """The run's values for every workload, and those given for this workload alone (``<WORKLOAD>__<KEY>``); a value for a workload
    the configuration doesn't declare is an error."""
    prefix = _runtime_prefix(name)
    declared_prefixes = [_runtime_prefix(workload) for workload in configuration.get("services", {})]
    global_values, workload_values = {}, {}
    for key, value in runtime.items():
        if key.startswith(prefix):
            workload_values[key.removeprefix(prefix)] = value
        elif WORKLOAD_SEPARATOR not in key:
            global_values[key] = value
        elif not any(key.startswith(declared) for declared in declared_prefixes):
            raise DeploymentError(f"Run value {key!r} is given for a workload that the configuration doesn't declare.")
    return global_values, workload_values


def _runtime_prefix(name: str) -> str:
    return name.upper().replace("-", "_") + WORKLOAD_SEPARATOR


def _declared_keys(configuration: Mapping) -> set[str]:
    declared = set(configuration.get("shared_defaults", {}))
    for name, workload in configuration.get("services", {}).items():
        declared |= set(workload.get("env", {})) | _reads(configuration, name, workload)
    return declared


def _reads(configuration: Mapping, name: str, workload: Mapping) -> set[str]:
    """The settings on the workload's settings list, without the declared secrets, which are never settings."""
    invalid = [entry for entry in workload.get("reads", []) if not _SETTING_NAME.fullmatch(entry)]
    if invalid:
        raise DeploymentError(f"The settings list of {name!r} holds {invalid[0]!r}, which is no setting name.")
    return set(workload.get("reads", [])) - set(configuration.get("secrets", []))


def _applicable(source: str, overrides: Mapping, declared_by_configuration: set[str], declared_by_workload: set[str]) -> dict[str, str]:
    """The non-empty overrides of settings the workload declares; a setting no workload declares is an error."""
    undeclared = sorted(set(overrides) - declared_by_configuration)
    if undeclared:
        raise DeploymentError(f"{source} {undeclared[0]!r} is a setting that no workload declares.")
    return {key: str(value) for key, value in overrides.items() if value not in (None, "") and key in declared_by_workload}


def _resolved_deployment(workload: Mapping, environment: Mapping) -> dict:
    """The declared deployment properties; the environment's ``deployment`` block overrides those the workload declares."""
    deployment = dict(workload.get("deployment", {}))
    for key, value in environment.get("deployment", {}).items():
        if key in deployment:
            deployment[key] = value
    return deployment


def _secrets(configuration: Mapping, name: str, workload: Mapping, environment: Mapping) -> dict[str, str]:
    declared = set(configuration.get("secrets", []))
    optional = set(configuration.get("optional_secrets", []))
    enabled = set(environment.get("secrets", []))
    not_optional = sorted(enabled - optional)
    if not_optional:
        raise DeploymentError(f"The environment enables the secret {not_optional[0]!r}, which is not an optional secret.")
    secrets = _strings(workload.get("secrets", {}))
    for secret_name in secrets.values():
        if secret_name not in declared:
            raise DeploymentError(f"Workload {name!r} references the undeclared secret {secret_name!r}.")
    return {key: secret for key, secret in sorted(secrets.items()) if secret not in optional or secret in enabled}


def _workload_target(name: str, kind: str, target: Mapping[str, str]) -> dict[str, str]:
    if kind != "vm":
        return {"project": target["project"], "region": target["region"]}
    if not target["zone"]:
        raise DeploymentError(f"The environment has no zone for the VM {name!r}.")
    return {"project": target["project"], "zone": target["zone"]}


def _strings(values: Mapping) -> dict[str, str]:
    return {str(key): "" if value is None else str(value) for key, value in values.items()}


def _marker(version: str, hashed: Mapping) -> str:
    """The deployment marker: a label-safe version and a hash of everything the workload is deployed with."""
    content = json.dumps(hashed, sort_keys=True).encode("utf-8")
    digest = hashlib.sha256(content).hexdigest()[:_HASH_LENGTH]
    label_version = _LABEL_INVALID_CHARACTERS.sub("_", version.lower())
    return f"{label_version[: _LABEL_MAX_LENGTH - _HASH_LENGTH - 1]}-{digest}"


def chosen_workloads(configuration: Mapping, choice: str) -> list[str]:
    """The workloads a run considers, from names and the tokens ``default`` and ``all-optional``."""
    workloads = configuration.get("services", {})
    chosen = []
    for token in [part.strip() for part in choice.split(",") if part.strip()]:
        if token == DEFAULT_CHOICE:
            names = [name for name, workload in workloads.items() if _selection(name, workload) == "always"]
        elif token == ALL_OPTIONAL_CHOICE:
            names = [name for name, workload in workloads.items() if _selection(name, workload) == "optional"]
        else:
            workload_of(configuration, token)
            names = [token]
        chosen += [name for name in names if name not in chosen]
    if not chosen:
        raise DeploymentError("The run chooses no workload.")
    return chosen


def _selection(name: str, workload: Mapping) -> str:
    selection = workload.get("selection", "always")
    if selection not in SELECTIONS:
        raise DeploymentError(f"Workload {name!r} has the selection {selection!r}; the selections are {', '.join(SELECTIONS)}.")
    return selection


def commit_of(given: str | None, repository: Path) -> str:
    if given is not None:
        if not _COMMIT.fullmatch(given):
            raise DeploymentError(f"The commit {given!r} is not a full commit ID.")
        return given
    for ref in MAIN_BRANCH_REFS:
        result = subprocess.run(["git", "rev-parse", "--verify", "--quiet", f"{ref}^{{commit}}"], cwd=repository,
                                capture_output=True, text=True, check=False)
        if result.returncode == 0:
            return result.stdout.strip()
    raise DeploymentError("No commit was given and the checkout has no main branch to deploy the latest commit of.")


def qdrant_decision(running: str, target: str) -> str:
    """``skip`` for the running version, ``update`` for its next patch or minor version; any other move is an error."""
    running_parts, target_parts = _release(running), _release(target)
    if running_parts is None or target_parts is None:
        raise DeploymentError(f"Qdrant versions must be release versions like v1.17.0, but the running one is {running!r} "
                              f"and the chosen one {target!r}.")
    if target_parts[0] != running_parts[0]:
        raise DeploymentError(f"Qdrant {running} cannot move to {target}: a new major version needs its own migration.")
    if target_parts < running_parts:
        raise DeploymentError(f"Qdrant {running} cannot be downgraded to {target}: an older version cannot read newer storage.")
    if target_parts[1] > running_parts[1] + 1:
        raise DeploymentError(f"Qdrant {running} cannot move to {target} in one step: upgrade to the next minor version first.")
    return "skip" if target_parts == running_parts else "update"


def _release(version: str) -> tuple[int, int, int] | None:
    match = _RELEASE.fullmatch(version)
    return tuple(int(part) for part in match.groups()) if match else None


class Deployment:
    """One run of ``deploy``: validates, renders, asks the provider for the deployed state and hands it what changed."""

    def __init__(self, configuration_path: Path, environment_name: str, choice: str, inputs: RunInputs, environ: Mapping[str, str]):
        self.configuration = load_configuration(configuration_path)
        self.rendered_dir = configuration_path.parent / "rendered"
        environment = environment_of(self.configuration, environment_name)
        self.environment_name = environment_name
        self.provider = provider_of(self.configuration, configuration_path.parent, environment)
        self.chosen = chosen_workloads(self.configuration, choice)
        target = target_of(environment, environ)
        considered = list(self.chosen)
        if ORCHESTRATOR in self.configuration.get("services", {}) and ORCHESTRATOR not in considered:
            considered.append(ORCHESTRATOR)
        self.rendered = {name: render(self.configuration, name, environment, target, self.provider, inputs) for name in considered}
        self._check_required()
        self._check_release_versions()

    def run(self) -> None:
        for name in self.configuration.get("services", {}):
            if name not in self.chosen:
                print(f"Skipped {name}: not requested.")
        deployed = self._inspect()
        actions = self._decide(deployed)
        first = [action for action in actions if action["workload"] != ORCHESTRATOR]
        last = [action for action in actions if action["workload"] == ORCHESTRATOR]
        if first:
            self._hand_over(first, later=last)
        if not last and ORCHESTRATOR in deployed and any(self.rendered[action["workload"]]["agent"] for action in first):
            print("Restarting the orchestrator, so that it fetches the agents' new cards.")
            last = [{"action": "restart", "workload": ORCHESTRATOR}]
        if last:
            self._hand_over(last)
        if not first and not last and self.provider.unchanged:
            self._hand_over([], self.provider.unchanged)

    def _check_required(self) -> None:
        for name in self.chosen:
            for key in workload_of(self.configuration, name).get("required", []):
                if not self.rendered[name]["env"].get(key):
                    raise DeploymentError(f"Workload {name!r} needs the setting {key}, which has no value.")

    def _check_release_versions(self) -> None:
        if ATLASSIAN_MCP_SERVER in self.chosen:
            version = self.rendered[ATLASSIAN_MCP_SERVER]["version"]
            if not _RELEASE.fullmatch(version):
                raise DeploymentError(f"The Atlassian MCP server version {version!r} is not a release version such as 0.24.7.")

    def _decide(self, deployed: Mapping[str, Mapping]) -> list[dict]:
        actions = []
        for name in self.chosen:
            rendered = self.rendered[name]
            if rendered["update"] == IMAGE_ONLY:
                actions += self._image_only(name, rendered, deployed.get(name))
            elif self._unchanged(name, rendered, deployed.get(name)):
                continue
            else:
                actions.append({"action": "deploy", "workload": name})
        return actions

    def _unchanged(self, name: str, rendered: Mapping, deployed: Mapping | None) -> bool:
        readable = deployed is not None and deployed.get("readable", True)
        if readable and deployed.get("marker") == rendered["marker"] and not deployed.get("latestFailed", False):
            print(f"Skipping service {name}: its deployed marker {rendered['marker']} is unchanged.")
            return True
        previous = deployed.get("marker") if readable and deployed.get("marker") else "none"
        print(f"Deploying service {name}: marker '{previous}' -> '{rendered['marker']}'.")
        return False

    @staticmethod
    def _image_only(name: str, rendered: Mapping, deployed: Mapping | None) -> list[dict]:
        if deployed is None:
            print(f"{name} does not exist, and the run never creates it; nothing changes.")
            return []
        decision = qdrant_decision(str(deployed.get("version") or ""), rendered["version"])
        if decision == "skip":
            print(f"{name} already runs {rendered['version']}; nothing changes.")
            return []
        print(f"Updating the image of {name}: {deployed.get('version')} -> {rendered['version']}.")
        return [{"action": "update-image", "workload": name, "version": rendered["version"]}]

    def _plan(self, actions: list[dict], later: list[dict] | None = None) -> Path:
        """Writes the plan of one hand-over; ``later`` holds the actions the run hands over afterwards, for up-front checks."""
        self.rendered_dir.mkdir(parents=True, exist_ok=True)
        (self.rendered_dir / "result.json").unlink(missing_ok=True)
        plan = {"environment": self.environment_name, "provider": self.provider.name, "workloads": self.rendered, "actions": actions,
                "later": later or []}
        path = self.rendered_dir / "plan.json"
        path.write_text(json.dumps(plan, indent=2, sort_keys=True), encoding="utf-8")
        return path

    def _inspect(self) -> dict[str, Mapping]:
        result = self._call(self.provider.inspect, self._plan([]), capture=True)
        try:
            return json.loads(result.stdout or "{}")
        except json.JSONDecodeError as exc:
            raise DeploymentError(f"The provider {self.provider.name!r} reported no readable deployed state: {exc}") from exc

    def _hand_over(self, actions: list[dict], command: list[str] | None = None, later: list[dict] | None = None) -> None:
        plan = self._plan(actions, later)
        result = self._call(command or self.provider.deploy, plan, capture=False)
        if result.returncode == 0:
            return
        report_file = self.rendered_dir / "result.json"
        report = json.loads(report_file.read_text(encoding="utf-8")) if report_file.exists() else {}
        if report.get("error"):
            raise DeploymentError(str(report["error"]))
        failed = report.get("failed", [])
        names = ", ".join(failed) if failed else ", ".join(action["workload"] for action in actions)
        if not names:
            raise DeploymentError(f"The provider {self.provider.name!r} failed while nothing was to be deployed.")
        raise DeploymentError(f"Failed deployments: {names}")

    def _call(self, command: list[str], plan: Path, capture: bool) -> subprocess.CompletedProcess:
        argv = [sys.executable if part == "python" else part for part in command[:1]] + command[1:] + [str(plan)]
        result = subprocess.run(argv, cwd=self.provider.directory, capture_output=capture, text=True, check=False)
        if capture and result.returncode != 0:
            raise DeploymentError(f"The provider {self.provider.name!r} could not read the deployed state: {result.stderr.strip()}")
        return result


def preview(configuration_path: Path, workload: str, environment_name: str, inputs: RunInputs, environ: Mapping[str, str]) -> dict:
    configuration = load_configuration(configuration_path)
    environment = environment_of(configuration, environment_name)
    provider = provider_of(configuration, configuration_path.parent, environment)
    rendered = render(configuration, workload, environment, target_of(environment, environ), provider, inputs)
    return {"workload": workload} | {key: rendered[key] for key in ("kind", "env", "secrets", "deployment", "target", "marker")}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    deploy_command = commands.add_parser("deploy", help="deploy the chosen workloads of an environment")
    preview_command = commands.add_parser("preview", help="print what a deployment would apply to one workload")
    preview_command.add_argument("workload")
    for command in (deploy_command, preview_command):
        command.add_argument("--environment", required=True)
        command.add_argument("--manifest", type=Path, default=Path(__file__).parent / "manifest.yaml")
        command.add_argument("--commit", help="the full ID of the commit whose images are deployed; default: the latest of main")
        command.add_argument("--atlassian-mcp-version", help="the Atlassian MCP server's release version, its image tag")
        command.add_argument("--qdrant-version", help="the Qdrant version to move to, its image tag")
        command.add_argument("--variables", type=Path, help="a JSON object of the CI system's variables, passed on by their names")
    deploy_command.add_argument("--workloads", default=DEFAULT_CHOICE,
                                help="comma-separated workload names and the tokens default and all-optional")
    args = parser.parse_args()
    versions = {name: value for name, value in ((ATLASSIAN_MCP_SERVER, args.atlassian_mcp_version), (QDRANT, args.qdrant_version))
                if value}
    try:
        runtime = runtime_overrides(os.environ)
        ci = {}
        if args.variables:
            ci, skipped = ci_variables(args.variables, load_configuration(args.manifest))
            if skipped:
                print(f"Not passed on, no workload reads them: {', '.join(skipped)}",
                      file=sys.stderr if args.command == "preview" else sys.stdout)
        if args.command == "preview":
            commit = commit_of(args.commit, Path.cwd()) if args.commit else None
            inputs = RunInputs(commit, versions, runtime, ci)
            print(json.dumps(preview(args.manifest, args.workload, args.environment, inputs, os.environ), indent=2))
            return
        inputs = RunInputs(commit_of(args.commit, Path.cwd()), versions, runtime, ci)
        Deployment(args.manifest.resolve(), args.environment, args.workloads, inputs, os.environ).run()
    except DeploymentError as exc:
        print(f"error: {exc}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
