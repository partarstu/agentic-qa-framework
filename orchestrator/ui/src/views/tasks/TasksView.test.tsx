// SPDX-FileCopyrightText: 2025-2026 Taras Paruta (partarstu@gmail.com)
//
// SPDX-License-Identifier: AGPL-3.0-only

// @vitest-environment jsdom
import { fireEvent, screen, within } from '@testing-library/react';
import { beforeEach, describe, expect, it } from 'vitest';
import { axeViolations, installDom } from '../../testing/dom';
import { task } from '../../testing/fixtures';
import { json, stubRoutes } from '../../testing/network';
import { renderView } from '../../testing/render';
import type { TaskInfo } from '../../types/dashboard';
import { taskMorphName, TasksView } from './TasksView';

installDom();

let tasks: TaskInfo[] | Promise<never> | Response = [];

const usage = (total: number, cost: number | null) => ({
  modelName: 'gemini-3-flash', inputTokens: total, outputTokens: 0, totalTokens: total, cacheReadTokens: 0, requests: 1, toolCalls: 0, costUsd: cost,
});

const TASKS = [
  task({ taskId: 'task-1', description: 'Review story QA-7', startTime: '2026-10-16T10:00:00Z', durationMs: 60_000, tokenUsage: usage(500, 0.01) }),
  task({ taskId: 'task-2', description: 'Run TC-1', agentId: 'ui', agentName: 'UI test execution', status: 'FAILED', startTime: '2026-10-16T11:00:00Z',
    durationMs: 5_000, tokenUsage: usage(2_000, null) }),
  task({ taskId: 'task-3', description: 'Review story QA-8', status: 'RUNNING', startTime: '2026-10-16T12:00:00Z', endTime: null, durationMs: null }),
];

const rowNames = () => screen.getAllByRole('rowheader').map((cell) => cell.textContent);

describe('TasksView', () => {
  beforeEach(() => {
    stubRoutes(() => tasks);
  });

  it('lists the tasks newest first in a captioned table with scoped headers', async () => {
    tasks = TASKS;
    renderView(<TasksView />);

    expect(await screen.findByRole('table', { name: 'The last 100 tasks, the most the orchestrator returns' })).toBeTruthy();
    expect(rowNames()).toEqual(['Review story QA-8', 'Run TC-1', 'Review story QA-7']);
    expect(screen.getByRole('columnheader', { name: /Started/ }).getAttribute('aria-sort')).toBe('descending');
    const failed = screen.getByRole('row', { name: /Run TC-1/ });
    expect(within(failed).getByText('Failed')).toBeTruthy();
    expect(within(failed).getByText('Not priced')).toBeTruthy();
    expect(await axeViolations()).toEqual([]);
  });

  it('sorts by a column, reversing on a second click, with the missing figures last', async () => {
    tasks = TASKS;
    renderView(<TasksView />);
    await screen.findByRole('table');

    fireEvent.click(screen.getByRole('button', { name: 'Tokens' }));
    expect(screen.getByRole('columnheader', { name: /Tokens/ }).getAttribute('aria-sort')).toBe('ascending');
    expect(rowNames()).toEqual(['Review story QA-7', 'Run TC-1', 'Review story QA-8']);

    fireEvent.click(screen.getByRole('button', { name: /Tokens/ }));
    expect(rowNames()).toEqual(['Run TC-1', 'Review story QA-7', 'Review story QA-8']);
    expect(screen.getByRole('columnheader', { name: /Started/ }).getAttribute('aria-sort')).toBeNull();
  });

  it('filters by status, agent and text, and says when nothing matches', async () => {
    tasks = TASKS;
    renderView(<TasksView />);
    await screen.findByRole('table');

    fireEvent.change(screen.getByRole('combobox', { name: 'Agent' }), { target: { value: 'requirements' } });
    expect(rowNames()).toEqual(['Review story QA-8', 'Review story QA-7']);
    fireEvent.change(screen.getByRole('searchbox', { name: 'Search the tasks' }), { target: { value: 'qa-7' } });
    expect(rowNames()).toEqual(['Review story QA-7']);
    expect(screen.getByText('1 of 3 tasks')).toBeTruthy();
    fireEvent.change(screen.getByRole('combobox', { name: 'Status' }), { target: { value: 'FAILED' } });

    expect(screen.getByText('No task matches the filters.')).toBeTruthy();
  });

  it('opens the task sheet from a row', async () => {
    tasks = TASKS;
    const { navigation } = renderView(<TasksView />);

    fireEvent.click(await screen.findByRole('button', { name: 'Run TC-1' }));

    expect(navigation.openTask).toHaveBeenCalledWith('task-2');
  });

  it('keeps the row button, the focus return target, while its title morphs into the open sheet', async () => {
    tasks = TASKS;
    const { rerender } = renderView(<TasksView />);
    const button = await screen.findByRole('button', { name: 'Run TC-1' });

    rerender(<TasksView />, { openTaskId: 'task-2' });

    expect(screen.getByRole('button', { name: 'Run TC-1' })).toBe(button);
  });

  it('names the morph with a CSS identifier whatever the task id holds', () => {
    expect(taskMorphName('3f01c748-2e9d')).toBe('task-3f01c748-2e9d');
    expect(taskMorphName('a b/c:d')).toBe('task-a_b_c_d');
  });

  it('says that there are no tasks yet', async () => {
    tasks = [];
    renderView(<TasksView />);

    expect(await screen.findByText('No tasks yet')).toBeTruthy();
    expect(await axeViolations()).toEqual([]);
  });

  it('shows the loading and the error state', async () => {
    tasks = new Promise<never>(() => undefined);
    renderView(<TasksView />);
    expect(screen.getByText('Loading the tasks…')).toBeTruthy();

    tasks = json({ detail: 'Bad request' }, { status: 400 });
    renderView(<TasksView />);
    expect((await screen.findByRole('alert')).textContent).toContain('The orchestrator did not answer');
  });
});
