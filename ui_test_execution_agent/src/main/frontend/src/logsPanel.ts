/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { levelOf } from './LogTail';

const LOGS_KEY = 'panel.logs';

export const LOGS_PANEL_ID = 'run-logs';
export const LOGS_TOGGLE_ID = 'run-logs-toggle';

/** Whether this browser last left the logs panel open; closed when the browser keeps no storage. */
export function storedLogsOpen(): boolean {
  try {
    return localStorage.getItem(LOGS_KEY) === 'open';
  } catch {
    return false;
  }
}

export function storeLogsOpen(open: boolean): void {
  try {
    localStorage.setItem(LOGS_KEY, open ? 'open' : 'closed');
  } catch {
    // Without storage the choice lasts as long as the page
  }
}

/** The warnings and errors among the lines numbered from `seenUpTo` on, in a tail whose oldest line is numbered `firstLine`. */
export function unseenProblems(lines: string[], firstLine: number, seenUpTo: number): number {
  return lines.slice(Math.max(0, seenUpTo - firstLine)).filter((line) => levelOf(line) !== 'other').length;
}
