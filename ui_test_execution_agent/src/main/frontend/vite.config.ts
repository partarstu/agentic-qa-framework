/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { defineConfig } from 'vitest/config';
import react, { reactCompilerPreset } from '@vitejs/plugin-react';
import babel from '@rolldown/plugin-babel';
import type { Plugin } from 'vite';

const LAYER_ORDER_SHEET = '/layers.css';

/** Fails the build unless the page links the layer order before the bundle's sheets, whose chunks come in no fixed order. */
function layerOrderFirst(): Plugin {
  return {
    name: 'layer-order-first',
    apply: 'build',
    enforce: 'post',
    generateBundle(_options, bundle) {
      const page = bundle['index.html'];
      const html = page?.type === 'asset' ? String(page.source) : '';
      const first = /<link rel="stylesheet"[^>]*href="([^"]+)"/.exec(html)?.[1];
      if (first !== LAYER_ORDER_SHEET) {
        this.error(`index.html links ${first ?? 'no stylesheet'} first instead of ${LAYER_ORDER_SHEET}, so the layers would rank by chunk order`);
      }
    },
  };
}

export default defineConfig({
  plugins: [react(), babel({ presets: [reactCompilerPreset()] }), layerOrderFirst()],
  // Vitest empties CSS imports unless included; tokens.test.ts checks the contrast of the token values in the stylesheet.
  test: { css: { include: /\/tokens\.css/ } },
  build: {
    outDir: '../../../target/classes/panel',
    // Vite empties an output directory outside its root only when told to; stale hashed chunks would ship in the jar.
    emptyOutDir: true,
    license: { fileName: 'licenses.md' },
  },
});
