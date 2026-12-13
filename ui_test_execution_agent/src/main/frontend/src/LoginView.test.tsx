/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
// @vitest-environment jsdom
import { render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { LoginView } from './LoginView';
import { axeViolations, installDom } from './testing/dom';
import type { Displaced } from './types';

installDom();

const TAKEN_OVER: Displaced = { reason: 'taken-over', at: '2026-10-04T10:00:00Z', sourceIp: '10.0.0.7', browser: 'Firefox' };

describe('LoginView', () => {
  it('is one main landmark with the panel heading, a labelled password field and no axe violations', async () => {
    render(<LoginView notice={null} onLoggedIn={vi.fn()} />);

    expect(screen.getByRole('main')).toBeTruthy();
    expect(screen.getByRole('heading', { level: 1, name: 'Operator panel' })).toBeTruthy();
    expect(document.activeElement).toBe(screen.getByLabelText('Panel password'));
    expect(await axeViolations()).toEqual([]);
  });

  it('has no axe violations with the notice of a taken-over session', async () => {
    render(<LoginView notice={TAKEN_OVER} onLoggedIn={vi.fn()} />);

    expect(await axeViolations()).toEqual([]);
  });
});
