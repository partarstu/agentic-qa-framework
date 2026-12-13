/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
// Mirrors org.quaia.knowledge_graph.health.GraphHealthReport; GraphHealthRouteTest pins its JSON shape.

export type Severity = 'OK' | 'WARNING' | 'CRITICAL';

export interface NodeRef {
  label: string;
  id: string;
}

export interface HealthFinding {
  text: string;
  refs: NodeRef[];
}

export interface HealthCheckCategory {
  name: string;
  description: string;
  findings: HealthFinding[];
  severity: Severity;
}

export interface GraphHealthReport {
  categories: HealthCheckCategory[];
  generatedAt: string;
}
