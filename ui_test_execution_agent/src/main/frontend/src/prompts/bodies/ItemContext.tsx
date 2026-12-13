/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import type { ItemView } from '../Prompt';

/** The test step or precondition the run is executing, so the operator always sees what the question is about. */
export function ItemContext({ item }: { item: ItemView }) {
  const testData = item.testData.filter((value) => value.trim() !== '');
  return (
    <dl className="item-context">
      <dt>{item.precondition ? 'Current precondition' : 'Current test step'}</dt>
      <dd>{item.description}</dd>
      {testData.length > 0 && (
        <>
          <dt>Test data</dt>
          <dd>{testData.join(', ')}</dd>
        </>
      )}
    </dl>
  );
}
