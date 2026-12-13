// SPDX-FileCopyrightText: 2025-2026 Taras Paruta (partarstu@gmail.com)
//
// SPDX-License-Identifier: AGPL-3.0-only

/**
 * Type definitions for the Dashboard API responses.
 */

export interface DashboardSummary {
  agentsTotal: number;
  agentsAvailable: number;
  agentsBusy: number;
  agentsBroken: number;
  tasksRunning: number;
  tasksCompleted: number;
  tasksFailed: number;
  tasksTotal: number;
  errorsTotal: number;
  tokensTotal: number;
  costUsdTotal: number | null;
  orchestratorStartTime: string;
  uptimeSeconds: number;
  currentTime: string;
  orchestratorModel: string;
  orchestratorVersion: string;
}

/** Usage of one operation (the main agent or one sub-agent) inside a task run. */
export interface OperationUsage {
  operation: string;
  modelName: string;
  requests: number;
  uncachedInputTokens: number;
  cacheReadTokens: number;
  cacheWriteTokens: number;
  outputTokens: number;
  toolCalls: number;
  costUsd: number | null;
}

export interface TokenUsage {
  modelName: string;
  inputTokens: number;
  outputTokens: number;
  totalTokens: number;
  cacheReadTokens: number;
  requests: number;
  toolCalls: number;
  costUsd: number | null;
  /** Absent for external agents emitting the older usage shape. */
  operations?: OperationUsage[];
}

export interface AgentCapabilities {
  streaming?: boolean;
  pushNotifications?: boolean;
}

export interface RunningTask {
  taskId: string;
  description: string;
  startTime: string;
}

export interface AgentInfo {
  id: string;
  name: string;
  version: string;
  description: string;
  url: string;
  status: 'AVAILABLE' | 'BUSY' | 'BROKEN';
  capabilities: AgentCapabilities | null;
  runningTasks: RunningTask[];
  taskCapacity: number;
  brokenReason: 'OFFLINE' | 'TASK_STUCK' | null;
  stuckTaskId: string | null;
}

export interface TaskInfo {
  taskId: string;
  agentId: string;
  agentName: string;
  description: string;
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  startTime: string;
  endTime: string | null;
  durationMs: number | null;
  errorMessage: string | null;
  currentActivity: string | null;
  tokenUsage: TokenUsage | null;
}

export interface ErrorInfo {
  errorId: string;
  timestamp: string;
  message: string;
  taskId: string | null;
  agentId: string | null;
  tracebackSnippet: string | null;
}

/** A parsed log line whose `id` a streamed line and the same line on a page share. */
export interface LogEntry {
  id: string;
  timestamp: string;
  level: string;
  logger: string;
  message: string;
  taskId?: string | null;
  agentId?: string | null;
  agentName?: string | null;
}

export interface RagSyncOutcome {
  syncType: string;
  scope: string;
  status: string;
  processedCount: number;
  message: string;
  startedAt?: string;
  updatedAt: string;
  stale: boolean;
}

export interface DiscoveryResult {
  message: string;
  reachable: number;
  removed: number;
}

export interface RunningTaskSnapshot {
  taskId: string;
  agentId: string;
  description: string;
  currentActivity: string | null;
}

export interface SnapshotPayload {
  version: number;
  agents: Array<{ id: string; name: string; status: string; runningTaskIds: string[] }>;
  runningTasks: RunningTaskSnapshot[];
}

export interface AgentActivityPayload {
  taskId: string;
  agentId: string;
  text: string;
}

export interface TaskDonePayload {
  taskId: string;
  agentId: string;
  status: TaskInfo['status'];
  errorMessage?: string | null;
}

export interface LogBatchPayload {
  taskId: string;
  entries: LogEntry[];
}

/** The server dropped events this client could not take in time. */
export interface GapPayload {
  reason: string;
  since: number;
  until: number;
}
