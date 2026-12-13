/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
// @vitest-environment jsdom
import { act, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { INITIAL_STATE } from './events';
import { installDom } from './testing/dom';
import { useEvents } from './useEvents';

installDom();

class FakeEventSource extends EventTarget {
  static latest: FakeEventSource | null = null;
  onopen: (() => void) | null = null;
  onerror: (() => void) | null = null;

  constructor() {
    super();
    FakeEventSource.latest = this;
  }

  close() {}

  emit(name: string, data: unknown) {
    this.dispatchEvent(new MessageEvent(name, { data: JSON.stringify(data) }));
  }
}

const PROMPT = {
  id: 'prompt-1', type: 'message', remainingMillis: 60_000, waitedMillis: 0, countdown: false, countdownMillis: 0, held: false, paused: false, hasDefault: true,
  payload: { title: 'Element not found', message: 'The Save button is not on the screen.', severity: 'WARNING', screenshotId: null },
};

function openStreamWithPrompt() {
  const { result } = renderHook(() => useEvents(true, { onDisplaced: vi.fn(), onSignedOut: vi.fn() }));
  act(() => FakeEventSource.latest!.emit('snapshot', { state: { ...INITIAL_STATE, prompt: PROMPT } }));
  expect(result.current.state.prompt?.id).toBe('prompt-1');
  return result;
}

describe('useEvents', () => {
  beforeEach(() => {
    vi.stubGlobal('EventSource', FakeEventSource);
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it.each(['visible', 'hidden'] as const)('closes the prompt the server closed while the page is %s', (visibility) => {
    vi.spyOn(document, 'visibilityState', 'get').mockReturnValue(visibility);
    const result = openStreamWithPrompt();

    act(() => FakeEventSource.latest!.emit('prompt-closed', { id: 'prompt-1' }));

    expect(result.current.state.prompt).toBeNull();
  });

  it('keeps a newer prompt open when the close of an older one arrives', () => {
    const result = openStreamWithPrompt();

    act(() => FakeEventSource.latest!.emit('prompt-closed', { id: 'prompt-0' }));

    expect(result.current.state.prompt?.id).toBe('prompt-1');
  });
});
