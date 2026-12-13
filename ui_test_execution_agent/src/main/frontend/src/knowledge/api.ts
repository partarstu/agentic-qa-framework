/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { load } from '../api';
import type {
  ElementDetails,
  ElementPage,
  ElementSort,
  FailureHistory,
  GraphSlice,
  KnowledgeSummary,
  ProcedureDetails,
  SearchResults,
  TestCaseLens,
  WeeklyTrends,
} from './model';

export type { Loaded } from '../api';

const BASE = '/api/knowledge';

const read = <T,>(path: string, signal?: AbortSignal) => load<T>(`${BASE}${path}`, signal);

const id = (value: string) => encodeURIComponent(value);

export const fetchSummary = (signal?: AbortSignal) => read<KnowledgeSummary>('/summary', signal);

export const searchKnowledge = (query: string) => read<SearchResults>(`/search?q=${encodeURIComponent(query)}`);

export const fetchNeighbourhood = (procedureId: string) => read<GraphSlice>(`/procedures/${id(procedureId)}/neighbourhood`);

export const fetchTestCaseLens = (name: string) => read<TestCaseLens>(`/test-cases/procedures?name=${encodeURIComponent(name)}`);

export const fetchProcedure = (procedureId: string, signal?: AbortSignal) => read<ProcedureDetails>(`/procedures/${id(procedureId)}`, signal);

export const fetchElements = (sort: ElementSort, offset: number) => read<ElementPage>(`/elements?sort=${sort}&offset=${offset}`);

export const fetchElement = (elementId: string, signal?: AbortSignal) => read<ElementDetails>(`/elements/${id(elementId)}`, signal);

export const elementScreenshotUrl = (elementId: string) => `${BASE}/elements/${id(elementId)}/screenshot`;

export const appearanceScreenshotUrl = (elementId: string, appearanceId: string) =>
  `${BASE}/elements/${id(elementId)}/appearances/${id(appearanceId)}/screenshot`;

export const fetchOverview = (signal?: AbortSignal) => read<GraphSlice>('/overview', signal);

export const fetchTrends = (weeks: number, signal?: AbortSignal) => read<WeeklyTrends>(`/trends?weeks=${weeks}`, signal);

export const fetchFailures = (procedureId: string, signal?: AbortSignal) =>
  read<FailureHistory>(`/failures?procedureId=${id(procedureId)}`, signal);
