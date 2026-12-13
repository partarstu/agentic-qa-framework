/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { useEffect, useEffectEvent, useRef, useState } from 'react';
import type { Loaded } from './api';

export interface LoadState<T> {
  /** The newest outcome, kept while a newer key or a reload loads; null until the first one arrives. */
  loaded: Loaded<T> | null;
  loading: boolean;
  reload: () => void;
}

/**
 * Reads once per key and again on every reload, aborting a read that a newer key or an unmount supersedes; a view that
 * `<Activity>` shows again keeps what it already read instead of reading it twice.
 */
export function useLoaded<T>(key: string, read: (signal: AbortSignal) => Promise<Loaded<T>>, onUnauthorized: () => void): LoadState<T> {
  const [result, setResult] = useState<{ key: string; loaded: Loaded<T> } | null>(null);
  const [version, setVersion] = useState(0);
  const readKey = useRef<string | null>(null);
  const readNow = useEffectEvent(read);
  const handleUnauthorized = useEffectEvent(onUnauthorized);
  const versionedKey = `${version}:${key}`;

  useEffect(() => {
    if (readKey.current === versionedKey) {
      return;
    }
    const controller = new AbortController();
    void readNow(controller.signal).then((loaded) => {
      if (controller.signal.aborted) {
        return;
      }
      if (loaded.kind === 'unauthorized') {
        handleUnauthorized();
        return;
      }
      readKey.current = versionedKey;
      setResult({ key: versionedKey, loaded });
    });
    return () => controller.abort();
  }, [versionedKey]);

  return { loaded: result?.loaded ?? null, loading: result?.key !== versionedKey, reload: () => setVersion(version + 1) };
}
