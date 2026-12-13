/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { AppWindow, ShieldAlert } from 'lucide-react';
import { localTime } from './format';
import type { Displaced } from './types';
import './DisplacedNotice.css';

interface Props {
  displaced: Displaced;
  onUseHere?: () => void;
}

export function DisplacedNotice({ displaced, onUseHere }: Props) {
  if (displaced.reason === 'other-tab') {
    return (
      <section className="notice" role="status">
        <AppWindow size={22} className="notice-icon" />
        <div className="notice-body">
          <h2>This panel is open in another tab</h2>
          <p>
            Since {localTime(displaced.at)} another tab of this browser gets the updates. Only one tab gets them at a time.
          </p>
        </div>
        {onUseHere && (
          <button type="button" className="primary" onClick={onUseHere}>
            Use here
          </button>
        )}
      </section>
    );
  }
  return (
    <section className="notice notice-alert" role="alert">
      <ShieldAlert size={22} className="notice-icon" />
      <div className="notice-body">
        <h2>Another login took over this panel</h2>
        <p>
          At {localTime(displaced.at)} from {displaced.sourceIp}, with the browser “{displaced.browser}”.
        </p>
        <p>If this wasn't you, change the panel password.</p>
      </div>
    </section>
  );
}
