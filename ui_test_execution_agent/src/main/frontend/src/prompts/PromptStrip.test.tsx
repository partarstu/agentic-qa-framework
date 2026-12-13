/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
// @vitest-environment jsdom
import { render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { installDom } from '../testing/dom';
import type { ReceivedPrompt } from './Prompt';
import { PromptStrip } from './PromptStrip';

installDom();

const ITEM = { description: 'Save the document', testData: [], precondition: false };

function confirmation(beforeExecution: boolean, timing: Partial<ReceivedPrompt> = {}): ReceivedPrompt {
  return {
    id: 'confirm-1', type: 'confirmation', payload: { procedureDescription: 'Click the Save button', ancestors: [], item: ITEM, beforeExecution },
    remainingMillis: 5_000, waitedMillis: 0, countdown: true, countdownMillis: 10_000, held: false, paused: false, hasDefault: true,
    receivedAt: performance.now(), ...timing,
  } as ReceivedPrompt;
}

function stripText(prompt: ReceivedPrompt): string {
  render(<PromptStrip prompt={prompt} onAnswer={vi.fn()} />);
  return screen.getByRole('complementary').textContent ?? '';
}

describe('PromptStrip', () => {
  it('names the action about to run and when it runs, with the way to the run instead of an answer', () => {
    const text = stripText(confirmation(true));

    expect(text).toContain('Up next');
    expect(text).toContain('Click the Save button');
    expect(text).toContain('Runs in 5 s');
    expect(text).not.toContain('answer');
    expect(screen.getByRole('button').textContent).toBe('Go to the run');
  });

  it('names the executed action and when the run goes on', () => {
    const text = stripText(confirmation(false));

    expect(text).toContain('Just executed');
    expect(text).toContain('Click the Save button');
    expect(text).toContain('The run goes on in 5 s');
  });

  it('states that the run waits once the countdown is paused, held or off', () => {
    for (const timing of [{ paused: true }, { held: true }, { countdown: false }]) {
      const { unmount } = render(<PromptStrip prompt={confirmation(true, timing)} onAnswer={vi.fn()} />);

      expect(screen.getByRole('complementary').textContent).toContain('Waits for your go');
      unmount();
    }
  });

  it('keeps asking for an answer when the run needs one', () => {
    const prompt = {
      ...confirmation(true), type: 'verification-failure', payload: { verification: 'The document is saved', reason: 'No notice.', screenshotId: null },
    } as ReceivedPrompt;

    const text = stripText(prompt);

    expect(text).toContain('The run waits for you');
    expect(text).toContain('A verification failed');
    expect(text).toContain('5 s left to answer');
    expect(screen.getByRole('button').textContent).toBe('Answer');
  });
});
