/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { useEffect, useEffectEvent, useRef } from 'react';
import type { Tab } from './tabs';

export const MOD_KEY = /Mac|iPhone|iPad/.test(navigator.platform) ? '⌘' : 'Ctrl';

const VIEW_KEYS: Partial<Record<string, Tab>> = { r: 'run', h: 'health', k: 'knowledge' };
const SEQUENCE_MILLIS = 1_000;

/** Keys pressed together (`+`), one after the other (`then`) or any one of a range (`to`). */
export interface Shortcut {
  keys: string[];
  join: '+' | 'then' | 'to';
  description: string;
}

export const SHORTCUTS: Shortcut[] = [
  { keys: [MOD_KEY, 'K'], join: '+', description: 'Search and jump' },
  { keys: ['G', 'R'], join: 'then', description: 'Go to the run' },
  { keys: ['G', 'H'], join: 'then', description: 'Go to the graph health' },
  { keys: ['G', 'K'], join: 'then', description: 'Go to the knowledge graph' },
  { keys: ['W'], join: '+', description: 'Go to the question the run waits on' },
  { keys: ['L'], join: '+', description: 'Show or hide the agent logs' },
  { keys: ['V'], join: '+', description: 'Open the live view large, or go back to the step' },
  { keys: ['1', '9'], join: 'to', description: 'Choose an answer of the open question by its number' },
  { keys: ['Shift', 'Esc'], join: '+', description: 'Give the keyboard back from the live view' },
  { keys: ['?'], join: '+', description: 'Show these shortcuts' },
];

/** Whether the key belongs to what the operator types or to a control that takes keys itself, so no shortcut may claim it. */
export function isTypingTarget(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) {
    return false;
  }
  return target.isContentEditable || target.matches('input, textarea, select') || target.closest('.live-stage') !== null;
}

interface Handlers {
  openPalette: () => void;
  showShortcuts: () => void;
  select: (tab: Tab) => void;
  goToPrompt: (() => void) | null;
  toggleLogs: () => void;
  toggleLiveView: (() => void) | null;
}

/** The panel's global keys; they stay out of fields, the live view and any open dialog, which keep their keys. */
export function useShortcuts(handlers: Handlers): void {
  const sequenceStartedAt = useRef(Number.NEGATIVE_INFINITY);

  const onKeyDown = useEffectEvent((event: KeyboardEvent) => {
    if (event.defaultPrevented || event.altKey || document.querySelector('dialog[open]')) {
      return;
    }
    if ((event.ctrlKey || event.metaKey) && !event.shiftKey && event.key.toLowerCase() === 'k') {
      event.preventDefault();
      handlers.openPalette();
      return;
    }
    if (event.ctrlKey || event.metaKey || isTypingTarget(event.target)) {
      return;
    }
    const key = event.key.toLowerCase();
    if (event.timeStamp - sequenceStartedAt.current < SEQUENCE_MILLIS) {
      sequenceStartedAt.current = Number.NEGATIVE_INFINITY;
      const tab = VIEW_KEYS[key];
      if (tab) {
        event.preventDefault();
        handlers.select(tab);
      }
      return;
    }
    if (key === 'g') {
      sequenceStartedAt.current = event.timeStamp;
    } else if (event.key === '?') {
      event.preventDefault();
      handlers.showShortcuts();
    } else if (key === 'w' && handlers.goToPrompt) {
      event.preventDefault();
      handlers.goToPrompt();
    } else if (key === 'l') {
      event.preventDefault();
      handlers.toggleLogs();
    } else if (key === 'v' && handlers.toggleLiveView) {
      event.preventDefault();
      handlers.toggleLiveView();
    }
  });

  useEffect(() => {
    const listener = (event: KeyboardEvent) => onKeyDown(event);
    document.addEventListener('keydown', listener);
    return () => document.removeEventListener('keydown', listener);
  }, []);
}
