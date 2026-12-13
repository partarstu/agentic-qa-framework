/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { ArrowLeft } from 'lucide-react';
import type { ParentSummary } from '../Prompt';

interface Props {
  parents: ParentSummary[];
  pending: boolean;
  onChoose: (parent: ParentSummary) => void;
  onBack: () => void;
}

/** Chooses which of several procedures that contain the edited one to edit instead. */
export function ParentChooser({ parents, pending, onChoose, onBack }: Props) {
  return (
    <section className="subview" aria-label="Choose the parent to edit">
      <button type="button" className="back" onClick={onBack}><ArrowLeft size={16} />Back to the procedure</button>
      <h3>Which parent do you want to edit?</h3>
      <ul className="choice-list">
        {parents.map((parent, index) => (
          <li key={parent.id} className="choice">
            <span className="choice-title">{parent.description}</span>
            <button type="button" autoFocus={index === 0} disabled={pending} onClick={() => onChoose(parent)}>Edit this one</button>
          </li>
        ))}
      </ul>
    </section>
  );
}
