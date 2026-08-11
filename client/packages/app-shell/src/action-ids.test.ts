import { readFileSync } from 'node:fs';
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
//   link-membership.ts      → panel.link, panel.unlink
const CLIENT_RECORD_ACTION_IDS = [
  'panel.open',
  'panel.reload',
  'panel.link',
  'panel.unlink',
  'intent.raise',
  'workspace.save',
  'workspace.load',
  'theme.select',
  'theme.create',
  'theme.copy',
  'theme.save',
  'theme.delete',
  'setting.change',
  'setting.reset',
  'dialog.present',
];

const FIXTURE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/audit/action-ids-v1.json'
);

describe('ACTION_LOG action-id catalog drift (#85)', () => {
  it('the client recordAction ids match the shared fixture the server allow-list is pinned to', () => {
    const fixture = (JSON.parse(readFileSync(FIXTURE, 'utf8')) as { clientActions: string[] })
      .clientActions;
    expect([...fixture].sort()).toEqual([...CLIENT_RECORD_ACTION_IDS].sort());
  });
});
