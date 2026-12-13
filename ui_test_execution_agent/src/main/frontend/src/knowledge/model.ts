/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
// Mirrors of the Java records in org.quaia.dto.panel.knowledge and the run-history nodes; KnowledgeRoutesTest pins their JSON.

export type NodeKind = 'COMPOSITE' | 'ATOMIC' | 'ELEMENT' | 'TEST_CASE';

export type NodeFlag = 'NO_TARGET' | 'NO_EFFECTS' | 'LOW_STABILITY' | 'RECENT_ANOMALY';

export type EdgeKind = 'CONTAINS' | 'TARGETS' | 'SATISFIES' | 'USES_PROCEDURE';

export type ProcedureOutcome = 'COMPLETED' | 'SKIPPED' | 'FAILED' | 'ABANDONED';

export interface Count {
  name: string;
  count: number;
}

export interface KnowledgeSummary {
  nodesByLabel: Count[];
  relationshipsByType: Count[];
  schemaVersion: number;
  atomicProcedures: number;
  atomicProceduresWithTarget: number;
  atomicProceduresWithEffects: number;
}

export interface GraphNode {
  id: string;
  kind: NodeKind;
  label: string;
  flags: NodeFlag[];
  testCases: number;
}

export interface GraphEdge {
  source: string;
  target: string;
  kind: EdgeKind;
  sequence: number | null;
  score: number | null;
  effectPhrase: string | null;
  prerequisitePhrase: string | null;
}

export interface GraphSlice {
  nodes: GraphNode[];
  edges: GraphEdge[];
  capped: boolean;
}

export interface SearchResults {
  hits: GraphNode[];
  capped: boolean;
}

export interface TestCaseLens {
  slice: GraphSlice;
  latestRunId: string | null;
  latestRunPath: string[];
}

export interface ProcedureRef {
  id: string;
  description: string;
}

export interface TimingProfile {
  avgExecutionMs: number;
  avgVerificationDelayMs: number;
  maxVerificationDelayMs: number;
  lastTimingUpdate: string;
}

export interface Anomaly {
  kind: string;
  occurredAt: string;
  testCaseName: string | null;
  details: string;
}

export type ResolutionSource = 'KNOWLEDGE' | 'OPERATOR_SELECTED' | 'OPERATOR_CREATED' | 'UNRESOLVED';

export type StepOutcome = 'SUCCEEDED' | 'FAILED' | 'NOT_EXECUTED';

export interface Candidate {
  procedureId: string;
  description: string;
  semanticScore: number;
  satisfiedPrerequisites: number;
  totalPrerequisites: number;
  sharedParentCount: number;
  lowStability: boolean;
  unmetPrerequisites: string[];
}

export interface StepResolution {
  id: string;
  sequence: number;
  itemType: 'PRECONDITION' | 'TEST_STEP';
  itemDescription: string;
  source: ResolutionSource;
  confidence: 'HIGH' | 'LOW' | null;
  candidates: Candidate[];
  wasDemoted: boolean;
  demotedDueToPrerequisites: boolean;
  chosenProcedureId: string | null;
  outcome: StepOutcome;
  durationMs: number;
}

export interface ResolutionView {
  runId: string;
  testCaseName: string;
  runStartedAt: string;
  resolution: StepResolution;
}

export interface ProcedureDetails {
  id: string;
  description: string;
  atomic: boolean;
  precondition: boolean;
  optional: boolean;
  prerequisites: string[];
  effects: string[];
  negatedEffects: string[];
  testData: string[];
  expectedResults: string;
  additionalInfo: string | null;
  createdAt: string;
  updatedAt: string;
  successCount: number;
  timing: TimingProfile | null;
  parents: ProcedureRef[];
  children: ProcedureRef[];
  target: { id: string; name: string } | null;
  testCases: string[];
  recentAnomalies: Anomaly[];
  chosenFor: ResolutionView[];
}

export type ElementSort = 'stability' | 'updated' | 'retries';

export interface ElementTile {
  id: string;
  name: string;
  stability: number | null;
  avgLocationTimeMs: number | null;
  locationRetries: number | null;
  dataDependent: boolean;
  updatedAt: string | null;
  lastLocatedAt: string | null;
  hasScreenshot: boolean;
}

export interface ElementPage {
  elements: ElementTile[];
  offset: number;
  hasMore: boolean;
}

export interface Appearance {
  id: string;
  ownDescription: string;
  anchorsDescription: string;
  parentElementSummary: string;
  validFrom: string | null;
  validTo: string;
  hasScreenshot: boolean;
}

export interface ElementDetails {
  tile: ElementTile;
  description: string;
  locationDetails: string;
  parentElementSummary: string;
  targetedBy: ProcedureRef[];
  appearances: Appearance[];
}

export type AnomalyKind = 'ELEMENT_LOCATION_FAILED' | 'STEP_FAILED' | 'TIMING_OUTLIER';

export interface Week {
  start: string;
  proceduresCreated: number;
  anomalies: Partial<Record<AnomalyKind, number>>;
  resolutions: Partial<Record<ResolutionSource, number>>;
  outcomes: Partial<Record<StepOutcome, number>>;
}

export interface WeeklyTrends {
  weeks: Week[];
}

export interface FailureHint {
  id: string;
  category: string;
  symptom: string;
  resolution: string;
  occurrences: number;
  lastOccurred: string;
  expiredAt: string | null;
  mode: string;
}

export interface FailureHistory {
  procedure: ProcedureRef;
  staleDays: number;
  hints: FailureHint[];
}

export const TEST_CASE_ID_PREFIX = 'test-case:';
