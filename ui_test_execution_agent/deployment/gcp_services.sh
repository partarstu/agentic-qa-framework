#!/bin/bash
#
# Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
# SPDX-License-Identifier: AGPL-3.0-only
# Full license text and warranty disclaimer: LICENSE in the repository root.
#

# Enabling a service needs a permission the build account may lack, so only the services that are not enabled yet are enabled.
# Usage: enable_missing_gcp_services <project id> <service>...
enable_missing_gcp_services() {
  local project_id="$1"
  shift
  for service in "$@"; do
    if gcloud services list --enabled --project="${project_id}" --filter="name:${service}" --format="value(name)" | grep -q "${service}"; then
      echo "Service ${service} is already enabled."
    else
      echo "Enabling service ${service}..."
      gcloud services enable "${service}" --project="${project_id}"
    fi
  done
}
