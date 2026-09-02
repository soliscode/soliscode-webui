/**
 * Dialog framework host (ADR-0022; dialogs.md): one mechanism for the framework's dialogs —
 * presentation resolution through the settings cascade, the "present as" switcher, and
 * state-preserving re-presentation. Hosts `floating` (AntD Modal), the two drawers (AntD Drawer,
 * full height, non-modal working surfaces), and — through the shell-supplied {@link
 * DialogWindowOpener} seam — the detached `window` presentation (a dialog-only boot mode; the
 * host renders NO in-page surface for it, it drives the opener and falls back in-page when the
 * popup is blocked).
 *
 * Content stays presentation-agnostic and mounts lazily on open. The body renders through a
 * PERSISTENT portal target that is physically appended into whichever surface is active, so
 * switching floating ↔ drawer reparents the DOM node and preserves the React subtree's state; a
 * CLOSE unmounts the content (ThemeEditor's unmount-reverts-preview semantics depend on that).
 */
import { Drawer, Modal, Tooltip } from 'antd';
import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactElement,
  type ReactNode,
} from 'react';
import { createPortal } from 'react-dom';
import { resolveIcon, type BuiltinIcon } from '@soliscode/components';
import type { SettingsAccessor } from '@soliscode/settings';

import { windowFallback } from './dialog-window.js';
import { dialogTitle, KNOWN_DIALOGS, type DialogPresentation } from './interpreter.js';

interface DialogContentHost {
  presentation: DialogPresentation;
  close: () => void;
  /** The app-scoped settings accessor (dialogs.md contract), for content that reads settings. */
  settings: SettingsAccessor;
}

export interface DialogService {
  open(id: string): void;
  close(id: string): void;
  isOpen(id: string): boolean;
}

/**
 * The shell's detached-window wiring (dialogs.md §window): `open` targets the stable window name
 * (creating or reusing/raising the one detached instance) and reports a popup block; `close`
 * closes the detached instance if this window launched it. The host stays window.open-free so
 * it unit-tests without a real popup.
 */
export interface DialogWindowOpener {
  open(id: string): 'opened' | 'blocked';
  close(id: string): void;
}

const DialogServiceContext = createContext<DialogService | null>(null);

/** The dialog service for shell chrome; exported when slice 3's descendants consume it. */
// eslint-disable-next-line @typescript-eslint/no-unused-vars
function useDialogService(): DialogService {
  const service = useContext(DialogServiceContext);
  if (service === null) {
    throw new Error('useDialogService requires a <DialogHost> ancestor');
  }
  return service;
}

export interface DialogHostProps {
  /** The app-scoped settings accessor; presentation choices read/write `<id>.presentation`. */
  accessor: SettingsAccessor;
  /** Per dialog id: the emitted declaration's `values` + effective `default` (dialogs.md). */
  presentationOptions: Record<
    string,
    { options: DialogPresentation[]; default: DialogPresentation }
  >;
  /** Content per known dialog id; an id without content is not openable (dev-mode warning). */
  content: Record<string, (host: DialogContentHost) => ReactNode>;
  /** Audit hook for a present-as switch (the shell maps it to ACTION_LOG). */
  onPresentAs?: (id: string, presentation: DialogPresentation) => void;
  /** The shell's detached-window wiring; without it `window` degrades to the in-page fallback. */
  windowOpener?: DialogWindowOpener;
  /** Popup-block surface (dialogs.md): the shell raises a client notification. */
  onWindowBlocked?: (id: string, fallback: DialogPresentation) => void;
  /**
   * Receives the service on mount — for handlers defined in the component that RENDERS the host
   * (which cannot useDialogService on itself); descendants use the hook.
   */
  serviceRef?: { current: DialogService | null };
  children: ReactNode;
}

const SWITCHER_ICONS: Record<DialogPresentation, BuiltinIcon> = {
  floating: 'dialog-floating',
  'drawer-right': 'dialog-drawer-right',
  'drawer-left': 'dialog-drawer-left',
  window: 'dialog-window', // slice 4; never offered while unhosted
};

const SWITCHER_LABELS: Record<DialogPresentation, string> = {
  floating: 'Floating dialog',
  'drawer-right': 'Right drawer',
  'drawer-left': 'Left drawer',
  window: 'Detached window',
};

/**
 * The surface "slot" a presentation occupies: one floating at a time; one drawer per side.
 * Detached windows are separate OS windows — no in-page surface contention — so each dialog id
 * gets its own slot and window-presented dialogs never displace anything.
 */
function slotOf(presentation: DialogPresentation, id: string): string {
  return presentation === 'window' ? `window:${id}` : presentation;
}

export function DialogHost({
  accessor,
  presentationOptions,
  content,
  onPresentAs,
  windowOpener,
  onWindowBlocked,
  serviceRef,
  children,
}: DialogHostProps): ReactElement {
  const [openIds, setOpenIds] = useState<readonly string[]>([]);
  // A repeat open() must re-focus the surface even though openIds is unchanged (dialogs.md:
  // "mounts/focuses"); the nonce reaches the surface as a prop its focus effect keys on.
  const [focusNonces, setFocusNonces] = useState<Record<string, number>>({});
  // The control that opened each dialog, so close restores focus to it (dialogs.md; unmount-on-
  // close skips rc-dialog's own restore path, which only runs on an open→closed transition).
  const openersRef = useRef(new Map<string, HTMLElement | null>());
  // A change of a dialog's presentation setting must re-render the host (it reads imperatively via
  // presentationOf, so it subscribes to every known dialog's setting; StrictMode-safe cleanup).
  // The watch also owns the EXTERNAL-write window path — see driveExternalWindowRef below.
  const [, bump] = useState(0);
  // The latest external-write handler behind a ref: the watch subscription is keyed on the
  // accessor alone and must not re-subscribe as openIds/overrides churn.
  const driveExternalWindowRef = useRef<(id: string) => void>(() => undefined);
  useEffect(() => {
    const offs = Object.keys(KNOWN_DIALOGS).map((id) =>
      accessor.watch(`${id}.presentation`, () => {
        driveExternalWindowRef.current(id);
        bump((n) => n + 1);
      })
    );
    return () => {
      for (const off of offs) {
        off();
      }
    };
  }, [accessor]);

  // Popup-block fallback (dialogs.md): a blocked `window` open presents in-page TRANSIENTLY —
  // the user's stored choice is untouched (the block is environmental, not a preference), so the
  // next open tries the window again. Cleared on close and on an explicit present-as switch.
  const [blockedOverrides, setBlockedOverrides] = useState<Record<string, DialogPresentation>>({});
  const presentationOf = useCallback(
    (id: string): DialogPresentation => {
      const override = blockedOverrides[id];
      if (override !== undefined) {
        return override;
      }
      const declared = presentationOptions[id];
      const options = declared?.options ?? ['floating'];
      const chosen = accessor.get<DialogPresentation | undefined>(`${id}.presentation`);
      if (chosen !== undefined && options.includes(chosen)) {
        return chosen;
      }
      // Fallback = the EFFECTIVE default (dialogs.md resolution), not first-in-order: reached only
      // before declarations register (the real accessor otherwise returns the emitted default).
      const dflt = declared?.default;
      return dflt !== undefined && options.includes(dflt) ? dflt : (options[0] ?? 'floating');
    },
    [accessor, presentationOptions, blockedOverrides]
  );

  // Focus restore happens POST-COMMIT: a synchronous opener.focus() while the Modal is still
  // mounted is bounced straight back by rc-dialog's focus lock (its global focusin listener
  // re-focuses the panel), after which unmount drops focus to <body>. The effect below runs after
  // the surface (and its lock) are gone. Displacement does NOT queue a restore — it is not a
  // user-initiated close, and stealing focus from the surviving dialog would be worse.
  const pendingRestoreRef = useRef<HTMLElement | null>(null);
  useEffect(() => {
    const el = pendingRestoreRef.current;
    pendingRestoreRef.current = null;
    el?.focus();
  }, [openIds]);

  // An EXTERNAL presentation write (a Settings row, another window's settings sync) can flip an
  // OPEN dialog to `window` without passing through open()/the switcher — without this, the
  // render filter would silently hide the dialog and no detached window would ever exist. Any
  // external write first clears a stale popup-block override (the fallback must not shadow the
  // new choice); a write RESOLVING to `window` for an open dialog drives the opener: a LOCAL
  // settings click still carries the user's gesture (the optimistic write fires watches
  // synchronously inside the click), while a cross-window sync arrives gestureless and takes
  // the ordinary popup-block fallback + toast.
  const driveExternalWindow = (id: string): void => {
    setBlockedOverrides((current) => {
      if (!(id in current)) {
        return current;
      }
      return Object.fromEntries(Object.entries(current).filter(([key]) => key !== id));
    });
    if (!openIds.includes(id)) {
      return;
    }
    const declared = presentationOptions[id];
    const options = declared?.options ?? ['floating'];
    const chosen = accessor.get<DialogPresentation | undefined>(`${id}.presentation`);
    if (chosen !== 'window' || !options.includes('window')) {
      return;
    }
    const result = windowOpener?.open(id) ?? 'blocked';
    if (result === 'blocked') {
      const fallback = windowFallback(options);
      setBlockedOverrides((current) => ({ ...current, [id]: fallback }));
      onWindowBlocked?.(id, fallback);
    }
  };
  // Ref write happens post-commit (not during render — react-compiler rule); a synchronous watch
  // fired from a settings click therefore runs the handler from the LAST commit, whose captured
  // openIds are exactly the ids open at event time.
  useEffect(() => {
    driveExternalWindowRef.current = driveExternalWindow;
  });

  const closeInternal = useCallback(
    (id: string, restoreFocus: boolean) => {
      setOpenIds((current) => current.filter((other) => other !== id));
      setBlockedOverrides((current) => {
        if (!(id in current)) {
          return current;
        }
        return Object.fromEntries(Object.entries(current).filter(([key]) => key !== id));
      });
      windowOpener?.close(id); // no-op unless this window launched a detached instance
      const opener = openersRef.current.get(id);
      openersRef.current.delete(id);
      if (restoreFocus && opener) {
        pendingRestoreRef.current = opener;
      }
    },
    [windowOpener]
  );

  const service = useMemo<DialogService>(
    () => ({
      open(id) {
        if (!(id in content)) {
          // Distinguish a known-but-not-yet-hosted dialog from a genuine unknown (metadata typos
          // surface at publish validation, not here).
          console.warn(
            id in KNOWN_DIALOGS
              ? `[dialogs] open("${id}"): known dialog with no host yet`
              : `[dialogs] open("${id}"): no such dialog`
          );
          return;
        }
        // Capture the opener OUTSIDE the updater (updaters must stay pure; StrictMode runs them
        // twice) and only for a genuinely-new open.
        if (!openIds.includes(id)) {
          openersRef.current.set(
            id,
            document.activeElement instanceof HTMLElement ? document.activeElement : null
          );
        }
        // The `window` presentation drives the opener HERE, synchronously — open() runs inside
        // the user's gesture (dialogs.md §window), and a window.open deferred to an effect is
        // popup-blocked by the browser. Every open() re-drives it: named-target reuse makes the
        // repeat call the focus path. A block presents in-page TRANSIENTLY (the stored choice is
        // untouched — the block is environmental) under the canonical-order fallback.
        let effective = presentationOf(id);
        if (effective === 'window') {
          const result = windowOpener?.open(id) ?? 'blocked';
          if (result === 'blocked') {
            const options = presentationOptions[id]?.options ?? ['floating'];
            const fallback = windowFallback(options);
            setBlockedOverrides((current) => ({ ...current, [id]: fallback }));
            onWindowBlocked?.(id, fallback);
            effective = fallback;
          }
        }
        // Slot exclusivity (dialogs.md): one floating at a time, one drawer per side — opening
        // into an occupied slot closes the incumbent; opposite-side drawers coexist. open() on an
        // ALREADY-OPEN id REACTIVATES it — reordered to most-recent so it wins its slot — which
        // also heals an externally-displaced id (a settings-surface presentation write can hide a
        // dialog behind the render filter; without reactivation, open() would silently no-op on
        // its stale entry and the dialog could not be revived until the winner closed).
        const slot = slotOf(effective, id);
        const incumbents = openIds.filter(
          (other) => other !== id && slotOf(presentationOf(other), other) === slot
        );
        for (const other of incumbents) {
          openersRef.current.delete(other); // displacement is not a user close: no focus restore
        }
        setOpenIds((current) => [
          ...current.filter((other) => other !== id && !incumbents.includes(other)),
          id,
        ]);
        setFocusNonces((n) => ({ ...n, [id]: (n[id] ?? 0) + 1 }));
      },
      close(id) {
        closeInternal(id, true);
      },
      isOpen(id) {
        return openIds.includes(id);
      },
    }),
    [
      content,
      openIds,
      presentationOf,
      closeInternal,
      windowOpener,
      presentationOptions,
      onWindowBlocked,
    ]
  );

  useEffect(() => {
    if (serviceRef) {
      serviceRef.current = service;
    }
  }, [service, serviceRef]);

  // Slot exclusivity must hold at RENDER, not just at open(): a present-as SWITCH of an open dialog
  // can land it in an occupied slot (e.g. a drawer switching to floating while another floating is
  // up). Last-wins per slot BY ACTIVATION ORDER — onPresentAs moves the switched dialog to the end
  // of openIds, so the dialog the user just re-presented always wins and the incumbent is displaced
  // (closed WITHOUT a focus restore — see closeInternal). Computed inline, NOT memoized:
  // presentationOf reads live accessor state the `bump` re-render carries, which a dependency
  // array cannot capture.
  // The user-driven displacement path (the switcher) prunes eagerly in onPresentAs below; this
  // render-time filter is defense-in-depth for EXTERNAL presentation changes (a settings-surface
  // write or METADATA_UPDATE narrowing landing via the bump) — the losing surface unmounts
  // immediately, and its stale openIds entry reconciles on the next open/close of that id.
  const bySlot = new Map<string, string>();
  for (const id of openIds) {
    bySlot.set(slotOf(presentationOf(id), id), id);
  }
  const keptIds = new Set(bySlot.values());
  const visible = openIds.filter((id) => keptIds.has(id));

  return (
    <DialogServiceContext.Provider value={service}>
      {children}
      {visible.map((id) =>
        // A window-presented dialog has NO in-page surface: its content lives in the detached
        // window's own root, and open()/the switcher already drove the opener synchronously.
        presentationOf(id) === 'window' ? null : (
          <DialogSurface
            key={id}
            id={id}
            presentation={presentationOf(id)}
            options={presentationOptions[id]?.options ?? ['floating']}
            focusNonce={focusNonces[id] ?? 0}
            content={content[id]}
            settings={accessor}
            onClose={() => {
              service.close(id);
            }}
            onPresentAs={(next) => {
              // Switching TO the window presentation drives the opener in THIS event handler (the
              // user's gesture — an effect-deferred window.open is popup-blocked). The choice is
              // persisted either way; a block presents the canonical fallback transiently.
              let windowBlocked = false;
              if (next === 'window') {
                const result = windowOpener?.open(id) ?? 'blocked';
                if (result === 'blocked') {
                  windowBlocked = true;
                  const options = presentationOptions[id]?.options ?? ['floating'];
                  const fallback = windowFallback(options);
                  setBlockedOverrides((current) => ({ ...current, [id]: fallback }));
                  onWindowBlocked?.(id, fallback);
                }
              }
              // Displace the incumbent of the TARGET slot (never the dialog being re-presented) and
              // move the switched dialog to the most-recent position — computed here in the event
              // handler, not an effect (keyed reconciliation keeps the surface/hostEl state across
              // the reorder). Displacement is not a user close: openers are dropped, no focus steal.
              const incumbents = openIds.filter(
                (other) => other !== id && slotOf(presentationOf(other), other) === slotOf(next, id)
              );
              for (const other of incumbents) {
                openersRef.current.delete(other);
              }
              if (!windowBlocked) {
                // An explicit in-page choice — or a SUCCESSFUL window retry (the user allowed
                // popups) — supersedes any lingering popup-block fallback.
                setBlockedOverrides((current) => {
                  if (!(id in current)) {
                    return current;
                  }
                  return Object.fromEntries(Object.entries(current).filter(([key]) => key !== id));
                });
              }
              void accessor.set(`${id}.presentation`, next, 'app');
              setOpenIds((current) => [
                ...current.filter((other) => other !== id && !incumbents.includes(other)),
                id,
              ]);
              // The nonce bump re-anchors focus in the re-presented surface (the old surface's
              // switcher button is about to unmount).
              setFocusNonces((n) => ({ ...n, [id]: (n[id] ?? 0) + 1 }));
              onPresentAs?.(id, next);
            }}
          />
        )
      )}
    </DialogServiceContext.Provider>
  );
}

// Instant surface swap for reduced-motion users (dialogs.md): AntD's motion classes are css
// animations/transitions; neutralizing them under the media query is robust across Modal + Drawer.
// Injected ONCE into document.head behind an id guard (the dock-theme idiom), not per surface.
const REDUCED_MOTION_STYLE_ID = 'sc-dialog-reduced-motion';
function ensureReducedMotionStyle(): void {
  if (document.getElementById(REDUCED_MOTION_STYLE_ID)) {
    return;
  }
  const style = document.createElement('style');
  style.id = REDUCED_MOTION_STYLE_ID;
  style.textContent = `@media (prefers-reduced-motion: reduce) {
  .ant-modal, .ant-modal-mask, .ant-drawer-content-wrapper, .ant-drawer-mask {
    transition: none !important; animation: none !important;
  }
}`;
  document.head.appendChild(style);
}

function DialogSurface({
  id,
  presentation,
  options,
  focusNonce,
  content,
  settings,
  onClose,
  onPresentAs,
}: {
  id: string;
  presentation: DialogPresentation;
  options: DialogPresentation[];
  focusNonce: number;
  content: ((host: DialogContentHost) => ReactNode) | undefined;
  settings: SettingsAccessor;
  onClose: () => void;
  onPresentAs: (next: DialogPresentation) => void;
}): ReactElement {
  // The persistent portal target: appended into whichever surface body is active. Reparenting the
  // NODE (not remounting the React subtree) is what preserves content state across a switch.
  // useState's lazy init (not a ref mutated during render) keeps this render-pure.
  const [hostEl] = useState(() => {
    // Deliberately in the lazy initializer, not an effect: an effect-injected sheet would land
    // AFTER the first surface's enter motion has started, so reduced-motion users would still see
    // that first animation. Idempotent + id-guarded, so the render-phase mutation is safe.
    ensureReducedMotionStyle();
    const el = document.createElement('div');
    el.dataset['dialogContent'] = id;
    el.tabIndex = -1; // programmatically focusable: open()'s re-focus target
    return el;
  });
  const attach = useCallback(
    (container: HTMLDivElement | null) => {
      if (container && hostEl.parentElement !== container) {
        container.appendChild(hostEl);
      }
    },
    [hostEl]
  );
  // Repeat open() AND re-presentation (dialogs.md "mounts/focuses"): the host bumps the nonce for
  // both; the effect also keys on the presentation so a surface swap re-anchors focus inside the
  // NEW surface (the old one's switcher button — the previous activeElement — is unmounting).
  // Skip only the initial floating mount: the Modal's own focus trap handles that.
  useEffect(() => {
    if (focusNonce > 1 || presentation !== 'floating') {
      hostEl.focus();
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- keyed on nonce + presentation by design
  }, [focusNonce, presentation]);

  const title = dialogTitle(id);
  const header = (
    // The floating Modal's close X is absolutely positioned over the title row's right edge —
    // pad the header clear of it so the switcher's last icon (grown to four with `window`)
    // stays clickable. Drawers put their close affordance on the left; no clearance needed.
    <span
      className="sc-dialog-header"
      style={{
        display: 'flex',
        alignItems: 'center',
        gap: 8,
        paddingRight: presentation === 'floating' ? 32 : 0,
      }}
    >
      <span style={{ flex: 1 }}>{title}</span>
      {options.length > 1 && (
        <span className="sc-dialog-present-as">
          {options.map((option) => (
            <Tooltip key={option} title={SWITCHER_LABELS[option]}>
              <button
                type="button"
                data-present-as={option}
                aria-label={SWITCHER_LABELS[option]}
                aria-pressed={option === presentation}
                onClick={() => {
                  if (option !== presentation) {
                    onPresentAs(option);
                  }
                }}
                style={{
                  border: 'none',
                  background: 'none',
                  cursor: 'pointer',
                  opacity: option === presentation ? 1 : 0.45,
                  padding: '0 3px',
                }}
              >
                {resolveIcon(SWITCHER_ICONS[option])}
              </button>
            </Tooltip>
          ))}
        </span>
      )}
    </span>
  );

  const body = content
    ? createPortal(content({ presentation, close: onClose, settings }), hostEl)
    : null;

  if (presentation === 'floating') {
    return (
      <>
        <Modal open title={header} footer={null} onCancel={onClose}>
          <div ref={attach} data-dialog-body={id} />
        </Modal>
        {body}
      </>
    );
  }
  return (
    <>
      <Drawer
        open
        title={header}
        placement={presentation === 'drawer-left' ? 'left' : 'right'}
        // Working surface (dialogs.md): no mask so the dock stays interactable; Esc still closes;
        // full window height is the Drawer default for side placements. Width: a touch wider than
        // AntD's 378 default — dialog content (settings rows, theme editor) is form-shaped.
        mask={false}
        keyboard
        styles={{ wrapper: { width: 440 } }}
        onClose={onClose}
      >
        <div ref={attach} data-dialog-body={id} />
      </Drawer>
      {body}
    </>
  );
}
