/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest';
import { copyText } from './clipboard';

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('copyText', () => {
  it('copies the text and resolves with true', async () => {
    const writeText = vi.fn(async () => undefined);
    vi.stubGlobal('navigator', { clipboard: { writeText } });

    await expect(copyText('line')).resolves.toBe(true);
    expect(writeText).toHaveBeenCalledWith('line');
  });

  it('resolves with false where the Clipboard API is missing, as outside a secure context', async () => {
    vi.stubGlobal('navigator', {});

    await expect(copyText('line')).resolves.toBe(false);
  });

  it('resolves with false when the browser refuses the write', async () => {
    vi.stubGlobal('navigator', { clipboard: { writeText: vi.fn(async () => Promise.reject(new DOMException('denied', 'NotAllowedError'))) } });

    await expect(copyText('line')).resolves.toBe(false);
  });
});
