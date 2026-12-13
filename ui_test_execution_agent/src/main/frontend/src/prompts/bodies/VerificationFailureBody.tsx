/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { Play } from 'lucide-react';
import { Screenshot } from '../../kit/Screenshot';
import { imageUrl } from '../api';
import type { BodyProps } from '../body';

/** A verification that did not hold, with the agent's reason and the screen it judged. */
export function VerificationFailureBody({ prompt, answer, pending }: BodyProps<'verification-failure'>) {
  const { verification, reason, screenshotId } = prompt.payload;
  return (
    <>
      <dl className="facts">
        <dt>Expected</dt>
        <dd className="fact-strong">{verification}</dd>
        <dt>Why it failed</dt>
        <dd>{reason}</dd>
      </dl>
      {screenshotId && <Screenshot src={imageUrl(prompt.id, screenshotId)} alt="The screen the verification judged" />}
      <div className="answers">
        <button type="button" className="primary" autoFocus disabled={pending} onClick={() => answer({})}><Play size={16} />Continue</button>
      </div>
    </>
  );
}
