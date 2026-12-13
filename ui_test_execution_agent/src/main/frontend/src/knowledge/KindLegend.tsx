/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import type { NodeKind } from './model';
import { KIND_LABELS } from './theme';

const KINDS: NodeKind[] = ['COMPOSITE', 'ATOMIC', 'ELEMENT', 'TEST_CASE'];

/** The legend entries of the node kinds, shared by the views that colour nodes by their kind. */
export function KindLegendEntries() {
  return KINDS.map((kind) => (
    <li key={kind}>
      <span className={`kind-swatch kind-${kind.toLowerCase()}`} aria-hidden="true" />
      {KIND_LABELS[kind]}
    </li>
  ));
}
