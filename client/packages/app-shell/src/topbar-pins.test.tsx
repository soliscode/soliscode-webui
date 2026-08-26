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

import { interpret } from './interpreter.js';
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
  const model = interpret(doc);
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
    const model = interpret(DOC);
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
    const many = Array.from({ length: MAX_PINS + 5 }, (_, i) => ({
      name: `a${String(i)}`,
      label: `Action ${String(i)}`,
      target: { builtin: 'settings' },
      toolbars: { topbar: 'pinned' },
    }));
    mount(
      JSON.stringify({
        metadataVersion: '1.9',
        app: { id: 'a', version: '1' },
        actions: many,
      })
    );
    // The emitted default is the framework trio (theme.color, theme.density, chrome.themes) FIRST,
    // then the pinned actions — ADR-0023's list order, preserved so an existing topbar is unchanged.
    // The cap therefore falls INSIDE the actions, three short of their start; asserting at that
    // boundary pins the cap itself rather than a total that also counts whatever else the strip
    // happens to render (the trio needs theme context this bare harness does not supply).
    const kept = MAX_PINS - 3;
    expect(screen.queryByText(`Action ${String(kept - 1)}`)).not.toBeNull();
    expect(screen.queryByText(`Action ${String(kept)}`)).toBeNull();
    expect(document.querySelectorAll('[data-topbar-pins] [data-action]')).toHaveLength(kept);
  });
});
