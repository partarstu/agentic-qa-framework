# SPDX-FileCopyrightText: 2025-2026 Taras Paruta (partarstu@gmail.com)
#
# SPDX-License-Identifier: AGPL-3.0-only

"""Prints the deployed state of every workload of a plan, read from Cloud Run and Compute Engine; absent workloads are left out."""

import json
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from gcp import describe


def main() -> None:
    plan = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    workloads = plan["workloads"]
    with ThreadPoolExecutor(max_workers=8) as pool:
        states = dict(zip(workloads, pool.map(lambda name: describe(name, workloads[name]), workloads)))
    print(json.dumps({name: state for name, state in states.items() if state is not None}))


if __name__ == "__main__":
    main()
