/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest';
import { storedLogsOpen, storeLogsOpen, unseenProblems } from './logsPanel';

afterEach(() => {
  vi.restoreAllMocks();
  localStorage.clear();
});

describe('the logs panel state', () => {
  it('starts closed and remembers the last choice', () => {
    expect(storedLogsOpen()).toBe(false);

    storeLogsOpen(true);

    expect(storedLogsOpen()).toBe(true);
  });

  it('stays closed and keeps working without storage', () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('blocked', 'SecurityError');
    });
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('blocked', 'SecurityError');
    });

    expect(() => storeLogsOpen(true)).not.toThrow();
    expect(storedLogsOpen()).toBe(false);
  });
});

describe('unseenProblems', () => {
  const lines = ['10:00 WARN a - slow', '10:01 INFO a - fine', '10:02 ERROR a - gone', '10:03 INFO a - fine'];

  it('counts the warnings and errors from the first unseen line on, wherever the tail starts', () => {
    expect(unseenProblems(lines, 0, 0)).toBe(2);
    expect(unseenProblems(lines, 0, 1)).toBe(1);
    expect(unseenProblems(lines, 10, 13)).toBe(0);
    expect(unseenProblems(lines, 10, 4)).toBe(2);
  });
});
