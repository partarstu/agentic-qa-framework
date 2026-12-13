/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { Hand } from 'lucide-react';
import { AnswerOptions } from '../AnswerOptions';
import type { BodyProps } from '../body';
import { ItemContext } from './ItemContext';

/** Shows the step the run is about to execute, or has just executed, within the composites it was decomposed from. */
export function ConfirmationBody({ prompt, answer, pending }: BodyProps<'confirmation'>) {
  const { procedureDescription, ancestors, item, beforeExecution } = prompt.payload;
  return (
    <>
      <ItemContext item={item} />
      <dl className="facts">
        <dt>{beforeExecution ? 'Step to execute' : 'Executed step'}</dt>
        <dd className="fact-strong">{procedureDescription}</dd>
        {ancestors.length > 0 && (
          <>
            <dt>Part of</dt>
            <dd>
              <ol className="chain">
                {ancestors.map((ancestor, index) => <li key={index}>{ancestor}</li>)}
              </ol>
            </dd>
          </>
        )}
      </dl>
      <AnswerOptions
        disabled={pending}
        autoFocus={false}
        numbered={false}
        options={[
          {
            id: 'halt', label: 'Halt', hint: 'Stop here and decide how the run goes on', Icon: Hand, tone: 'danger',
            onChoose: () => answer({ decision: 'HALTED' }),
          },
        ]}
      />
    </>
  );
}
