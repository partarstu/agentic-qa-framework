/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
// @vitest-environment jsdom
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { axeViolations, installDom, stubFetch } from '../testing/dom';
import type { EditorNode, PayloadOf, PromptType, ReceivedPrompt } from './Prompt';
import { PromptFrame } from './PromptFrame';

installDom();

const ITEM = { description: 'Save the document', testData: ['report.txt'], precondition: false };

const FIELDS = {
  description: 'Save the document', additionalInfo: null, atomic: false, optional: false, prerequisites: [], effects: ['Document saved'],
  negatedEffects: [], testData: [], expectedResults: 'The document is saved',
};

const SAVED_CHILD = {
  id: 'child-1', description: 'Open the File menu', atomic: true, precondition: false, effects: [], negatedEffects: [], screenshotId: null,
};

const ROOT: EditorNode = {
  id: 'root-1', precondition: false, fields: FIELDS, targetElement: null, parents: [], testCases: ['Save flow'],
  children: [SAVED_CHILD, { ...SAVED_CHILD, id: null, description: 'Click Save' }],
};

const CHILD: EditorNode = {
  id: 'child-1', precondition: false, fields: { ...FIELDS, description: 'Open the File menu', atomic: true }, targetElement: null,
  children: [], parents: ['Save the document'], testCases: [],
};

const PAYLOADS: { [T in PromptType]: PayloadOf<T> } = {
  'start-step': { steps: [{ description: 'Open the editor', testData: [], expectedResults: 'The editor is open' }, { description: 'Save', testData: [], expectedResults: null }] },
  confirmation: { procedureDescription: 'Save the document', ancestors: ['Edit a report'], item: ITEM, beforeExecution: true },
  'next-action': { message: 'No procedure fits this step.', itemDescription: ITEM.description, precondition: false, actions: ['CREATE', 'BROWSE', 'CANCEL'] },
  message: { title: 'Element not found', message: 'The Save button is not on the screen.', severity: 'WARNING', screenshotId: 'shot-1' },
  'verification-failure': { verification: 'The document is saved', reason: 'No saved notice appeared.', screenshotId: null },
  'failure-context': { category: 'TIMEOUT', symptom: 'The dialog did not open.', categories: ['TIMEOUT', 'UNKNOWN'] },
  'procedure-editor': { create: false, item: ITEM, node: ROOT },
};

function promptOf<T extends PromptType>(type: T, countdown = true): ReceivedPrompt {
  return {
    id: `prompt-${type}`, type, payload: PAYLOADS[type], remainingMillis: 60_000, waitedMillis: 0, countdown, countdownMillis: countdown ? 60_000 : 0,
    held: false, paused: false, hasDefault: true,
    receivedAt: performance.now(),
  } as ReceivedPrompt;
}

function stubActions() {
  stubFetch((path) => {
    switch (path.split('/').pop()) {
      case 'similar-children':
        return { indices: [1] };
      case 'search-procedures':
        return { hits: [{ id: 'proc-1', description: 'Save via the toolbar', atomic: true, precondition: false, satisfiedPrerequisites: 0, totalPrerequisites: 0 }] };
      case 'open-procedure':
        return CHILD;
      case 'check-prerequisites':
        return { unmet: [{ phrase: 'The panel edit view is open', bestScore: 0.85, bestEffectPhrase: 'The edit view of the panel is opened' }] };
      default:
        return undefined;
    }
  });
}

function renderPrompt(prompt: ReceivedPrompt) {
  stubActions();
  render(<PromptFrame prompt={prompt} activity="Looking for the Save button" searchDelayMillis={0} onUnauthorized={vi.fn()} />);
}

const answers = () => vi.mocked(fetch).mock.calls.filter(([url]) => String(url).endsWith('/answer'));

describe('PromptFrame', () => {
  it('states what the agent last reported doing, which the run header leaves out while the run runs', () => {
    renderPrompt(promptOf('next-action'));

    expect(screen.getByRole('region', { name: 'No procedure fits this step.' }).textContent).toContain('Looking for the Save button');
  });

  it('keeps the page behind a modal prompt readable', () => {
    renderPrompt(promptOf('failure-context'));

    expect(screen.getByRole('dialog', { name: 'What went wrong?' }).classList).toContain('modal-see-through');
  });

  it('shows a confirmation in place, without a dialog, with Halt as its only answer, unnumbered and unfocused', () => {
    renderPrompt(promptOf('confirmation'));

    expect(screen.queryByRole('dialog')).toBeNull();
    const prompt = screen.getByRole('region', { name: 'Run this action?' });
    expect(within(prompt).getAllByRole('button')).toEqual([within(prompt).getByRole('button', { name: 'Halt' })]);
    expect(within(prompt).getByRole('button', { name: 'Halt' }).hasAttribute('aria-keyshortcuts')).toBe(false);
    expect(prompt.contains(document.activeElement)).toBe(false);

    fireEvent.keyDown(document.body, { key: '1' });

    expect(answers()).toHaveLength(0);
  });

  it('puts the start buttons above the steps, so the focused first button leaves the first steps in sight', () => {
    renderPrompt(promptOf('start-step'));

    const start = screen.getByRole('button', { name: 'Start from step 1' });
    expect(document.activeElement).toBe(start);
    expect(start.compareDocumentPosition(screen.getByRole('table')) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  });

  it.each(Object.keys(PAYLOADS) as PromptType[])('renders the %s prompt without axe violations', async (type) => {
    renderPrompt(promptOf(type));

    if (type === 'procedure-editor') {
      expect(await screen.findByText('Similar procedures exist')).toBeTruthy();
    }
    expect(await axeViolations()).toEqual([]);
  });

  it.each([
    ['PROCEED', 'Proceed with this step'],
    ['CONTINUE', 'Go on with the next step'],
  ] as const)('answers %s when the operator goes on from a halt', async (action, label) => {
    renderPrompt({ ...promptOf('next-action'), payload: { ...PAYLOADS['next-action'], actions: [action, 'RERUN_TEST_STEP', 'CANCEL'] } } as ReceivedPrompt);

    fireEvent.click(screen.getByRole('button', { name: label }));

    await waitFor(() => expect(answers()).toHaveLength(1));
    expect(JSON.parse(String(answers()[0][1]?.body))).toEqual({ action });
  });

  it('moves the focus to the procedure search when the operator browses existing procedures', async () => {
    renderPrompt(promptOf('next-action'));

    fireEvent.click(screen.getByRole('button', { name: 'Browse existing procedures' }));

    await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('searchbox', { name: 'Search procedures' })));
    expect(await screen.findByText('Save via the toolbar')).toBeTruthy();
    expect(await axeViolations()).toEqual([]);
  });

  it('moves the focus into an opened child step and back to its Edit button when the operator leaves it', async () => {
    renderPrompt(promptOf('procedure-editor', false));
    await screen.findByText('Similar procedures exist');
    const edit = screen.getByRole('button', { name: 'Edit' });
    // The similar-procedures tag can render before the call's pending state clears, and a click on the still disabled button is lost
    await waitFor(() => expect(edit).toHaveProperty('disabled', false));
    edit.focus();

    fireEvent.click(edit);

    await waitFor(() => expect(screen.getByRole('textbox', { name: 'Description' })).toHaveProperty('value', 'Open the File menu'));
    await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('textbox', { name: 'Description' })));

    fireEvent.click(screen.getByRole('button', { name: 'Back to the parent' }));

    await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Edit' })));
  });

  describe('prerequisite check', () => {
    const editorWithPrerequisite = () => ({
      ...promptOf('procedure-editor', false),
      payload: {
        ...PAYLOADS['procedure-editor'],
        node: { ...ROOT, children: [SAVED_CHILD], fields: { ...FIELDS, prerequisites: ['The panel edit view is open'] } },
      },
    }) as ReceivedPrompt;
    const checks = () => vi.mocked(fetch).mock.calls.filter(([url]) => String(url).endsWith('/check-prerequisites'));

    it('asks before saving a procedure whose prerequisite no state of the run matches, and saves once the operator confirms', async () => {
      renderPrompt(editorWithPrerequisite());

      fireEvent.click(screen.getByRole('button', { name: 'Save the changes' }));

      const dialog = await screen.findByRole('dialog', { name: 'Save with prerequisites the run does not meet?' });
      expect(JSON.parse(String(checks()[0][1]?.body))).toEqual({ prerequisites: ['The panel edit view is open'], levels: [] });
      expect(answers()).toHaveLength(0);
      fireEvent.click(within(dialog).getByRole('button', { name: 'Save anyway' }));

      await waitFor(() => expect(answers()).toHaveLength(1));
      expect(JSON.parse(String(answers()[0][1]?.body))).toMatchObject({ outcome: 'SAVE' });
    });

    it('marks the unmet prerequisite and replaces it with the closest state of the run', async () => {
      renderPrompt(editorWithPrerequisite());
      fireEvent.click(screen.getByRole('button', { name: 'Save the changes' }));
      fireEvent.click(await screen.findByRole('button', { name: 'Fix the prerequisites' }));
      const marks = screen.getByRole('list', { name: 'Prerequisites no state of the run matches' });
      expect(marks.textContent).toContain('The closest one is “The edit view of the panel is opened”.');

      fireEvent.click(within(marks).getByRole('button', { name: 'Use the closest state' }));

      expect(screen.getByDisplayValue('The edit view of the panel is opened')).toBeTruthy();
      expect(screen.queryByRole('list', { name: 'Prerequisites no state of the run matches' })).toBeNull();
      expect(answers()).toHaveLength(0);
    });
  });

  describe('countdown', () => {
    const countdownCalls = () => vi.mocked(fetch).mock.calls.map(([url]) => String(url).split('/').pop())
      .filter((call) => ['hold', 'pause', 'resume'].includes(call ?? ''));

    it('pauses while the pointer is on the prompt and resumes once it leaves, in that order', async () => {
      renderPrompt(promptOf('confirmation'));
      const prompt = screen.getByRole('region', { name: 'Run this action?' });

      fireEvent.pointerEnter(prompt);
      fireEvent.pointerLeave(prompt);

      await waitFor(() => expect(countdownCalls()).toEqual(['pause', 'resume']));
      expect(screen.queryByRole('button', { name: /hold/i })).toBeNull();
    });

    it('holds the countdown once the keyboard moves the focus through the prompt', async () => {
      renderPrompt(promptOf('confirmation'));

      fireEvent.keyDown(screen.getByRole('button', { name: 'Halt' }), { key: 'Tab' });

      await waitFor(() => expect(countdownCalls()).toEqual(['hold']));
    });

    it('states the frozen time left while paused', () => {
      renderPrompt({ ...promptOf('confirmation'), paused: true, remainingMillis: 4_000 });

      expect(screen.getByRole('timer').textContent).toContain('The action proceeds in 4 s once the pointer leaves the prompt.');
    });

    it('leaves a prompt without a countdown alone', () => {
      renderPrompt(promptOf('confirmation', false));

      fireEvent.pointerEnter(screen.getByRole('region', { name: 'Run this action?' }));

      expect(countdownCalls()).toEqual([]);
    });
  });

  describe('answer keys', () => {
    it('answers with the number of a choice', async () => {
      renderPrompt(promptOf('next-action'));

      fireEvent.keyDown(document.activeElement ?? document.body, { key: '1' });

      await waitFor(() => expect(answers()).toHaveLength(1));
      expect(JSON.parse(String(answers()[0][1]?.body))).toEqual({ action: 'CREATE' });
    });

    it('leaves a number typed into a field alone', async () => {
      renderPrompt(promptOf('next-action'));
      fireEvent.click(screen.getByRole('button', { name: 'Browse existing procedures' }));
      const search = await screen.findByRole('searchbox', { name: 'Search procedures' });

      fireEvent.keyDown(search, { key: '1' });

      expect(await screen.findByText('Save via the toolbar')).toBeTruthy();
      expect(answers()).toHaveLength(0);
    });

    it('does not answer from a confirmation the prompt opened over itself', async () => {
      renderPrompt(promptOf('next-action'));
      fireEvent.keyDown(document.activeElement ?? document.body, { key: '3' });
      const keep = await screen.findByRole('button', { name: 'Keep it running' });

      fireEvent.keyDown(keep, { key: '1' });

      expect(answers()).toHaveLength(0);
    });
  });
});
