/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
// @vitest-environment jsdom
import { fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { COPY_BLOCKED } from './clipboard';
import { lineParts, levelOf, LogTail } from './LogTail';
import { installDom } from './testing/dom';

installDom();

describe('levelOf', () => {
  it.each([
    ['2026-10-04 10:17:41 ERROR o.t.Verifier - failed', 'error'],
    ['2026-10-04 10:17:41 SEVERE something broke', 'error'],
    ['2026-10-04 10:17:27 WARN  o.t.Locator - retrying', 'warn'],
    ['2026-10-04 10:17:27 WARNING slow page', 'warn'],
    ['2026-10-04T10:17:41.042000+00:00 - org.quaia.Agent - CRITICAL - out of memory', 'error'],
    ['2026-10-04 10:17:34 INFO  o.t.Agent - Click at (1312, 644)', 'other'],
    ['The agent found no ERRORS', 'other'],
  ])('reads the level of "%s" as %s', (line, level) => {
    expect(levelOf(line)).toBe(level);
  });
});

describe('LogTail', () => {
  it('is a focusable region that never announces lines as they stream in', () => {
    render(<LogTail lines={['first', 'second']} firstLine={0} onClose={vi.fn()} />);

    const region = screen.getByRole('region', { name: 'Agent logs' });
    expect(region.getAttribute('tabindex')).toBe('0');
    expect(region.getAttribute('aria-live')).toBeNull();
    expect(region.textContent).toBe('secondfirst');
  });

  it('shows the newest line on top and keeps it in view while following', () => {
    const { rerender } = render(<LogTail lines={['first', 'second']} firstLine={0} onClose={vi.fn()} />);
    const region = screen.getByRole('region', { name: 'Agent logs' });
    region.scrollTop = 10;

    rerender(<LogTail lines={['first', 'second', 'third']} firstLine={0} onClose={vi.fn()} />);

    expect(region.textContent).toBe('thirdsecondfirst');
    expect(region.scrollTop).toBe(0);
  });

  it('keeps the place of an operator who scrolled down to read and offers to jump to the newest', () => {
    const { rerender } = render(<LogTail lines={['first', 'second']} firstLine={0} onClose={vi.fn()} />);
    const region = screen.getByRole('region', { name: 'Agent logs' });
    region.scrollTop = 100;
    fireEvent.scroll(region);

    rerender(<LogTail lines={['first', 'second', 'third']} firstLine={0} onClose={vi.fn()} />);
    expect(region.scrollTop).toBe(100);

    fireEvent.click(screen.getByRole('button', { name: 'Jump to the newest' }));
    expect(region.scrollTop).toBe(0);
  });

  it('keeps a line in its element while older lines drop off the front', () => {
    const { rerender } = render(<LogTail lines={['first', 'second']} firstLine={0} onClose={vi.fn()} />);
    const second = screen.getByText('second');

    rerender(<LogTail lines={['second', 'third']} firstLine={1} onClose={vi.fn()} />);

    expect(screen.getByText('second')).toBe(second);
  });
});

/** The UTC timestamp with microseconds the agent writes for the local time of day. */
function timestampAt(hours: number, minutes: number, seconds: number, millis = 0): string {
  return new Date(2026, 9, 4, hours, minutes, seconds, millis).toISOString().replace(/Z$/, '317+00:00');
}

describe('lineParts', () => {
  it('splits a rendered line of the agent into the local time of day, level, last logger name segment and message', () => {
    const line = `${timestampAt(10, 17, 41, 42)} - org.quaia.tools.Locator - WARNING - retrying - twice\nat Locator.java`;
    expect(lineParts(line)).toEqual({
      time: '10:17:41.042', level: 'WARNING', logger: 'Locator', message: 'retrying - twice\nat Locator.java',
    });
  });

  it('reads a timestamp in another offset as the same instant', () => {
    const utc = lineParts(`${timestampAt(10, 17, 41)} - Locator - INFO - found`);
    const instant = new Date(2026, 9, 4, 10, 17, 41);
    const shifted = new Date(instant.getTime() + 2 * 60 * 60 * 1000).toISOString().slice(0, 23);
    expect(lineParts(`${shifted}000+02:00 - Locator - INFO - found`)?.time).toBe(utc?.time);
  });

  it('keeps a logger name without a package as it is', () => {
    expect(lineParts(`${timestampAt(10, 17, 41)} - Locator - INFO - found`)?.logger).toBe('Locator');
  });

  it.each(['first', '10:17:41.042 WARN  Locator - retrying', '{"message":"a structured line"}'])(
    'leaves the line "%s" in another shape alone', (line) => {
      expect(lineParts(line)).toBeNull();
    });
});

describe('LogTail filters', () => {
  const lines = [
    `${timestampAt(10, 0, 0)} - org.quaia.Agent - INFO - Clicked Save`,
    `${timestampAt(10, 0, 1)} - org.quaia.Locator - WARNING - retrying`,
    `${timestampAt(10, 0, 2)} - org.quaia.Verifier - ERROR - Save failed`,
  ];

  it('shows only the lines of the chosen level, with the counts per level', () => {
    render(<LogTail lines={lines} firstLine={0} onClose={vi.fn()} />);

    fireEvent.click(screen.getByRole('radio', { name: /Errors/ }));

    expect(screen.getByRole('region', { name: 'Agent logs' }).textContent).toBe('10:00:02.000 ERROR Verifier - Save failed');
    expect(screen.getByText('1 of 3 lines')).toBeTruthy();
    expect(screen.getByRole('radio', { name: 'Warnings 1' })).toBeTruthy();
  });

  it('shows only the lines with the text and marks it', () => {
    render(<LogTail lines={lines} firstLine={0} onClose={vi.fn()} />);

    fireEvent.change(screen.getByRole('searchbox', { name: 'Find in the log' }), { target: { value: 'save' } });

    expect([...document.querySelectorAll('mark')].map((mark) => mark.textContent)).toEqual(['Save', 'Save']);
    expect(screen.getByText('2 of 3 lines')).toBeTruthy();
  });

  it('says so when no line matches', () => {
    render(<LogTail lines={lines} firstLine={0} onClose={vi.fn()} />);

    fireEvent.change(screen.getByRole('searchbox', { name: 'Find in the log' }), { target: { value: 'nothing' } });

    expect(screen.getByText('No line matches.')).toBeTruthy();
  });
});

describe('LogTail copy', () => {
  const lines = [
    '2026-10-04T10:00:00.000000+00:00 - org.quaia.Agent - INFO - Clicked Save',
    '2026-10-04T10:00:02.000000+00:00 - org.quaia.Verifier - ERROR - Save failed',
  ];

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('copies the lines shown and says so', async () => {
    const writeText = vi.fn(async () => undefined);
    vi.stubGlobal('navigator', { clipboard: { writeText } });
    render(<LogTail lines={lines} firstLine={0} onClose={vi.fn()} />);

    fireEvent.click(screen.getByRole('radio', { name: /Errors/ }));
    fireEvent.click(screen.getByRole('button', { name: 'Copy the lines shown' }));

    expect((await screen.findByRole('status')).textContent).toBe('Copied');
    expect(writeText).toHaveBeenCalledWith('2026-10-04T10:00:02.000000+00:00 - org.quaia.Verifier - ERROR - Save failed');
  });

  it('copies the lines oldest first, as a log is read elsewhere', async () => {
    const writeText = vi.fn(async () => undefined);
    vi.stubGlobal('navigator', { clipboard: { writeText } });
    render(<LogTail lines={lines} firstLine={0} onClose={vi.fn()} />);

    fireEvent.click(screen.getByRole('button', { name: 'Copy the log' }));

    await screen.findByText('Copied');
    expect(writeText).toHaveBeenCalledWith(lines.join('\n'));
  });

  it('says that the browser blocked copying when the Clipboard API is missing', async () => {
    vi.stubGlobal('navigator', {});
    render(<LogTail lines={lines} firstLine={0} onClose={vi.fn()} />);

    fireEvent.click(screen.getByRole('button', { name: 'Copy the log' }));

    expect((await screen.findByText(COPY_BLOCKED)).getAttribute('role')).toBe('status');
  });
});
