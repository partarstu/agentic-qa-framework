/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { describe, expect, it } from 'vitest';
import { followPrompt, INITIAL_TABS, promptToFollow, selectTab } from './tabs';

describe('promptToFollow', () => {
  it('follows a prompt that waits for an answer', () => {
    expect(promptToFollow({ id: 'p1', countdown: false, hasDefault: true })).toBe('p1');
  });

  it('follows a countdown without a default', () => {
    expect(promptToFollow({ id: 'p1', countdown: true, hasDefault: false })).toBe('p1');
  });

  it('does not follow a countdown that applies its default unanswered', () => {
    expect(promptToFollow({ id: 'p1', countdown: true, hasDefault: true })).toBeNull();
  });

  it('follows nothing while no prompt is open', () => {
    expect(promptToFollow(null)).toBeNull();
  });
});

describe('followPrompt', () => {
  it('selects Run when a new prompt opens while Health is shown', () => {
    const onHealth = selectTab(INITIAL_TABS, 'health');

    expect(followPrompt(onHealth, 'p1').selected).toBe('run');
  });

  it('lets the operator go back to Health while the prompt stays open', () => {
    const followed = followPrompt(selectTab(INITIAL_TABS, 'health'), 'p1');

    const back = selectTab(followed, 'health');

    expect(followPrompt(back, 'p1').selected).toBe('health');
  });

  it('does not switch again for the same prompt re-sent by a snapshot or a hold', () => {
    const back = selectTab(followPrompt(INITIAL_TABS, 'p1'), 'health');

    expect(followPrompt(back, 'p1')).toBe(back);
  });

  it('switches again for the next prompt', () => {
    const back = selectTab(followPrompt(INITIAL_TABS, 'p1'), 'health');

    expect(followPrompt(back, 'p2').selected).toBe('run');
  });

  it('changes nothing while no prompt is open', () => {
    const onHealth = selectTab(INITIAL_TABS, 'health');

    expect(followPrompt(onHealth, null)).toBe(onHealth);
  });
});
