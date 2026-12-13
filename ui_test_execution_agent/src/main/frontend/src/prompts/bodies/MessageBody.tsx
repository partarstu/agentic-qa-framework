/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { Play } from 'lucide-react';
import { Aspect, type Tone } from '../../kit/Aspect';
import { Screenshot } from '../../kit/Screenshot';
import { imageUrl } from '../api';
import type { BodyProps } from '../body';
import type { Severity } from '../Prompt';

const SEVERITY_LABELS: Record<Severity, string> = { INFO: 'For your information', WARNING: 'Warning', ERROR: 'Error' };

const SEVERITY_TONES: Record<Severity, Tone> = { INFO: 'neutral', WARNING: 'warning', ERROR: 'failed' };

/** Something the operator should know before the run goes on, with the screen it happened on when there is one. */
export function MessageBody({ prompt, answer, pending }: BodyProps<'message'>) {
  const { message, screenshotId, severity } = prompt.payload;
  return (
    <>
      <p className="severity-label"><Aspect tone={SEVERITY_TONES[severity]}>{SEVERITY_LABELS[severity]}</Aspect></p>
      <p className="prose prose-pre">{message}</p>
      {screenshotId && <Screenshot src={imageUrl(prompt.id, screenshotId)} alt="The screen when this happened" />}
      <div className="answers">
        <button type="button" className="primary" autoFocus disabled={pending} onClick={() => answer({})}><Play size={16} />Continue</button>
      </div>
    </>
  );
}
