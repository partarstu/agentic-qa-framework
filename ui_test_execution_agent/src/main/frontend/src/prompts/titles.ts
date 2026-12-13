/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import type { PromptView } from './Prompt';

export function promptTitle(prompt: PromptView): string {
  switch (prompt.type) {
    case 'start-step':
      return 'Where should the run start?';
    case 'confirmation':
      return prompt.payload.beforeExecution ? 'Run this action?' : 'Action executed. Go on?';
    case 'next-action':
      return prompt.payload.message;
    case 'message':
      return prompt.payload.title;
    case 'verification-failure':
      return 'A verification failed';
    case 'failure-context':
      return 'What went wrong?';
    case 'procedure-editor':
      return prompt.payload.create ? 'Teach the agent a new procedure' : 'Edit the procedure';
  }
}
