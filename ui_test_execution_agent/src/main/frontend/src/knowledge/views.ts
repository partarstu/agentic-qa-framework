/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { Brain, ChartColumn, History, Images, Network, type LucideIcon } from 'lucide-react';

// Apart from the lazily loaded tab, so the command palette can list the views without loading them
export type KnowledgeView = 'map' | 'elements' | 'brain' | 'trends' | 'failures';

export const KNOWLEDGE_VIEWS: { id: KnowledgeView; label: string; Icon: LucideIcon }[] = [
  { id: 'map', label: 'Map', Icon: Network },
  { id: 'elements', label: 'Elements', Icon: Images },
  { id: 'brain', label: 'Brain', Icon: Brain },
  { id: 'trends', label: 'Trends', Icon: ChartColumn },
  { id: 'failures', label: 'Failures', Icon: History },
];
