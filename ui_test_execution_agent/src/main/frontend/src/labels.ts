/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import type { ExecutionMode, ItemStatus, RunStatus, TimelineItem } from './types';

export const RUN_STATUS_LABELS: Record<RunStatus, string> = {
  IDLE: 'Idle',
  RUNNING: 'Running',
  PASSED: 'Passed',
  FAILED: 'Failed',
  ERROR: 'Error',
  ABORTED: 'Aborted',
};

export const ITEM_STATUS_LABELS: Record<ItemStatus, string> = {
  PENDING: 'Not run yet',
  RUNNING: 'Running',
  PASSED: 'Passed',
  FAILED: 'Failed',
  ERROR: 'Error',
};

export const EXECUTION_MODE_LABELS: Record<ExecutionMode, string> = {
  SUPERVISED: 'Supervised',
  UNATTENDED: 'Unattended',
};

// Preconditions and steps are numbered separately, as in the test case: P1, P2, then 1, 2
export function itemNumber(items: TimelineItem[], index: number): string {
  const item = items[index];
  const position = items.slice(0, index + 1).filter((candidate) => candidate.kind === item.kind).length;
  return item.kind === 'PRECONDITION' ? `P${position}` : String(position);
}

/** E.g. "Test step 2 of 5", counting preconditions and steps apart as the test case does. */
export function itemPosition(items: TimelineItem[], index: number): string {
  const { kind } = items[index];
  const position = items.slice(0, index + 1).filter((candidate) => candidate.kind === kind).length;
  const total = items.filter((candidate) => candidate.kind === kind).length;
  return `${kind === 'PRECONDITION' ? 'Precondition' : 'Test step'} ${position} of ${total}`;
}

export function itemName(items: TimelineItem[], index: number): string {
  const number = itemNumber(items, index);
  return items[index].kind === 'PRECONDITION' ? `Precondition ${number.slice(1)}` : `Step ${number}`;
}
