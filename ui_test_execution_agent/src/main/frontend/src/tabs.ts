/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import type { PromptView } from './prompts/Prompt';

export type Tab = 'run' | 'health' | 'knowledge';

/** The selected tab and the last prompt that selected *Run*, so the same prompt sent again does not switch a second time. */
export interface TabState {
  selected: Tab;
  followedPromptId: string | null;
}

export const INITIAL_TABS: TabState = { selected: 'run', followedPromptId: null };

/** The id of the open prompt unless its countdown applies a default unanswered, which needs the operator on no tab. */
export function promptToFollow(prompt: Pick<PromptView, 'id' | 'countdown' | 'hasDefault'> | null): string | null {
  return prompt === null || (prompt.countdown && prompt.hasDefault) ? null : prompt.id;
}

/**
 * Selects *Run* for a new prompt, whose questions cannot be answered on a hidden tab; returns the same state when nothing changes,
 * so a snapshot or a hold re-sending the open prompt leaves the operator where they went.
 */
export function followPrompt(state: TabState, promptId: string | null): TabState {
  if (promptId === null || promptId === state.followedPromptId) {
    return state;
  }
  return { selected: 'run', followedPromptId: promptId };
}

export function selectTab(state: TabState, tab: Tab): TabState {
  return state.selected === tab ? state : { ...state, selected: tab };
}
