/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import type { AnswerOf, PromptOfType, PromptType } from './Prompt';
import type { ActionCall } from './useAnswer';

/** What the frame hands the body of a prompt: the prompt, its typed answer, its actions and whether a call is running. */
export interface BodyProps<T extends PromptType> {
  prompt: PromptOfType<T>;
  answer: (value: AnswerOf<T>) => void;
  call: ActionCall;
  pending: boolean;
  searchDelayMillis: number;
  /** Holds the countdown, e.g. once the operator starts typing, so a slow typist is never cut off. */
  hold: () => void;
}
