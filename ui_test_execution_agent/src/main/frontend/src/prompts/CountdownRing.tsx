/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import './prompts.css';

const RING_RADIUS = 17;
const RING_LENGTH = 2 * Math.PI * RING_RADIUS;

/** The share of a countdown still left as a draining ring around the time left; decorative, so the caller states the time as text. */
export function CountdownRing({ fraction, text, urgent }: { fraction: number; text: string; urgent: boolean }) {
  return (
    <span className={urgent ? 'ring ring-urgent' : 'ring'} aria-hidden="true">
      <svg viewBox="0 0 40 40" width="40" height="40">
        <circle className="ring-track" cx="20" cy="20" r={RING_RADIUS} />
        <circle className="ring-fill" cx="20" cy="20" r={RING_RADIUS} strokeDasharray={RING_LENGTH}
          strokeDashoffset={RING_LENGTH * (1 - fraction)} />
      </svg>
      <span className="ring-text">{text}</span>
    </span>
  );
}
