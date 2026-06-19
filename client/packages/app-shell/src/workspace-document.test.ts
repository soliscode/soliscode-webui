import { describe, expect, it } from 'vitest';

import { parseWorkspace, serializeWorkspace, WORKSPACE_DOCUMENT_VERSION } from './workspace-document.js';

describe('workspace-document', () => {
  const layout = { grid: { root: 1 }, panels: { p1: { params: { contentId: 'view.x' } } } };

  it('round-trips layout + per-panel view state through the versioned envelope', () => {
    const viewState = { p1: { sort: [{ column: 'price', dir: 'desc' }] } };
    const json = serializeWorkspace(layout, viewState);
    expect((JSON.parse(json) as { version: number }).version).toBe(WORKSPACE_DOCUMENT_VERSION);
    expect(parseWorkspace(json)).toEqual({ layout, viewState });
  });

  it('returns null for corrupt or non-object JSON', () => {
    expect(parseWorkspace('{not json')).toBeNull();
    expect(parseWorkspace('null')).toBeNull();
    expect(parseWorkspace('42')).toBeNull();
  });

  it('returns null for a foreign/future envelope version (do not guess)', () => {
    const future = JSON.stringify({ version: 999, layout, viewState: {} });
    expect(parseWorkspace(future)).toBeNull();
  });

  it('returns null for an envelope missing its layout', () => {
    expect(parseWorkspace(JSON.stringify({ version: WORKSPACE_DOCUMENT_VERSION, viewState: {} }))).toBeNull();
  });

  it('reads a legacy bare-layout document (pre-envelope) as a layout with no view state', () => {
    expect(parseWorkspace(JSON.stringify(layout))).toEqual({ layout, viewState: {} });
  });

  it('defaults a missing/garbled viewState to empty', () => {
    const doc = JSON.stringify({ version: WORKSPACE_DOCUMENT_VERSION, layout, viewState: 'nope' });
    expect(parseWorkspace(doc)?.viewState).toEqual({});
  });
});
