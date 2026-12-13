/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { CircleAlert, Eye, EyeOff, LoaderCircle } from 'lucide-react';
import { useActionState, useId, useState } from 'react';
import { login } from './api';
import { DisplacedNotice } from './DisplacedNotice';
import { IconButton } from './kit/IconButton';
import { SignalMark } from './kit/SignalMark';
import type { Displaced, SessionInfo } from './types';
import './LoginView.css';

const ERRORS: Record<string, string> = {
  rejected: 'Wrong password. Use the panel password of this deployment.',
  'rate-limited': 'Too many attempts. Wait a minute, then try again.',
  failed: 'The agent does not answer. Check that it is running, then try again.',
};

interface Props {
  notice: Displaced | null;
  onLoggedIn: (info: SessionInfo) => void;
}

export function LoginView({ notice, onLoggedIn }: Props) {
  const [revealed, setRevealed] = useState(false);
  const passwordId = useId();
  const errorId = useId();
  const [error, submit, pending] = useActionState(async (_previous: string | null, form: FormData) => {
    const result = await login(String(form.get('password') ?? ''));
    if (result.kind === 'ok') {
      onLoggedIn(result.info);
      return null;
    }
    return ERRORS[result.kind];
  }, null);

  return (
    <main className="login">
      {notice && <DisplacedNotice displaced={notice} />}
      <form className="login-form card" action={submit}>
        <div className="login-head">
          <SignalMark />
          <div>
            <h1>Operator panel</h1>
            <p className="muted">Watch and steer the UI test agent.</p>
          </div>
        </div>
        <label htmlFor={passwordId}>Panel password</label>
        <div className="password-field">
          <input id={passwordId} name="password" type={revealed ? 'text' : 'password'} autoComplete="current-password" required autoFocus
            aria-invalid={error ? true : undefined} aria-describedby={error ? errorId : undefined} />
          <IconButton icon={revealed ? EyeOff : Eye} label="Show password" small aria-pressed={revealed} onClick={() => setRevealed(!revealed)} />
        </div>
        {error && (
          <p id={errorId} className="form-error alert" role="alert">
            <CircleAlert size={18} />
            {error}
          </p>
        )}
        <button type="submit" className="primary" disabled={pending} aria-busy={pending}>
          {pending && <LoaderCircle size={18} className="spin" />}
          {pending ? 'Logging in…' : 'Log in'}
        </button>
      </form>
    </main>
  );
}
