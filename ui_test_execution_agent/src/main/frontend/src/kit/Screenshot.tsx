/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { useState } from 'react';
import { useTooltip } from './Tooltip';
import './Screenshot.css';

interface Props {
  src: string;
  alt: string;
  size?: 'thumb' | 'card' | 'full';
}

/** A screenshot shown at a readable size that opens at its natural size on click. */
export function Screenshot({ src, alt, size = 'full' }: Props) {
  const [zoomed, setZoomed] = useState(false);
  const { trigger, tooltip } = useTooltip(zoomed ? 'Show smaller' : 'Show at full size');
  return (
    <>
      <button
        type="button"
        className={`screenshot screenshot-${size}${zoomed ? ' screenshot-zoomed' : ''}`}
        onClick={() => setZoomed(!zoomed)}
        aria-pressed={zoomed}
        {...trigger}
      >
        <img src={src} alt={alt} loading="lazy" />
      </button>
      {tooltip}
    </>
  );
}
