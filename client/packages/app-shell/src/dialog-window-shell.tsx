/**
 * The detached dialog window's root (ADR-0022 §8; dialogs.md §window): what a `#swpDialog=<id>`
 * boot mounts INSTEAD of the main shell — connection + auth + theme bridge + the one dialog's
 * content, full page. No LayoutHost, no window-registry publication, no identity lock, no
 * workspace participation: a dialog window is never a panel-move target, never a drop-overlay
 * host, never in the restore prompt, and never counts for the last-window prompt.
 *
 * Lifetime is explicit: the window self-closes on the session boundary (its own connection
 * observes the authenticated → expired/unauthenticated transition) and when the last non-dialog
 * window is gone (a liveness ping goes unanswered — dialog windows survive their opener, so
 * presence is probed, not assumed). The header's present-as switcher hands the dialog back
 * in-page: it broadcasts `represent` (the launcher persists the choice and re-opens locally)
 * and closes this window.
 */
import { ConfigProvider, Typography } from 'antd';
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactElement,
  type ReactNode,
} from 'react';
import {
  createConnectionSettingsStore,
  createConnectionThemeStore,
  SettingsDialog,
  SettingsService,
  ThemeEditor,
} from '@soliscode/settings';
import { ThemeEngine } from '@soliscode/theme';
import { resolveIcon } from '@soliscode/components';
import type { ConnectionClient } from '@soliscode/connection';

import { deriveAntdTheme } from './antd-theme.js';
import {
  DIALOG_PING_INTERVAL_MS,
  DIALOG_PONG_TIMEOUT_MS,
  parseDialogWindowPayload,
  pickFreshOwner,
} from './dialog-window.js';
import {
  DIALOG_PRESENTATIONS,
  KNOWN_DIALOGS,
  type AppModel,
  type DialogPresentation,
} from './interpreter.js';
import { readThemePreference, writeThemePreference } from './theme-preference-cache.js';

const DEFAULT_WORKSPACE_ID = 'default';

const SWITCHER_ICONS: Record<DialogPresentation, string> = {
  floating: 'dialog-floating',
  'drawer-right': 'dialog-drawer-right',
  'drawer-left': 'dialog-drawer-left',
  window: 'dialog-window',
};
const SWITCHER_LABELS: Record<DialogPresentation, string> = {
  floating: 'Floating dialog',
  'drawer-right': 'Right drawer',
  'drawer-left': 'Left drawer',
  window: 'Detached window',
};

export interface DialogWindowShellProps {
  model: AppModel;
  connection: ConnectionClient;
  dialogId: string;
}

export function DialogWindowShell({
  model,
  connection,
  dialogId,
}: DialogWindowShellProps): ReactElement {
  // Theme bridge — the same engine + fast-path seeding as the main shell (a detached dialog must
  // paint the user's theme, not the app default), minus the dock-side derivations.
  const [engine] = useState(() => {
    const created = new ThemeEngine({
      defaultColor: model.defaultThemes.light,
      defaultDark: model.defaultThemes.dark,
      defaultDensity: model.defaultThemes.density,
      store: createConnectionThemeStore(connection),
    });
    const cached = readThemePreference();
    if (cached.color !== undefined) {
      created.setColorTheme(cached.color);
    }
    if (cached.density !== undefined) {
      created.setDensity(cached.density);
    }
    return created;
  });
  const [, setThemeTick] = useState(0);
  useEffect(() => {
    const skipped = engine.registerThemes(model.themes);
    for (const s of skipped) {
      console.warn(`[dialog-window] skipped unresolvable app theme "${s.id}": ${s.reason}`);
    }
    engine.applyTo(document.documentElement.style);
    return engine.onChange(() => {
      setThemeTick((t) => t + 1);
    });
  }, [engine, model.themes]);

  // Settings: declarations + persisted values + cross-window live sync, so the dialog content
  // (SettingsDialog rows, the theme pickers) behaves identically to its in-page rendition.
  const [settingsService] = useState(
    () => new SettingsService({ store: createConnectionSettingsStore(connection) })
  );
  const [settingsLoaded, setSettingsLoaded] = useState(false);
  useEffect(() => {
    settingsService.setMetadataDeclarations(model.settings);
  }, [settingsService, model.settings]);
  useEffect(() => {
    let loaded = false;
    const load = (): void => {
      if (loaded) {
        return;
      }
      loaded = true;
      settingsService
        .load()
        .then(() => {
          setSettingsLoaded(true);
        })
        .catch(() => {
          loaded = false;
        });
    };
    if (connection.status().state === 'connected') {
      load();
    }
    return connection.onStatus((s) => {
      if (s.state === 'connected') {
        load();
      }
    });
  }, [settingsService, connection]);
  useEffect(() => settingsService.connectExternalSync(), [settingsService]);
  useEffect(() => {
    let loaded = false;
    const load = (): void => {
      if (loaded) {
        return;
      }
      loaded = true;
      void engine.loadUserThemes().catch(() => {
        loaded = false;
      });
    };
    if (connection.status().state === 'connected') {
      load();
    }
    return connection.onStatus((s) => {
      if (s.state === 'connected') {
        load();
      }
    });
  }, [engine, connection]);
  const chromeAccessor = useMemo(
    () => settingsService.accessor({ appId: model.app.id }),
    [settingsService, model.app.id]
  );
  // The persisted theme selection applies here exactly as in the main shell (#89) — a theme
  // switch made in EITHER window reaches the other through the settings sync.
  useEffect(() => {
    if (!settingsLoaded) {
      return;
    }
    const apply = (): void => {
      const color = chromeAccessor.get<string | undefined>('theme.color');
      const density = chromeAccessor.get<string | undefined>('theme.density');
      if (color !== undefined) {
        engine.setColorTheme(color);
        writeThemePreference('color', color);
      }
      if (density !== undefined) {
        engine.setDensity(density);
        writeThemePreference('density', density);
      }
    };
    apply();
    const offs = [
      chromeAccessor.watch('theme.color', apply),
      chromeAccessor.watch('theme.density', apply),
    ];
    return () => {
      for (const off of offs) {
        off();
      }
    };
  }, [engine, chromeAccessor, settingsLoaded]);

  const scope = `${model.app.id}:${DEFAULT_WORKSPACE_ID}`;

  // Session boundary self-close: only the authenticated → expired/unauthenticated TRANSITION
  // closes (the boot passes through unauthenticated/authenticating on its way up).
  const wasAuthenticatedRef = useRef(false);
  useEffect(() => {
    if (connection.authState() === 'authenticated') {
      wasAuthenticatedRef.current = true;
    }
    return connection.onAuth((a) => {
      if (a.state === 'authenticated') {
        wasAuthenticatedRef.current = true;
      } else if (
        wasAuthenticatedRef.current &&
        (a.state === 'expired' || a.state === 'unauthenticated')
      ) {
        window.close();
      }
    });
  }, [connection]);

  // Liveness: ping; any main shell pongs; a drought means the last non-dialog window is gone.
  // Also: honour the focus assist, and self-identify pings are ignored by main shells only —
  // a fellow dialog window's ping must NOT count as a pong here. OWNERSHIP (who tracks this
  // dialog → the represent-handoff target) is a freshness map, not a single id: a pong whose
  // `owns` lists this dialog and a focus assist (a reuse drive from ANY main shell) both stamp
  // their sender, and represent() targets only a FRESH owner — a stale one likely closed, and
  // sendToWindow to a dead id is a silent drop that would swallow the handoff.
  const ownersRef = useRef(new Map<string, number>());
  useEffect(() => {
    let lastPong = Date.now();
    const off = connection.onWindowMessage((fromWindowId, payload) => {
      const msg = parseDialogWindowPayload(payload);
      if (msg === null || msg.scope !== scope) {
        return;
      }
      if (msg.swpDialog === 'pong') {
        lastPong = Date.now();
        if (msg.owns.includes(dialogId)) {
          ownersRef.current.set(fromWindowId, Date.now());
        }
      } else if (msg.swpDialog === 'focus' && msg.id === dialogId) {
        ownersRef.current.set(fromWindowId, Date.now()); // a reuse drive: the sender tracks us
        window.focus();
      }
    });
    connection.broadcastToWindows({ swpDialog: 'ping', scope, id: dialogId });
    const pinger = setInterval(() => {
      connection.broadcastToWindows({ swpDialog: 'ping', scope, id: dialogId });
      if (Date.now() - lastPong > DIALOG_PONG_TIMEOUT_MS) {
        window.close();
      }
    }, DIALOG_PING_INTERVAL_MS);
    return () => {
      off();
      clearInterval(pinger);
    };
  }, [connection, scope, dialogId]);

  const known = KNOWN_DIALOGS[dialogId];
  const title = known?.title ?? dialogId;
  useEffect(() => {
    document.title = `${title} — ${model.app.title}`;
  }, [title, model.app.title]);

  // The effective allowed set for the switcher, from the emitted declaration (single source of
  // truth — metadata narrowing + host-gating already applied by the interpreter).
  const options = useMemo<DialogPresentation[]>(() => {
    const decl = model.settings.find((d) => d.id === `${dialogId}.presentation`);
    return (decl?.values ?? ['floating']) as DialogPresentation[];
  }, [model.settings, dialogId]);

  // One handoff only: represent() is reached from the header switcher AND from the presentation
  // watch below (which its own local set re-fires) — the guard stops the re-entry.
  const handedOffRef = useRef(false);
  const represent = useCallback(
    (next: DialogPresentation): void => {
      if (handedOffRef.current) {
        return;
      }
      handedOffRef.current = true;
      // The local write is best-effort ONLY: it is debounced (500 ms) and this window closes
      // now, so the flush can be lost with the popup. The handoff to the launcher — the
      // authoritative adopter, which persists the choice itself and re-opens in-page — is what
      // makes the switch durable. TARGETED when the launcher is known (a broadcast would open
      // one in-page copy per window that ever reused this popup); broadcast only as the
      // no-launcher fallback, where has() gating limits the adopters to windows actually
      // tracking this dialog.
      void chromeAccessor.set(`${dialogId}.presentation`, next, 'app');
      const payload = { swpDialog: 'represent', scope, id: dialogId, presentation: next };
      const target = pickFreshOwner(ownersRef.current, Date.now());
      if (target !== null) {
        connection.sendToWindow(target, payload);
      } else {
        connection.broadcastToWindows(payload);
      }
      window.close();
    },
    [chromeAccessor, connection, scope, dialogId]
  );

  // This dialog's OWN Settings content shows its presentation row (the emitted declaration is a
  // normal visible setting) — a change away from `window` made THERE must run the SAME handoff
  // as the header switcher: the row's commit is only an optimistic local write (debounced
  // persistence a bare window.close() would race and lose), so the launcher must be told to
  // persist + re-present. An external already-committed write syncing in takes the same path;
  // the duplicate represent a launcher may then see is dropped by its has() gate.
  useEffect(() => {
    return chromeAccessor.watch(`${dialogId}.presentation`, () => {
      const next = chromeAccessor.get<DialogPresentation | undefined>(`${dialogId}.presentation`);
      if (next !== undefined && next !== 'window') {
        represent(next);
      }
    });
  }, [chromeAccessor, dialogId, represent]);

  let body: ReactNode;
  if (dialogId === 'dialog.sc-themes') {
    body = (
      <ThemeEditor
        engine={engine}
        onAction={(action, detail) => {
          connection.recordAction(action, { detail });
          if (settingsLoaded && (action === 'theme.save' || action === 'theme.delete')) {
            void chromeAccessor.set('theme.color', engine.current().color, 'global');
          }
        }}
      />
    );
  } else if (dialogId === 'dialog.sc-settings') {
    body = (
      <SettingsDialog
        service={settingsService}
        appId={model.app.id}
        onAction={(action, detail) => {
          connection.recordAction(action, { detail });
        }}
      />
    );
  } else {
    // Unknown id, or a dialog whose ceiling excludes `window` (the catalog): nothing to host.
    body = (
      <Typography.Text type="secondary">
        This dialog cannot be shown in a detached window.
      </Typography.Text>
    );
  }

  const antdTheme = deriveAntdTheme(engine.tokens(), engine.mode());
  return (
    <ConfigProvider theme={antdTheme}>
      <div
        className="sc-dialog-window"
        data-dialog-window={dialogId}
        style={{
          display: 'flex',
          flexDirection: 'column',
          height: '100vh',
          background: 'var(--sc-color-bg)',
          color: 'var(--sc-color-text)',
          font: '13px/1.5 system-ui, sans-serif',
        }}
      >
        <div
          className="sc-dialog-window-header"
          style={{
            display: 'flex',
            alignItems: 'center',
            gap: 8,
            padding: '8px 12px',
            borderBottom: '1px solid var(--sc-color-border)',
          }}
        >
          <span style={{ flex: 1, fontWeight: 600 }}>{title}</span>
          {options.length > 1 && (
            <span className="sc-dialog-present-as">
              {DIALOG_PRESENTATIONS.filter((option) => options.includes(option)).map((option) => (
                <button
                  key={option}
                  type="button"
                  data-present-as={option}
                  aria-label={SWITCHER_LABELS[option]}
                  aria-pressed={option === 'window'}
                  title={SWITCHER_LABELS[option]}
                  onClick={() => {
                    if (option !== 'window') {
                      represent(option);
                    }
                  }}
                  style={{
                    border: 'none',
                    background: 'none',
                    cursor: 'pointer',
                    color: 'inherit',
                    opacity: option === 'window' ? 1 : 0.45,
                    padding: '0 3px',
                  }}
                >
                  {resolveIcon(SWITCHER_ICONS[option])}
                </button>
              ))}
            </span>
          )}
        </div>
        <div style={{ flex: 1, overflow: 'auto', padding: 16 }}>{body}</div>
      </div>
    </ConfigProvider>
  );
}
