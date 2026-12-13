/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import './SignalMark.css';

/** The panel's mark: a signal head whose lit lamp follows the run, teal while it runs and amber while it waits for the operator. */
export function SignalMark({ waiting = false }: { waiting?: boolean }) {
  return (
    <svg className={waiting ? 'signal-mark signal-mark-waiting' : 'signal-mark'} viewBox="0 0 16 24" width="16" height="24" aria-hidden="true">
      <rect x="1" y="1" width="14" height="22" rx="7" className="signal-mark-head" />
      <circle cx="8" cy="7" r="3" className="signal-mark-lamp signal-mark-top" />
      <circle cx="8" cy="17" r="3" className="signal-mark-lamp signal-mark-bottom" />
    </svg>
  );
}
