/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { CircleCheck, CircleDashed, Hand, OctagonAlert, SquareX, TriangleAlert, type LucideIcon } from 'lucide-react';
import type { ReactNode } from 'react';
import type { ItemStatus, RunStatus } from '../types';
import './Aspect.css';

export type Tone = 'passed' | 'failed' | 'warning' | 'error' | 'running' | 'waiting' | 'neutral';

const SHAPES: Record<Exclude<Tone, 'running'>, LucideIcon> = {
  passed: CircleCheck,
  failed: SquareX,
  warning: TriangleAlert,
  waiting: Hand,
  error: OctagonAlert,
  neutral: CircleDashed,
};

/** A status as a signal aspect: a colour, a shape of its own and a word, so it never depends on colour alone. */
export function Aspect({ tone, children, quiet = false }: { tone: Tone; children: ReactNode; quiet?: boolean }) {
  const Shape = tone === 'running' ? null : SHAPES[tone];
  return (
    <span className={`aspect aspect-${tone}${quiet ? ' aspect-quiet' : ''}`}>
      {Shape ? <Shape size={14} strokeWidth={2.25} /> : <span className="aspect-pulse" aria-hidden="true" />}
      {children}
    </span>
  );
}

export const RUN_STATUS_TONES: Record<RunStatus, Tone> = {
  IDLE: 'neutral',
  RUNNING: 'running',
  PASSED: 'passed',
  FAILED: 'failed',
  ERROR: 'error',
  ABORTED: 'neutral',
};

export const ITEM_STATUS_TONES: Record<ItemStatus, Tone> = {
  PENDING: 'neutral',
  RUNNING: 'running',
  PASSED: 'passed',
  FAILED: 'failed',
  ERROR: 'error',
};
