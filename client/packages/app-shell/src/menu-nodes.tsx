/**
 * The renderer for a resolved menu (ADR-0029 §5, #148 slice 3): `MenuNode[]` in, real menu DOM out.
 *
 * One implementation for all three surfaces — the app menu bar, the panel-header/view-toolbar overflow
 * and the row context menu — for the same reason `toolbarSlot` is shared: three copies of a menu are
 * three menus that will disagree about nesting, grouping and keyboard focus.
 *
 * **This reverses a recorded decision.** `LabeledAction` says the overflow "is deliberately a plain
 * button list rather than `role="menu"` … so `menuitemcheckbox` semantics would be a lie about the
 * surrounding structure". From 1.9 the structure IS a menu, so the semantics follow it: `menuitem`,
 * `menuitemcheckbox` for a toggle, a submenu per path segment, and roving-arrow navigation — the ADR's
 * own bar being that "it renders" is not the bar.
 */
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useReducer,
  useRef,
  useState,
  type ReactElement,
  type ReactNode,
  type KeyboardEvent,
} from 'react';
import { plainOptions, pushEscapeLayer, resolveIcon } from '@soliscode/components';
import type { ChoiceOption } from '@soliscode/components';

import type { ActionModel } from './interpreter.js';
import type { MenuNode } from './menu-model.js';
import { useMenuOptionsOf, type MenuOptionsOf } from './dropdown-options.js';

export interface MenuNodesProps {
  nodes: readonly MenuNode[];
  /** Whether an action is currently invokable; a disabled item stays focusable, per ADR-0029 §2. */
  enabledOf: (action: ActionModel) => boolean;
  /**
   * Render a control that a plain menu item cannot be — today, a TOGGLE.
   *
   * A toggle carries the whole bound-submit path (`submitToggle`, pending keys, the `mixed` state,
   * the actionable guard); a menu item that merely called `invoke` would look right and would not
   * work, which is the failure this framework keeps producing. Each surface passes its own
   * `ActionControl` because each carries a different settings/bound context.
   */
  renderControl?: (action: ActionModel, enabled: boolean) => ReactNode;
  /**
   * A dropdown's values, when they come from the server (ADR-0029 §7, #152).
   *
   * The submenu is the THIRD rendering of a dropdown and the one that does not go through
   * `presentAction`, so it asks for the same resolved model rather than reading `choiceValues`. A
   * surface that cannot ask omits this, and the declared enum renders — the documented fallback.
   */
  // `MenuOptionsOf`, not a second spelling of it: the shape returns `undefined` for an action that
  // does not ask the server — the declared enum renders, which is most dropdowns and every fallback.
  // Restated inline, the two drifted the moment this MR added `truncated` to one of them.
  optionsOf?: MenuOptionsOf;
  /** `choice` is a DROPDOWN's picked value, from the submenu of its values (ADR-0029 §5). */
  invoke: (action: ActionModel, choice?: string) => void;
  /** Called after an item is invoked, so the host popup can dismiss itself. */
  onDone?: () => void;
  /** Nesting depth, for the submenu's own indentation and test hooks. */
  depth?: number;
}

const ITEM_STYLE = {
  display: 'flex',
  alignItems: 'center',
  gap: '8px',
  width: '100%',
  padding: '4px 10px',
  background: 'none',
  border: 'none',
  textAlign: 'left',
  cursor: 'pointer',
  font: 'inherit',
  color: 'inherit',
} as const;

const SUBMENU_STYLE = {
  position: 'absolute',
  left: '100%',
  top: 0,
  minWidth: '160px',
  padding: '4px 0',
  background: 'var(--sc-color-surface)',
  border: '1px solid var(--sc-color-border)',
  borderRadius: '4px',
  boxShadow: '0 4px 16px rgba(0,0,0,0.18)',
  zIndex: 1,
} as const;

/**
 * Roving focus over the items of ONE menu level.
 *
 * Arrow keys move, Home/End jump, and a disabled item is still a stop — a menu that skips disabled
 * items hides them from a keyboard user entirely, which is the opposite of what soft-disable is for.
 */
function useRovingFocus(): {
  containerRef: React.RefObject<HTMLDivElement | null>;
  onKeyDown: (e: KeyboardEvent<HTMLDivElement>) => void;
} {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const onKeyDown = useCallback((e: KeyboardEvent<HTMLDivElement>) => {
    const container = containerRef.current;
    if (container === null) {
      return;
    }
    // One level's ITEMS AND SUBMENU TRIGGERS. A plain item IS a direct child; a submenu's trigger is one level down,
    // inside the positioned wrapper the flyout is anchored to — so scanning only direct children
    // found no submenu trigger at all, and the arrow keys stopped dead at the last plain item
    // above one. Every menu with a submenu had it: `Order ▸` could be clicked and never reached
    // (#119, found by the keyboard test for a control that is itself a submenu).
    //
    // `:scope >` keeps the descent to exactly that wrapper: an OPEN submenu's own items are deeper
    // still, and pulling them in here would let one level's arrows walk into another's.
    //
    // Still not literally every row: a TOGGLE renders through the surface control into a
    // `role="none"` wrapper carrying no `data-menu-item`, so it remains arrow-unreachable. That is
    // pre-existing and left alone here rather than fixed in passing — it wants its own change and its
    // own test, not a second behaviour riding this one.
    const items = [...container.children]
      .filter((c): c is HTMLElement => c instanceof HTMLElement)
      .flatMap((c) =>
        c.dataset['menuItem'] === undefined
          ? (() => {
              const trigger = c.querySelector<HTMLElement>(':scope > [data-menu-item]');
              return trigger === null ? [] : [trigger];
            })()
          : [c]
      );
    if (items.length === 0) {
      return;
    }
    const active = document.activeElement;
    const at = items.findIndex((i) => i === active || i.contains(active));
    let next = -1;
    if (e.key === 'ArrowDown') {
      next = at < 0 ? 0 : (at + 1) % items.length;
    } else if (e.key === 'ArrowUp') {
      next = at <= 0 ? items.length - 1 : at - 1;
    } else if (e.key === 'Home') {
      next = 0;
    } else if (e.key === 'End') {
      next = items.length - 1;
    }
    if (next >= 0) {
      e.preventDefault();
      e.stopPropagation();
      items[next]?.focus();
    }
  }, []);
  return { containerRef, onKeyDown };
}

/** One submenu: a focusable parent item that opens a nested menu on click, Enter or ArrowRight. */
function Submenu({
  title,
  children,
  onOpen,
  onClose,
  busy,
  disabledReason,
  truncatedNote,
  ...rest
}: MenuNodesProps & {
  title: string;
  children: readonly MenuNode[];
  /** §7's round trip, when this submenu is a dropdown's values (#152). */
  onOpen?: () => void;
  onClose?: () => void;
  busy?: boolean;
  disabledReason?: string;
  truncatedNote?: string;
}): ReactElement {
  const [open, setOpen] = useState(false);
  // Opening is what asks; closing cancels, or a reply lands on a submenu that is gone and the busy
  // state never clears when it re-opens.
  const setOpenState = (next: boolean): void => {
    setOpen(next);
    if (next) {
      onOpen?.();
    } else {
      onClose?.();
    }
  };
  const ref = useRef<HTMLDivElement | null>(null);
  useEffect(() => {
    if (!open) {
      return;
    }
    const first = ref.current?.querySelector<HTMLElement>('[data-menu-item]');
    first?.focus();
  }, [open]);

  // Which side this submenu opens on, decided by MEASUREMENT once the panel is mounted (#164).
  //
  // A nested menu is `left: 100%` of its item, and nothing stopped that running past the window: a
  // one-view panel folds its view toolbar into the panel HEADER, which puts that toolbar's overflow
  // trigger hard against the right edge of the window, and `Order ▸ Side ▸` opened its values entirely
  // off-screen. The items were in the DOM, focusable and reachable by keyboard — so every unit test and
  // every DOM query saw a working menu, while a pointer could not reach it at all.
  //
  // Measured from the ITEM's box plus the panel's own width, not from the panel's laid-out rect: that
  // rect is already the overflowing one, so a test of it would confirm the flip it had just performed
  // rather than the geometry that called for it. The placement is written to the node in a LAYOUT
  // effect — before paint, where a passive effect would show the off-screen position for a frame.
  //
  // Re-measured whenever the CONTENT changes, not once per open: §7's dropdown opens on a narrow
  // "Loading…" row and replaces it with the resolved values, which are wider. Measuring only at open
  // would size the decision on the busy row and let the real list overflow — the same bug, arriving a
  // few hundred milliseconds later. And each run starts from the declared side, so a re-measure can
  // UNDO a flip the content no longer needs; a placement that only ever latched would be a second,
  // quieter way to be wrong about the same geometry.
  const anchorRef = useRef<HTMLDivElement | null>(null);
  useLayoutEffect(() => {
    const anchor = anchorRef.current;
    const panel = ref.current;
    if (!open || anchor === null || panel === null) {
      return;
    }
    panel.style.left = '100%';
    panel.style.right = 'auto';
    panel.style.top = '0';
    const box = anchor.getBoundingClientRect();
    const width = panel.offsetWidth;
    // Only flip when the other side actually has room: on a window too narrow for either, the right
    // placement at least keeps the panel's LEFT edge — its labels — on screen.
    if (box.right + width > window.innerWidth && box.left - width >= 0) {
      panel.style.left = 'auto';
      panel.style.right = '100%';
    }
    // …and the SAME problem on the other axis, which the horizontal fix did not generalise to.
    // A submenu is `top: 0` of its item and grows downward, so one opened from a panel low in the
    // dock ran off the bottom of the window — items in the DOM, focusable, reachable by keyboard,
    // and unclickable by pointer, which is the exact shape #164 fixed on the right edge. Found by a
    // demo-system spec whose panel happened to open into the bottom group (#180).
    //
    // A SHIFT rather than a flip: bottom-aligning to the item would move a long list's first entries
    // above the pointer, while shifting keeps the list where the eye already is and only reclaims the
    // overflow. Clamped at the top of the window, because a submenu taller than the viewport has no
    // placement that fits and its HEAD is the part worth keeping.
    const height = panel.offsetHeight;
    const overflow = box.top + height - window.innerHeight;
    if (overflow > 0) {
      panel.style.top = `${String(-Math.min(overflow, box.top))}px`;
    }
  }, [open, busy, children, truncatedNote]);

  // Escape closes THIS submenu, not the menu around it (§7's "cancel" is the value list) — by
  // CLAIMING the key rather than by racing for it. Two earlier attempts listened on `document` and
  // tried to stop the event: `stopPropagation` does not stop other listeners on the same target, and
  // `stopImmediatePropagation` only stops ones registered after it — but a host registers when its
  // menu opens, necessarily before a submenu inside it does. The innermost layer cannot win by
  // listening harder, so the hosts ask instead (see `escape-layers`).
  const onCloseRef = useRef(onClose);
  // Written in an effect, not during render — the compiler lint is right that a ref assignment during
  // render is a mutation it cannot see.
  useEffect(() => {
    onCloseRef.current = onClose;
  }, [onClose]);
  // §7: "an error closes the submenu and returns focus to that item, leaving the surrounding menu
  // open." Left open it rendered `role="menu"` with no children — `values` is empty on the error and
  // empty answers alike — so the user got a blank box beside a parent item that had just gone
  // disabled, with focus stranded where a value used to be. Closing without the refocus would be no
  // better: the removed child held focus, so it would fall to `document.body`.
  //
  // The close is an ADJUSTMENT DURING RENDER, React's sanctioned answer to "a prop changed, drop the
  // state derived from it" — not an effect. An effect calling `setOpen` cascades a second render,
  // and the compiler lint rejects it correctly.
  const triggerRef = useRef<HTMLButtonElement | null>(null);
  const [seenReason, setSeenReason] = useState(disabledReason);
  const [refocus, setRefocus] = useState(false);
  if (seenReason !== disabledReason) {
    setSeenReason(disabledReason);
    if (disabledReason === undefined) {
      setRefocus(false); // the question moved; the next latch is a fresh one
    } else if (open) {
      setOpen(false);
      setRefocus(true);
    }
  }
  useEffect(() => {
    if (!refocus) {
      return;
    }
    onCloseRef.current?.();
    triggerRef.current?.focus();
  }, [refocus]);

  //
  // Depends on `open` ALONE. `onClose` is a fresh closure on every render, so including it made the
  // effect dispose and re-push on every render — which re-inserts this layer at the TOP of the
  // stack, above anything already open inside it. The stack's whole contract is that the innermost
  // layer is last, and a parent that re-registers while a child is open silently inverts it, so the
  // parent would swallow the Escape its child was owed. The layer reads the current callback through
  // the ref below instead, which is what a stack entry that outlives a render needs anyway.
  useEffect(() => {
    if (!open) {
      return;
    }
    return pushEscapeLayer(() => {
      setOpen(false);
      onCloseRef.current?.();
    });
  }, [open]);

  // A parent that dismisses — an outside click, its own Escape — unmounts this submenu with no close
  // event reaching it. Cancel on unmount, or the request outlives the menu and its busy state is
  // still showing when the menu re-opens.
  //
  // Behind a REF, with empty deps. `onClose` is a fresh closure on every render (the surface rebuilds
  // it from the loader), so depending on it re-ran this effect continuously: the cleanup cancelled
  // the request the open had just issued, and the menu copy went back to rendering declared values.
  // The cancel belongs to unmount, so the effect has to be one that only unmount can fire.
  useEffect(
    () => () => {
      onCloseRef.current?.();
    },
    []
  );
  return (
    <div ref={anchorRef} style={{ position: 'relative' }}>
      <button
        ref={triggerRef}
        type="button"
        role="menuitem"
        aria-haspopup="menu"
        aria-expanded={open}
        {...(busy === true ? { 'aria-busy': true } : {})}
        aria-disabled={disabledReason !== undefined}
        title={disabledReason}
        data-menu-item=""
        data-submenu={title}
        style={{ ...ITEM_STYLE, opacity: disabledReason === undefined ? 1 : 0.5 }}
        onClick={() => {
          if (disabledReason !== undefined) {
            return; // §7's latch: disabled until the selection, the action or the metadata changes
          }
          setOpenState(!open);
        }}
        onKeyDown={(e) => {
          if (e.key === 'ArrowRight' || e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            e.stopPropagation();
            if (disabledReason === undefined) {
              setOpenState(true);
            }
          } else if ((e.key === 'ArrowLeft' || e.key === 'Escape') && open) {
            // Escape closes THIS submenu, not the whole menu — the hosts catch Escape at the document
            // level, so stopping it here is what makes §7's "cancel" mean the value list rather than
            // the surrounding menu.
            e.preventDefault();
            e.stopPropagation();
            setOpenState(false);
          }
        }}
      >
        <span style={{ flex: 1 }}>{title}</span>
        <span aria-hidden="true">▸</span>
      </button>
      {open && (
        <div ref={ref} style={SUBMENU_STYLE}>
          {busy === true ? (
            // §7: one NON-SELECTABLE busy row — never the declared values as a placeholder.
            <div role="menu" data-menu-level={String((rest.depth ?? 0) + 1)}>
              <div role="menuitem" aria-disabled data-dropdown-busy="" style={ITEM_STYLE}>
                Loading…
              </div>
            </div>
          ) : (
            <>
              <MenuNodes {...rest} nodes={children} depth={(rest.depth ?? 0) + 1} />
              {truncatedNote !== undefined && (
                <div role="menuitem" aria-disabled data-dropdown-truncated="" style={ITEM_STYLE}>
                  {truncatedNote}
                </div>
              )}
            </>
          )}
        </div>
      )}
    </div>
  );
}

/** Render one menu level. The host supplies the popup; this owns structure, roles and keyboard. */
export function MenuNodes({
  nodes,
  enabledOf,
  renderControl,
  optionsOf,
  invoke,
  onDone,
  depth = 0,
}: MenuNodesProps): ReactElement {
  const { containerRef, onKeyDown } = useRovingFocus();
  // A dropdown's resolved values are read during render, so a reply has to redraw this menu.
  const [, refreshOptions] = useReducer((n: number) => n + 1, 0);
  // Resolved from CONTEXT when the host does not supply one — and the host generally should not,
  // because this component renders INSIDE the surface provider that knows which copy it is. Called
  // by a host instead, it would read the host's surface: the toolbar's strip rather than the `:menu`
  // nested under it, so the menu copy would share the strip's key and the nesting would do nothing.
  const fromContext = useMenuOptionsOf(refreshOptions);
  const resolveOptions = optionsOf ?? fromContext;
  // A menu takes focus when it opens. Without this the focus stays on the TRIGGER, which sits outside
  // this container, so no arrow key ever reaches the handler below — the roving focus would exist and
  // be unreachable, which is the "it renders" bar rather than the operable one. Only the top level
  // does it; a submenu focuses its first item itself, on open.
  useEffect(() => {
    if (depth === 0) {
      containerRef.current?.focus();
    }
  }, [containerRef, depth]);
  return (
    <div
      ref={containerRef}
      role="menu"
      // A `role="menu"` container must itself be focusable: the roving focus lives on the ITEMS, so
      // without this the container is an interactive role nothing can reach, and a keyboard user
      // arriving before any item has focus has nowhere to arrive. Caught by `jsx-a11y`, which is the
      // kind of thing the security/a11y lint gates exist to notice.
      tabIndex={-1}
      data-menu-level={String(depth)}
      onKeyDown={onKeyDown}
      style={{ display: 'flex', flexDirection: 'column', minWidth: '160px' }}
    >
      {nodes.map((node, index) => {
        if (node.kind === 'separator') {
          return (
            <div
              key={`sep.${String(index)}`}
              role="separator"
              style={{ borderTop: '1px solid var(--sc-color-border)', margin: '4px 0' }}
            />
          );
        }
        if (node.kind === 'submenu') {
          return (
            <Submenu
              key={`sub.${node.title}.${String(index)}`}
              title={node.title}
              nodes={nodes}
              depth={depth}
              enabledOf={enabledOf}
              {...(renderControl === undefined ? {} : { renderControl })}
              optionsOf={resolveOptions}
              invoke={invoke}
              {...(onDone === undefined ? {} : { onDone })}
            >
              {node.children}
            </Submenu>
          );
        }
        // A dropdown's value items are SYNTHESISED (`side:SELL`), so every question about them —
        // enablement above all — has to be asked of the action they act on. Asking about the
        // synthesised id found no member and defaulted to enabled, so a disabled dropdown's values
        // were all clickable and invoked the real action with a choice.
        const action = (node as { of?: ActionModel }).of ?? node.action;
        const enabled = enabledOf(action) && (node as { disabled?: boolean }).disabled !== true;
        const shown = node.action; // label/icon of the value item itself, when this is one
        const icon = shown.icon === undefined ? undefined : resolveIcon(shown.icon);
        // A DROPDOWN is a submenu of its values (§5), not an item. Rendered as one it invoked with no
        // choice at all — `invokeAction` only takes the dropdown path when a choice is present, so the
        // command went out with its picked parameter missing. It was also an AntD `Select` portalled to
        // the body inside a popup that dismisses on any outside mousedown, so picking a value closed
        // the host before the pick committed.
        // `shown`, not `action`: a synthesised VALUE item carries the parent dropdown in `of`, so
        // testing the parent made every value re-enter this branch and render another submenu
        // instead of an item. Dropdown-ness is a property of the node being drawn; enablement is a
        // property of the action it acts on. They are different questions about different objects.
        if (shown.control === 'dropdown') {
          const resolved = resolveOptions(action);
          const values: readonly ChoiceOption[] =
            resolved?.values ?? plainOptions(action.choiceValues ?? []);
          return (
            <Submenu
              key={`${shown.id}.${String(index)}`}
              title={action.label}
              nodes={nodes}
              depth={depth}
              enabledOf={enabledOf}
              invoke={invoke}
              {...(resolved === undefined
                ? {}
                : {
                    onOpen: resolved.onOpen,
                    onClose: resolved.onClose,
                    busy: resolved.busy,
                    ...(resolved.disabledReason === undefined
                      ? {}
                      : { disabledReason: resolved.disabledReason }),
                    ...(resolved.truncated
                      ? { truncatedNote: `showing the first ${String(values.length)}` }
                      : {}),
                  })}
              {...(renderControl === undefined ? {} : { renderControl })}
              optionsOf={resolveOptions}
              {...(onDone === undefined ? {} : { onDone })}
            >
              {values.flatMap((option) => [
                // A framework list may ask for a rule above an option — the "New window…" tail sits
                // apart from the windows above it (#119). Menus already draw separators, so the
                // divider is a NODE rather than a style on the item next to it.
                ...(option.separatorBefore === true
                  ? [{ kind: 'separator' as const, of: action }]
                  : []),
                {
                  kind: 'item' as const,
                  // The id carries the VALUE (it is what the pick submits and what e2e selects on);
                  // the label is what the option reads as. Identical for every declared and §7 list,
                  // and deliberately different for a framework one.
                  action: {
                    ...action,
                    id: `${action.id}:${option.value}`,
                    label: option.label,
                    control: 'button' as const,
                  },
                  scope: node.scope,
                  choice: option.value,
                  of: action,
                  // A shown-but-unpickable option (ADR-0031). Per-OPTION, so it cannot ride
                  // `enabledOf`, which answers for the whole dropdown: the point is a list where one
                  // row is inert and the rest are not.
                  ...(option.disabled === true ? { disabled: true } : {}),
                },
              ])}
            </Submenu>
          );
        }
        // A TOGGLE renders through the surface's own control: see `renderControl`.
        const control = action.control === 'toggle' ? renderControl?.(action, enabled) : undefined;
        if (control !== undefined) {
          return (
            // `role="none"` rather than `menuitem`: the child is a button with `aria-pressed`, and
            // claiming `menuitemcheckbox` here without wiring `aria-checked` to the resolved toggle
            // state would be exactly the lie `LabeledAction`'s original rationale warned about.
            // Promoting it properly is #153.
            <div key={`${action.id}.${String(index)}`} role="none" style={ITEM_STYLE}>
              {control}
            </div>
          );
        }
        return (
          <button
            key={`${action.id}.${String(index)}`}
            type="button"
            // A toggle is a CHECKED menu item (§5). `aria-pressed` is the toolbar's spelling and
            // would be wrong inside `role="menu"`, which is why `LabeledAction`'s rationale changes
            // with this slice rather than being left to contradict the DOM.
            role="menuitem"
            aria-disabled={!enabled}
            data-menu-item=""
            data-action={shown.id}
            // The hook the flat bar emitted via `itemData`, kept: a builtin menu item is addressable
            // by what it DOES, which is what a lowered `menus[]` item has instead of a stable name.
            {...(action.target.kind === 'builtin' ? { 'data-builtin': action.target.action } : {})}
            style={{ ...ITEM_STYLE, opacity: enabled ? 1 : 0.5 }}
            onClick={() => {
              if (!enabled) {
                return; // soft-disabled: focusable and announced, but inert
              }
              const choice = (node as { choice?: string }).choice;
              invoke((node as { of?: ActionModel }).of ?? action, choice);
              onDone?.();
            }}
          >
            {icon !== undefined && <span aria-hidden="true">{icon}</span>}
            {/* Menu items ALWAYS show their text: `labelStyle` governs the bar and the strips, and an
                "icon" style here would render a menu of unlabelled glyphs (ADR-0029 §5 as gated). */}
            <span style={{ flex: 1 }}>{shown.label}</span>
          </button>
        );
      })}
    </div>
  );
}
