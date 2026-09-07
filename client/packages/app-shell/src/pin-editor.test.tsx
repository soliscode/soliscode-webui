/**
 * The pin editor (ADR-0029 §6). These are BEHAVIOURAL: they assert what the stored list becomes, not
 * that a handler was called — the failure this slice is guarding against is a control that moves and
 * writes nothing, which a spy-based test cannot see.
 */
import { SettingsService } from '@soliscode/settings';
import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import { parseAppModel } from './interpreter.js';
import { PinEditor } from './pin-editor.js';
import { pinsSettingId } from './pin-policy.js';

const DOC = JSON.stringify({
  metadataVersion: '1.9',
  app: { id: 'a', version: '1' },
  panels: [
    {
      id: 'panel.x',
      title: 'X',
      actions: [
        {
          name: 'alpha',
          label: 'Alpha',
          target: { builtin: 'settings' },
          toolbars: { 'panel-header': 'pinned' },
        },
        {
          name: 'beta',
          label: 'Beta',
          target: { builtin: 'settings' },
          toolbars: { 'panel-header': 'pinned' },
        },
        {
          name: 'gamma',
          label: 'Gamma',
          target: { builtin: 'settings' },
          toolbars: { 'panel-header': 'available' },
        },
      ],
      view: { id: 'grid', type: 'custom' },
    },
  ],
});

function mount(): { service: SettingsService; stored: () => string[] } {
  const model = parseAppModel(DOC);
  const service = new SettingsService();
  service.setMetadataDeclarations(model.settings);
  render(
    <PinEditor
      service={service}
      actions={model.actions}
      appId="a"
      scope="app"
      // A realistic stub: only DECLARED settings are pinnable. `() => true` claimed every id
      // was a settings declaration, including the `action:` ones, which the settings-first ordering
      // in `pinnableIn` then correctly pruned from a non-topbar list.
      settingPinnable={(id) => model.settings.some((d) => d.id === id)}
    />
  );
  const stored = (): string[] => {
    const raw = service
      .accessor({ appId: 'a' })
      .get<string | undefined>(pinsSettingId('panel-header'));
    return typeof raw === 'string' ? (JSON.parse(raw) as string[]) : [];
  };
  return { service, stored };
}

const click = async (label: string): Promise<void> => {
  await act(async () => {
    fireEvent.click(screen.getByLabelText(label));
    await Promise.resolve();
  });
};

describe('PinEditor', () => {
  it('lists the container default, in order, resolving each entry to its LABEL', () => {
    mount();
    const list = document.querySelector('[data-pin-list="panel-header"]');
    expect(list?.textContent).toContain('Alpha');
    expect(list?.textContent).toContain('Beta');
    // `available` is pinnable, not pinned — it belongs under Available, never in the list.
    expect(list?.textContent).not.toContain('Gamma');
    const offered = document.querySelector('[data-pin-offered="panel-header"]')?.textContent;
    expect(offered).toContain('Gamma');
    // And the already-pinned ones are NOT offered: the offer button toggles, so listing a pinned
    // action there would give the user a "+ Alpha" control that unpins Alpha.
    expect(offered).not.toContain('Alpha');
    expect(offered).not.toContain('Beta');
  });

  it('reorders with the keyboard-operable controls, and PERSISTS the new order', async () => {
    const { stored } = mount();
    await click('Move Beta up');
    // The framework's own pinned control (ADR-0031's "Link to…") is part of every panel-header
    // default, so it rides along at the end of every one of these lists.
    expect(stored()).toEqual([
      'action:panel:panel.x#beta',
      'action:panel:panel.x#alpha',
      'action:global:#chrome.link-panel',
    ]);
  });

  it('unpins an entry, leaving the order of the rest intact', async () => {
    const { stored } = mount();
    await click('Unpin Alpha');
    expect(stored()).toEqual(['action:panel:panel.x#beta', 'action:global:#chrome.link-panel']);
  });

  it('pins an offered `available` action by appending it', async () => {
    const { stored } = mount();
    await act(async () => {
      fireEvent.click(screen.getByText('+ Gamma'));
      await Promise.resolve();
    });
    expect(stored()).toEqual([
      'action:panel:panel.x#alpha',
      'action:panel:panel.x#beta',
      'action:global:#chrome.link-panel',
      'action:panel:panel.x#gamma',
    ]);
  });

  it('reset is disabled until this scope holds an override, then clears it', async () => {
    const { service, stored } = mount();
    const overridden = (): boolean =>
      service.hasOverride(pinsSettingId('panel-header'), 'app', { appId: 'a' });
    // Scoped to THIS container: the App tab renders one editor per container editable at that scope,
    // so an unscoped query would find three Reset buttons and silently assert about the wrong one.
    const section = (): HTMLElement =>
      document.querySelector('[data-pin-container="panel-header"]') as HTMLElement;
    const resetButton = (): HTMLElement => within(section()).getByLabelText('Reset to inherited');
    expect((resetButton() as HTMLButtonElement).disabled).toBe(true);
    expect(overridden()).toBe(false);
    await click('Unpin Alpha');
    expect(stored()).toEqual(['action:panel:panel.x#beta', 'action:global:#chrome.link-panel']);
    expect(overridden()).toBe(true);
    await act(async () => {
      fireEvent.click(resetButton());
      await Promise.resolve();
    });
    // The OVERRIDE is gone — not overwritten with `[]`, which would be an override meaning
    // "deliberately bare" and would survive every future republish of the app's defaults.
    expect(overridden()).toBe(false);
    // And the effective list is the emitted default again, which is what the user sees.
    expect(stored()).toEqual([
      'action:panel:panel.x#alpha',
      'action:panel:panel.x#beta',
      'action:global:#chrome.link-panel',
    ]);
    expect(document.querySelector('[data-pin-list="panel-header"]')?.textContent).toContain(
      'Alpha'
    );
  });

  it('the two action-only lists are not offered on the GLOBAL tab', () => {
    const model = parseAppModel(DOC);
    const service = new SettingsService();
    service.setMetadataDeclarations(model.settings);
    render(
      <PinEditor
        service={service}
        actions={model.actions}
        appId="a"
        scope="global"
        // A realistic stub: only DECLARED settings are pinnable. `() => true` claimed every id
        // was a settings declaration, including the `action:` ones, which the settings-first ordering
        // in `pinnableIn` then correctly pruned from a non-topbar list.
        settingPinnable={(id) => model.settings.some((d) => d.id === id)}
      />
    );
    // `panel-header` and `view-toolbar` are app-scope only: a global list is shared by every app and
    // these hold nothing app-invariant, so offering the tab would invite corrupting another app.
    expect(document.querySelector('[data-pin-container="panel-header"]')).toBeNull();
    expect(document.querySelector('[data-pin-container="view-toolbar"]')).toBeNull();
  });
});

describe("the write-time prune uses the SHELL's pinnable rule for bare settings ids", () => {
  const DOC_TOPBAR = JSON.stringify({
    metadataVersion: '1.9',
    app: { id: 'a', version: '1' },
    settings: [
      { id: 'app.only', title: 'App only', type: 'boolean', default: false, scopes: ['app'] },
    ],
    actions: [
      {
        name: 'save',
        label: 'Save',
        target: { builtin: 'settings' },
        toolbars: { topbar: 'pinned' },
      },
      {
        name: 'other',
        label: 'Other',
        target: { builtin: 'settings' },
        toolbars: { topbar: 'available' },
      },
    ],
  });

  it('prunes a declared-but-not-pinnable settings id on the next write', async () => {
    // `app.only` IS a declared setting, so "is it declared" keeps it forever. The topbar strip skips
    // it (it reads/writes the GLOBAL value, which an app-only setting cannot honor), so a write that
    // preserves it stores an entry nothing will ever render — the weaker rule silently accumulates
    // exactly the entries the surface throws away.
    const model = parseAppModel(DOC_TOPBAR);
    const service = new SettingsService();
    service.setMetadataDeclarations(model.settings);
    await service
      .accessor({ appId: 'a' })
      .set('chrome.topbar.pins', JSON.stringify(['app.only', 'action:global:#save']), 'app');
    render(
      <PinEditor
        service={service}
        actions={model.actions}
        appId="a"
        scope="app"
        // The shell's real rule: a pinnable setting is non-hidden, compact-renderable and global-scoped.
        settingPinnable={(id) => {
          const decl = model.settings.find((d) => d.id === id);
          return decl !== undefined && decl.ui?.hidden !== true && decl.scopes.includes('global');
        }}
      />
    );
    const topbar = document.querySelector('[data-pin-container="topbar"]') as HTMLElement;
    await act(async () => {
      fireEvent.click(within(topbar).getByLabelText('Unpin Save'));
      await Promise.resolve();
    });
    const raw = service.accessor({ appId: 'a' }).get<string | undefined>(pinsSettingId('topbar'));
    expect(JSON.parse(raw as string)).toEqual([]);
  });
});

describe('the pin editor follows the settings rows (#160)', () => {
  /** Scoped to ONE container: the tab renders an editor per container, so an unscoped query lies. */
  const section = (): HTMLElement =>
    document.querySelector('[data-pin-container="panel-header"]') as HTMLElement;

  it('Reset and Unpin are icon-only, and keep their accessible names', () => {
    // The same three rules the settings rows got. The editor sits INSIDE the settings dialog, so
    // leaving it with text buttons and a source badge would have put two idioms side by side in one
    // dialog — which is what a screenshot of the merged change showed.
    mount();
    const reset = within(section()).getByLabelText('Reset to inherited');
    expect(reset.textContent).toBe('');
    expect(reset.querySelector('svg')).not.toBeNull();

    const unpin = within(section()).getByLabelText('Unpin Alpha');
    expect(unpin.textContent).toBe('');
    expect(unpin.querySelector('svg')).not.toBeNull();
  });

  it('shows no source badge', () => {
    mount();
    expect(within(section()).queryByText('default')).toBeNull();
    expect(within(section()).queryByText(/^set at /)).toBeNull();
  });

  it('keeps the reorder arrows, which are glyphs already', () => {
    // Not swept up in "use an icon rather than text": ↑ and ↓ are single characters that read as
    // direction, and they carry per-entry accessible names. Replacing them would be churn.
    mount();
    expect(within(section()).getByLabelText('Move Alpha down').textContent).toBe('↓');
  });
});
