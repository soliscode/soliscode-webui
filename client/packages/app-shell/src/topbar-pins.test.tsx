/**
 * The topbar strip and `action:` pin entries (ADR-0029 §6).
 *
 * This file exists because of a defect the MR review found: the interpreter emitted
 * `toolbars.topbar: "pinned"` actions into the `chrome.topbar.pins` default, the pin editor could write
 * them, a cross-language fixture asserted the default CONTAINED one — and the strip resolved every
 * entry as a settings declaration, so the action published, validated, appeared in the default, and
 * rendered nothing. Every gate was green. Nothing had ever asked the strip to render an action.
 */
import { SettingsService } from '@soliscode/settings';
import { render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { parseAppModel } from './interpreter.js';
import { MAX_PINS } from './pin-policy.js';
import { TopbarPins } from './topbar-pins.js';

const DOC = JSON.stringify({
  metadataVersion: '1.9',
  app: { id: 'a', version: '1' },
  actions: [
    {
      name: 'save',
      label: 'Save Workspace',
      target: { builtin: 'settings' },
      toolbars: { topbar: 'pinned' },
    },
  ],
});

function mount(doc = DOC): { invoked: string[] } {
  const model = parseAppModel(doc);
  const service = new SettingsService();
  service.setMetadataDeclarations(model.settings);
  const invoked: string[] = [];
  render(
    <TopbarPins
      service={service}
      appId="a"
      declarations={model.settings}
      actions={{}}
      actionRegistry={model.actions}
      invokeAction={(action) => invoked.push(action.id)}
      labelStyle="both"
      settingsLoaded
    />
  );
  return { invoked };
}

describe('TopbarPins and action entries', () => {
  it('renders an action pinned to the topbar, and invokes it', async () => {
    const { invoked } = mount();
    const button = await screen.findByText('Save Workspace');
    button.click();
    expect(invoked).toEqual(['save']);
  });

  it('an entry naming an action this app does not declare is skipped, not thrown', () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    const model = parseAppModel(DOC);
    const service = new SettingsService();
    service.setMetadataDeclarations(model.settings);
    void service
      .accessor({ appId: 'a' })
      .set('chrome.topbar.pins', JSON.stringify(['action:global:#gone']), 'app');
    render(
      <TopbarPins
        service={service}
        appId="a"
        declarations={model.settings}
        actions={{}}
        actionRegistry={model.actions}
        invokeAction={() => undefined}
        labelStyle="both"
        settingsLoaded
      />
    );
    expect(screen.queryByText('Save Workspace')).toBeNull();
    warn.mockRestore();
  });

  it('caps what it RENDERS at MAX_PINS, since the stored list is no longer capped', () => {
    // The cap moved to the surface when a pin list became an app-wide union across panels and views.
    // The topbar is the one surface that predates that move, and it is where the old cap used to live.
    //
    // The stored list is set EXPLICITLY so the assertion measures the cap and nothing else: relying on
    // the emitted default mixes in the framework trio, whose renderability depends on theme context
    // this bare harness does not supply — so the boundary would move for a reason unrelated to the cap.
    const many = Array.from({ length: MAX_PINS + 5 }, (_, i) => ({
      name: `a${String(i)}`,
      label: `Action ${String(i)}`,
      target: { builtin: 'settings' },
      toolbars: { topbar: 'pinned' },
    }));
    const doc = JSON.stringify({
      metadataVersion: '1.9',
      app: { id: 'a', version: '1' },
      actions: many,
    });
    const model = parseAppModel(doc);
    const service = new SettingsService();
    service.setMetadataDeclarations(model.settings);
    void service
      .accessor({ appId: 'a' })
      .set(
        'chrome.topbar.pins',
        JSON.stringify(many.map((a) => `action:global:#${a.name}`)),
        'app'
      );
    render(
      <TopbarPins
        service={service}
        appId="a"
        declarations={model.settings}
        actions={{}}
        actionRegistry={model.actions}
        invokeAction={() => undefined}
        labelStyle="both"
        settingsLoaded
      />
    );
    expect(screen.queryByText(`Action ${String(MAX_PINS - 1)}`)).not.toBeNull();
    expect(screen.queryByText(`Action ${String(MAX_PINS)}`)).toBeNull();
    expect(document.querySelectorAll('[data-topbar-pins] [data-action]')).toHaveLength(MAX_PINS);
  });
});

describe('the topbar enforces pinnability, and caps what it DRAWS', () => {
  function mountWith(doc: string, stored: string[]): SettingsService {
    const model = parseAppModel(doc);
    const service = new SettingsService();
    service.setMetadataDeclarations(model.settings);
    void service.accessor({ appId: 'a' }).set('chrome.topbar.pins', JSON.stringify(stored), 'app');
    render(
      <TopbarPins
        service={service}
        appId="a"
        declarations={model.settings}
        actions={{}}
        actionRegistry={model.actions}
        invokeAction={() => undefined}
        labelStyle="both"
        settingsLoaded
      />
    );
    return service;
  }

  const DOC_MIXED = JSON.stringify({
    metadataVersion: '1.9',
    app: { id: 'a', version: '1' },
    actions: [
      {
        name: 'ok',
        label: 'Pinnable',
        target: { builtin: 'settings' },
        toolbars: { topbar: 'available' },
      },
      { name: 'nope', label: 'Not Pinnable', target: { builtin: 'settings' } },
    ],
    panels: [
      {
        id: 'panel.x',
        title: 'X',
        actions: [
          // Declares `toolbars.topbar` at PANEL scope, which the server rejects (a container above
          // the action's scope). The client must fail closed on it anyway — that is what a document
          // slipping past an older validator looks like, and it is the only way to isolate the scope
          // rule from the "declares no topbar entry" check above it.
          {
            name: 'below',
            label: 'Below',
            target: { builtin: 'settings' },
            toolbars: { topbar: 'pinned' },
          },
        ],
        view: { id: 'grid', type: 'custom' },
      },
    ],
  });

  it('skips an action that never declared `toolbars.topbar`', () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    mountWith(DOC_MIXED, ['action:global:#nope', 'action:global:#ok']);
    expect(screen.queryByText('Not Pinnable')).toBeNull();
    expect(screen.queryByText('Pinnable')).not.toBeNull(); // the valid entry after it still renders
    warn.mockRestore();
  });

  it('skips an action declared BELOW the top bar, which could never surface there', () => {
    // A stored list outlives the metadata that justified it: a republish can re-scope an action below
    // the top bar, and without this the stored entry would still render — and INVOKE — with app-only
    // context. Publish rejects a DOCUMENT-declared action pin outright; this is the stored-list half.
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    mountWith(DOC_MIXED, ['action:panel:panel.x#below']);
    expect(screen.queryByText('Below')).toBeNull();
    warn.mockRestore();
  });

  it('caps what it DRAWS, so unrenderable entries do not consume the allowance', () => {
    // Capping the raw list would let 32 stale entries hide every valid one behind them.
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    const stale = Array.from({ length: MAX_PINS }, (_, i) => `action:global:#gone${String(i)}`);
    mountWith(DOC_MIXED, [...stale, 'action:global:#ok']);
    expect(screen.queryByText('Pinnable')).not.toBeNull();
    warn.mockRestore();
  });
});

describe('a pinned setting with no compact rendition (ADR-0029 §6)', () => {
  it('is skipped BEFORE the cap, so it cannot consume a slot and draw nothing', () => {
    // Publish guarantees global scope but not compact renderability, so this is reachable from a
    // valid document. Left after the cap it burned one of the 32 slots on an empty span.
    //
    // The filler must be renderable-but-non-COMPACT, not unresolvable: unresolvable ids are dropped
    // by both the old and new code, so the cap never bites and the test passes either way. An
    // earlier version made exactly that mistake and went green against the pre-fix implementation.
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    const fillers = Array.from({ length: MAX_PINS }, (_, i) => `no.compact.${String(i)}`);
    const doc = JSON.stringify({
      metadataVersion: '1.9',
      app: { id: 'a', version: '1' },
      settings: fillers.map((id) => ({
        // `string` has no compact widget; `boolean` and `enum` do.
        id,
        title: id,
        type: 'string',
        default: '',
        scopes: ['global'],
      })),
      actions: [
        {
          name: 'ok',
          label: 'Pinnable',
          target: { builtin: 'settings' },
          toolbars: { topbar: 'available' },
        },
      ],
    });
    const model = parseAppModel(doc);
    const service = new SettingsService();
    service.setMetadataDeclarations(model.settings);
    void service
      .accessor({ appId: 'a' })
      .set('chrome.topbar.pins', JSON.stringify([...fillers, 'action:global:#ok']), 'app');
    render(
      <TopbarPins
        service={service}
        appId="a"
        declarations={model.settings}
        actions={{}}
        actionRegistry={model.actions}
        invokeAction={() => undefined}
        labelStyle="both"
        settingsLoaded
      />
    );
    // 32 non-compact settings sit ahead of the action. Filtered before the cap, they take no slots
    // and the action draws; capped before filtering, they would take all 32 and it would not.
    expect(screen.queryByText('Pinnable')).not.toBeNull();
    expect(document.querySelector('[data-pinned-setting="no.compact.0"]')).toBeNull();
    warn.mockRestore();
  });
});

describe('=<1.8: an `action:`-shaped SETTINGS id still behaves exactly as it did (ADR-0029 §6)', () => {
  const DOC_18 = JSON.stringify({
    metadataVersion: '1.8',
    app: { id: 'a', version: '1' },
    settings: [
      {
        id: 'action:mine',
        title: 'Mine',
        type: 'boolean',
        default: false,
        scopes: ['global', 'app'],
      },
    ],
    chrome: { topbar: { pins: ['action:mine'] } },
  });

  it('RENDERS as a compact setting rather than being misrouted into the action arm', () => {
    // The `action:` namespace is reserved only from 1.9. Below it an app may legally declare a
    // setting spelled this way, and branching on the PREFIX first stopped rendering a pin that
    // worked before this slice — a regression one version down from the blocker itself.
    const model = parseAppModel(DOC_18);
    const service = new SettingsService();
    service.setMetadataDeclarations(model.settings);
    render(
      <TopbarPins
        service={service}
        appId="a"
        declarations={model.settings}
        actions={{}}
        actionRegistry={model.actions}
        invokeAction={() => undefined}
        labelStyle="both"
        settingsLoaded
      />
    );
    expect(document.querySelector('[data-pinned-setting="action:mine"]')).not.toBeNull();
  });
});
