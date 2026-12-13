/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
// @vitest-environment jsdom
import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import type { StepResolution } from './knowledge/model';
import { axeViolations, installDom } from './testing/dom';
import { Timeline } from './Timeline';
import type { TimelineItem } from './types';

installDom();

const RESOLUTION: StepResolution = {
  id: 'resolution-1', sequence: 0, itemType: 'TEST_STEP', itemDescription: 'Save the document', source: 'KNOWLEDGE', confidence: 'HIGH',
  candidates: [], wasDemoted: false, demotedDueToPrerequisites: false, chosenProcedureId: null, outcome: 'SUCCEEDED', durationMs: 1_200,
};

const ITEM: TimelineItem = { kind: 'STEP', description: 'Save the document', status: 'PASSED', errorMessage: null, resolution: RESOLUTION };

describe('Timeline', () => {
  it('points the explanation toggle at the explanation only while it is shown', async () => {
    render(<Timeline items={[ITEM]} currentItem={-1} />);
    const toggle = screen.getByRole('button', { name: 'Why this procedure' });
    expect(toggle.getAttribute('aria-expanded')).toBe('false');
    expect(toggle.getAttribute('aria-controls')).toBeNull();

    fireEvent.click(toggle);

    expect(toggle.getAttribute('aria-expanded')).toBe('true');
    expect(document.getElementById(toggle.getAttribute('aria-controls')!)).not.toBeNull();
    expect(await axeViolations()).toEqual([]);
  });

  it('scrolls an opened explanation into view once, not again when the run updates', () => {
    const scrolled = vi.spyOn(Element.prototype, 'scrollIntoView');
    const { rerender } = render(<Timeline items={[ITEM]} currentItem={-1} />);

    fireEvent.click(screen.getByRole('button', { name: 'Why this procedure' }));
    rerender(<Timeline items={[{ ...ITEM }]} currentItem={-1} />);

    expect(scrolled).toHaveBeenCalledTimes(1);
    expect(scrolled.mock.contexts[0]).toHaveProperty('id', screen.getByRole('button', { name: 'Why this procedure' }).getAttribute('aria-controls'));
    scrolled.mockRestore();
  });

  it('cuts the error of an item to its first lines', () => {
    render(<Timeline items={[{ ...ITEM, status: 'ERROR', errorMessage: 'Element not found\nat Locator.find' }]} currentItem={-1} />);

    expect(screen.getByText(/Element not found/).classList).toContain('clamped-error-collapsed');
  });
});
