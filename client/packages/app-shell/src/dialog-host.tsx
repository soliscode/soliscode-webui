/**
 * Dialog framework host (ADR-0022; dialogs.md): one mechanism for the framework's dialogs —
 * presentation resolution through the settings cascade, the "present as" switcher, and
 * state-preserving re-presentation. Slice 2 hosts `floating` (AntD Modal) and the two drawers
 * (AntD Drawer, full height, non-modal working surfaces); `window` lands in slice 4.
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
  useState,
  type ReactElement,
  type ReactNode,
} from 'react';
import { createPortal } from 'react-dom';
import { resolveIcon } from '@soliscode/components';
import type { SettingsAccessor } from '@soliscode/settings';

import { KNOWN_DIALOGS, type DialogPresentation } from './interpreter.js';

interface DialogContentHost {
  presentation: DialogPresentation;
  close: () => void;
}

export interface DialogService {
  open(id: string): void;
  close(id: string): void;
  isOpen(id: string): boolean;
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
  /** Effective presentation options per dialog id — the emitted declarations' `values`. */
  presentationOptions: Record<string, DialogPresentation[]>;
  /** Content per known dialog id; an id without content is not openable (dev-mode warning). */
  content: Record<string, (host: DialogContentHost) => ReactNode>;
  /** Audit hook for a present-as switch (the shell maps it to ACTION_LOG). */
  onPresentAs?: (id: string, presentation: DialogPresentation) => void;
  /**
   * Receives the service on mount — for handlers defined in the component that RENDERS the host
   * (which cannot useDialogService on itself); descendants use the hook.
   */
  serviceRef?: { current: DialogService | null };
  children: ReactNode;
}

const SWITCHER_ICONS: Record<DialogPresentation, string> = {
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

/** The surface "slot" a presentation occupies: one floating at a time; one drawer per side. */
function slotOf(presentation: DialogPresentation): string {
  return presentation;
}

export function DialogHost({
  accessor,
  presentationOptions,
  content,
  onPresentAs,
  serviceRef,
  children,
}: DialogHostProps): ReactElement {
  const [openIds, setOpenIds] = useState<readonly string[]>([]);
  // A change of a dialog's presentation setting must re-render the host (it reads imperatively via
  // presentationOf, so it subscribes to every known dialog's setting; StrictMode-safe cleanup).
  const [, bump] = useState(0);
  useEffect(() => {
    const offs = Object.keys(KNOWN_DIALOGS).map((id) =>
      accessor.watch(`${id}.presentation`, () => {
        bump((n) => n + 1);
      })
    );
    return () => {
      for (const off of offs) {
        off();
      }
    };
  }, [accessor]);

  const presentationOf = useCallback(
    (id: string): DialogPresentation => {
      const options = presentationOptions[id] ?? ['floating'];
      const chosen = accessor.get<DialogPresentation | undefined>(`${id}.presentation`);
      return chosen !== undefined && options.includes(chosen) ? chosen : (options[0] ?? 'floating');
    },
    [accessor, presentationOptions]
  );

  const service = useMemo<DialogService>(
    () => ({
      open(id) {
        if (!(id in content)) {
          console.warn(`[dialogs] open("${id}"): no such dialog`); // metadata typos surface at publish
          return;
        }
        setOpenIds((current) => {
          if (current.includes(id)) {
            return current; // already open: surfaces focus natively on re-render
          }
          // Slot exclusivity (dialogs.md): one floating at a time, one drawer per side — opening
          // into an occupied slot closes the incumbent; opposite-side drawers coexist.
          const slot = slotOf(presentationOf(id));
          return [...current.filter((other) => slotOf(presentationOf(other)) !== slot), id];
        });
      },
      close(id) {
        setOpenIds((current) => current.filter((other) => other !== id));
      },
      isOpen(id) {
        return openIds.includes(id);
      },
    }),
    [content, openIds, presentationOf]
  );

  useEffect(() => {
    if (serviceRef) {
      serviceRef.current = service;
    }
  }, [service, serviceRef]);

  return (
    <DialogServiceContext.Provider value={service}>
      {children}
      {openIds.map((id) => (
        <DialogSurface
          key={id}
          id={id}
          presentation={presentationOf(id)}
          options={presentationOptions[id] ?? ['floating']}
          content={content[id]}
          onClose={() => {
            service.close(id);
          }}
          onPresentAs={(next) => {
            void accessor.set(`${id}.presentation`, next, 'app');
            onPresentAs?.(id, next);
          }}
        />
      ))}
    </DialogServiceContext.Provider>
  );
}

function DialogSurface({
  id,
  presentation,
  options,
  content,
  onClose,
  onPresentAs,
}: {
  id: string;
  presentation: DialogPresentation;
  options: DialogPresentation[];
  content: ((host: DialogContentHost) => ReactNode) | undefined;
  onClose: () => void;
  onPresentAs: (next: DialogPresentation) => void;
}): ReactElement {
  // The persistent portal target: appended into whichever surface body is active. Reparenting the
  // NODE (not remounting the React subtree) is what preserves content state across a switch.
  // useState's lazy init (not a ref mutated during render) keeps this render-pure.
  const [hostEl] = useState(() => {
    const el = document.createElement('div');
    el.dataset['dialogContent'] = id;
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

  const title = KNOWN_DIALOGS[id]?.title ?? id;
  const header = (
    <span className="sc-dialog-header" style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
      <span style={{ flex: 1 }}>{title}</span>
      {options.length > 1 && (
        <span className="sc-dialog-present-as" role="group" aria-label="Present as">
          {options.map((option) => (
            <Tooltip key={option} title={SWITCHER_LABELS[option]}>
              <button
                type="button"
                data-present-as={option}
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

  const body = content ? createPortal(content({ presentation, close: onClose }), hostEl) : null;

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
        // full window height is the Drawer default for side placements.
        mask={false}
        keyboard
        onClose={onClose}
      >
        <div ref={attach} data-dialog-body={id} />
      </Drawer>
      {body}
    </>
  );
}
