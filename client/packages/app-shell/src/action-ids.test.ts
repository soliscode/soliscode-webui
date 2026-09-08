import { readdirSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

// The client half of the ACTION_LOG action-id drift guard (#85). These are the framework ids passed to
// `connection.recordAction`, by call site; the server (AuditGateway.CLIENT_ACTIONS) allow-lists exactly
// these, and any other id — synthetic, or a forged server-originated one — is bucketed under
// `action.unknown`. The shared fixture is canonical: a Java test pins the server allow-list to it, and this
// test pins the client call sites to it. When you add a framework recordAction site, add its id here AND to
// the fixture. Call sites:
//   app-shell.tsx           → workspace.save, workspace.load, panel.open, panel.reload, theme.select,
//                             intent.raise, dialog.present (ADR-0022 present-as switch)
//   theme-editor.tsx        → theme.create, theme.copy, theme.save, theme.delete (via ThemeEditor onAction)
//   settings-dialog.tsx     → setting.change, setting.reset (via SettingsDialog onAction)
//   panel-links.ts          → panel.link, panel.unlink (both directions of a cut)
//   app-shell.tsx           → panel.pick-start (entering pick mode, ADR-0031 slice 5 — the START is
//                             the user's action; the resulting edge is audited as panel.link like
//                             any other, so a pick and a list pick leave the same trail)
//   app-shell.tsx           → panel.unlink (the saver replaying a cut over a retained window)
const CLIENT_RECORD_ACTION_IDS = [
  'panel.open',
  'panel.reload',
  'panel.link',
  'panel.pick-start',
  'panel.unlink',
  'intent.raise',
  'panel.moveToWindow',
  'panel.moveToWindow.adopted',
  'workspace.save',
  'workspace.load',
  'workspace.dismissWindow',
  'theme.select',
  'theme.create',
  'theme.copy',
  'theme.save',
  'theme.delete',
  'setting.change',
  'setting.reset',
  'setting.toggled',
  'setting.toggle-failed',
  'dialog.present',
];

const FIXTURE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/audit/action-ids-v1.json'
);

/**
 * Every client PACKAGE's source, minus tests — where a literal `recordAction('...')` may appear.
 *
 * `client/apps/*` is deliberately outside the scan: the apps are consumers of the framework and record
 * nothing of their own, and a framework id is by definition emitted from a package.
 */
function clientSources(): string[] {
  const packages = join(dirname(fileURLToPath(import.meta.url)), '../../..');
  const files: string[] = [];
  const walk = (dir: string): void => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const path = join(dir, entry.name);
      if (entry.isDirectory()) {
        if (entry.name !== 'node_modules' && entry.name !== 'dist' && entry.name !== 'gen') {
          walk(path);
        }
      } else if (/\.tsx?$/.test(entry.name) && !entry.name.includes('.test.')) {
        files.push(path);
      }
    }
  };
  walk(join(packages, 'packages'));
  return files;
}

describe('ACTION_LOG action-id catalog drift (#85)', () => {
  const fixture = (JSON.parse(readFileSync(FIXTURE, 'utf8')) as { clientActions: string[] })
    .clientActions;

  it('the client recordAction ids match the shared fixture the server allow-list is pinned to', () => {
    expect([...fixture].sort()).toEqual([...CLIENT_RECORD_ACTION_IDS].sort());
  });

  /**
   * The half that was missing, and the reason five ids could record as `action.unknown` in
   * production while this file and the fixture agreed with each other (#119).
   *
   * A list compared to another list is a closed loop: both can be right about each other and wrong
   * about the code. This reads the CALL SITES. It can only see literal ids — `recordAction(action,
   * …)` forwarding a variable (the settings and theme dialogs' `onAction` bridges) stays covered by
   * the list above — but a literal id is exactly the shape that gets added at a call site and
   * nowhere else, which is what happened to every one of the five.
   */
  it('every literal recordAction id in the client is in the fixture', () => {
    const found = new Map<string, string>();
    for (const file of clientSources()) {
      for (const match of readFileSync(file, 'utf8').matchAll(/recordAction\('([^']+)'/g)) {
        found.set(match[1] as string, file);
      }
    }
    expect([...found.keys()].length).toBeGreaterThan(0); // the scan itself must not silently find nothing
    const missing = [...found.entries()]
      .filter(([id]) => !fixture.includes(id))
      .map(([id, file]) => `${id} (${file})`);
    expect(missing).toEqual([]);
  });
});
