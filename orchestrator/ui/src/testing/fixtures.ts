// SPDX-FileCopyrightText: 2025-2026 Taras Paruta (partarstu@gmail.com)
//
// SPDX-License-Identifier: AGPL-3.0-only

import type { AgentInfo, DashboardSummary, ErrorInfo, LogEntry, TaskInfo } from '../types/dashboard';

export function agent(overrides: Partial<AgentInfo> = {}): AgentInfo {
  return {
    id: 'requirements', name: 'Requirements review', version: '1.2.0', description: 'Reviews user stories', url: 'http://requirements:8001',
    status: 'AVAILABLE', capabilities: { streaming: true }, runningTasks: [], taskCapacity: 2, brokenReason: null, stuckTaskId: null,
    ...overrides,
  };
}

export function task(overrides: Partial<TaskInfo> = {}): TaskInfo {
  return {
    taskId: 'task-1', agentId: 'requirements', agentName: 'Requirements review', description: 'Review story QA-7', status: 'COMPLETED',
    startTime: '2026-10-16T10:00:00Z', endTime: '2026-10-16T10:01:00Z', durationMs: 60_000, errorMessage: null, currentActivity: null,
    tokenUsage: null, ...overrides,
  };
}

export function summary(overrides: Partial<DashboardSummary> = {}): DashboardSummary {
  return {
    agentsTotal: 1, agentsAvailable: 1, agentsBusy: 0, agentsBroken: 0, tasksRunning: 0, tasksCompleted: 9, tasksFailed: 1,
    tasksTotal: 10, errorsTotal: 1, tokensTotal: 1_234_000, costUsdTotal: 3.41, orchestratorStartTime: '2026-10-14T10:00:00Z',
    uptimeSeconds: 180_000, currentTime: '2026-10-16T12:00:00Z', orchestratorModel: 'gemini-3-flash', orchestratorVersion: '4.0.0',
    ...overrides,
  };
}

export function error(overrides: Partial<ErrorInfo> = {}): ErrorInfo {
  return {
    errorId: 'error-1', timestamp: '2026-10-16T10:01:00Z', message: 'Jira did not answer', taskId: 'task-1', agentId: 'requirements',
    tracebackSnippet: 'java.util.concurrent.TimeoutException: Jira did not answer', ...overrides,
  };
}

export function logEntry(overrides: Partial<LogEntry> = {}): LogEntry {
  return {
    id: 'task-1:1', timestamp: '2026-10-16T10:00:01', level: 'INFO', logger: 'agent.requirements', message: 'Reading the story',
    taskId: 'task-1', agentId: 'requirements', ...overrides,
  };
}
