/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { describe, expect, it } from 'vitest';
import { axisTicks, innerWeekLabels } from './TrendsView';

describe('innerWeekLabels', () => {
  it('labels every other week of a wide plot, clear of the dates at both ends', () => {
    expect(innerWeekLabels(12, 28, 640)).toEqual([4, 6, 8]);
  });

  it('labels no week between the ends of a plot too narrow for a third date', () => {
    expect(innerWeekLabels(12, 28, 268)).toEqual([]);
  });

  it.each([0, 1, 2])('labels nothing between the ends of %i weeks', (weekCount) => {
    expect(innerWeekLabels(weekCount, 28, 1200)).toEqual([]);
  });
});

describe('axisTicks', () => {
  it.each([
    [1, [0, 1]],
    [3, [0, 1, 2, 3]],
    [5, [0, 2, 4, 6]],
    [8, [0, 2, 4, 6, 8]],
    [17, [0, 5, 10, 15, 20]],
    [40, [0, 10, 20, 30, 40]],
    [123, [0, 50, 100, 150]],
  ])('runs from 0 in even, round steps up to %i', (max, ticks) => {
    expect(axisTicks(max)).toEqual(ticks);
  });
});
