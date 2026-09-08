import { Button, Select, Tooltip } from 'antd';
import { useCallback, useLayoutEffect, useRef, useState, type ReactElement } from 'react';

import { pushEscapeLayer } from './escape-layers.js';
import { resolveIcon, type IconRef } from './icon-registry.js';

/** How a container presents its affordances (actions-framework.md): icon-only, text-only, or both. */
export type LabelStyle = 'icon' | 'text' | 'both';

/**
 * The presentational shape a surface hands {@link LabeledAction} — decoupled from the action registry so
 * chrome, toolbars, menus, and rows all render through one primitive (actions-framework.md §Presentation).
 */
export interface LabeledActionModel {
  /** The accessible name; shown as text under `text`/`both`, and the icon button's aria-label under `icon`. */
  label: string;
  /** Named icon token (built-in inline-SVG registry) or `{ asset }` ref; an unregistered name falls back to a placeholder glyph. */
  icon?: IconRef;
  /** Hover tooltip; falls back to `label` when the label text is hidden (an icon-only affordance), so it stays discoverable. */
  description?: string;
  disabled?: boolean;
  /**
   * Toggle state (ADR-0029 §1). **Present ⇒ this affordance is a toggle**, rendered with
   * `aria-pressed` and a `data-pressed` hook the theme styles; absent ⇒ an ordinary button.
   *
   * The *resolved* state, not the declaration: an action declares `icons: { on, off }` and the surface
   * hands over whichever one applies, so this primitive stays decoupled from the action registry the
   * way the rest of its shape already is.
   *
   * `aria-pressed` rather than `aria-checked`, because THIS primitive is a button: a toolbar control,
   * a bar item, a row-inline affordance.
   *
   * *(Superseded in part by ADR-0029 §5, slice 3.* That sentence used to read "on every surface
   * including the overflow menu — that menu is deliberately a plain button list rather than
   * `role="menu"`, so `menuitemcheckbox` semantics would be a lie about the surrounding structure".
   * From metadataVersion 1.9 the three menu surfaces ARE menus, and a toggle in one is rendered by
   * `MenuNodes` as a `menuitemcheckbox` with `aria-checked` — the semantics followed the structure
   * rather than the structure being kept flat to justify the semantics. Below 1.9 those surfaces are
   * still button lists and still render through this primitive, so the rationale above is live for
   * them, not merely historical.*)
   */
  pressed?: boolean;
  /**
   * A data-backed toggle awaiting its authoritative value (ADR-0029 §2). Left showing the OLD state —
   * never flipped early, because an optimistic flip that silently reverts is indistinguishable from
   * success until the revert.
   *
   * **Pending is soft-disabled: `aria-disabled`, never the native attribute.** Disabling the FOCUSED
   * element blurs it, so a keyboard user who activates an inline toggle would be thrown out of the
   * grid's cell-interaction mode the instant their own click took effect — the grid reads that blur as
   * "focus left the action cell". Unavailable-but-focusable is what ARIA disabled is for. (jsdom does
   * not blur on disable, so no unit test can see this; it is pinned by asserting the attributes.)
   *
   * The caller still passes `disabled`, which continues to mean **not actionable**; `pending` chooses
   * how that is expressed and is the *reason*, so assistive technology can say why.
   */
  pending?: boolean;
  /**
   * Value set + current pick for a **dropdown** (ADR-0029 §3). **Present ⇒ this affordance is a
   * dropdown**, rendered as a picker rather than a button; absent ⇒ it is not. The same discriminator
   * discipline `pressed` uses for a toggle, and for the same reason: a surface must not be able to
   * hand over a control type by accident.
   *
   * `onSelect` receives the chosen value; `onInvoke` is never called for a dropdown — there is no
   * "the action" to invoke without a value.
   */
  choice?: ActionChoice;
  onInvoke: () => void;
}

/**
 * One selectable value and how it reads.
 *
 * Every metadata-declared and server-resolved dropdown has values that ARE their own labels, and
 * those adapt through {@link plainOptions}. A FRAMEWORK dropdown does not: "Move to window…" picks a
 * window id and shows the window's name (#119), and selecting by the displayed string instead would
 * make two windows holding the same panels one entry.
 */
export interface ChoiceOption {
  value: string;
  label: string;
  /** Draw a divider above this option — the framework's trailing "New window…" (#119). */
  separatorBefore?: boolean;
  /**
   * Show the option but refuse the pick (ADR-0031).
   *
   * For a choice that is real but would do nothing — a panel offered as a link source that emits no
   * context. Dropping it instead would make a panel the user can SEE unaccountably absent from the
   * list; leaving it selectable would let them draw a link that can never fire, and (with only an
   * unlink-ALL control) make the way out of that mistake cutting every other link on the panel.
   */
  disabled?: boolean;
}

/** The adapter for a list whose values are their own labels, which is every declared or §7 list. */
export function plainOptions(values: readonly string[]): ChoiceOption[] {
  return values.map((value) => ({ value, label: value }));
}

/** A dropdown's declared values and current pick. See {@link LabeledActionModel.choice}. */
export interface ActionChoice {
  values: readonly ChoiceOption[];
  /** The pick to show, when the surface knows one. A dropdown has no state source in slice 1c. */
  value?: string;
  onSelect: (value: string) => void;
  /**
   * Opening is what ASKS, when the values come from the server (ADR-0029 §7, #152).
   *
   * On the CHOICE rather than beside it, because a dropdown renders three ways — an AntD `Select`, a
   * row-inline popup, and a value submenu — and the round trip belongs to the control, not to one of
   * its renderings. Wiring it per renderer is how this feature came to be built everywhere except
   * where a user could see it.
   */
  onOpen?: () => void;
  /** The list closed: cancel, or a reply lands on nothing and the busy state never clears. */
  onClose?: () => void;
  /** In flight: one non-selectable busy row, and the trigger is `aria-busy` (§7). */
  busy?: boolean;
  /** The server sent more than this client draws — said out loud rather than silently truncated. */
  truncatedNote?: string;
}

export interface LabeledActionProps {
  action: LabeledActionModel;
  /** The container's effective label-style (user setting → app default → framework default). */
  labelStyle: LabelStyle;
  size?: 'small' | 'middle' | 'large';
  /** Optional identity emitted as `data-action` for tests/e2e. */
  name?: string;
  /**
   * Extra `data-*` attributes for a surface's own test hooks (e.g. a menu item's `data-panel`). Spread
   * **before** the fixed attributes, so a caller can never shadow `data-action`/`data-label-style`.
   */
  data?: Record<string, string>;
}

/**
 * Renders one affordance as an AntD button per the container's `labelStyle`. `labelStyle` is a
 * *preference*: the icon shows only when requested **and** available; text shows when requested **or**
 * there is no icon — so an icon-less action never renders as a blank/placeholder button.
 *  - `icon`  — icon-only when an icon resolves (`aria-label = label`, tooltip = `description || label`),
 *              else falls back to text;
 *  - `text`  — text-only, tooltip = `description` (none when absent);
 *  - `both`  — icon (when available) + text, tooltip = `description` (none when absent).
 */
export function LabeledAction({
  action,
  labelStyle,
  size,
  name,
  data,
}: LabeledActionProps): ReactElement {
  const { label, icon, description, disabled, pressed, pending, choice, onInvoke } = action;
  // The `Select`'s open state is CONTROLLED so that the escape-layer claim can actually close it —
  // an uncontrolled AntD `Select` can only be closed by gestures it owns.
  const [selectOpen, setSelectOpen] = useState(false);
  const disposeEscape = useRef<(() => void) | undefined>(undefined);
  // The owner is told on unmount only if this list was actually open. Notifying unconditionally
  // would cancel a request a DIFFERENT copy of the same action has in flight — the loader is keyed
  // by surface, not by component instance.
  const notifyClose = useRef<(() => void) | undefined>(undefined);
  // §7's disable CLOSES the list. Controlling `open` made that this component's job: an uncontrolled
  // `Select` at least had AntD's own behaviour to fall back on, and a list left open over a dead
  // control is the exact shape this MR removed from the row-inline surface.
  //
  // Split deliberately: the STATE moves during render (React's sanctioned "a prop changed, drop the
  // state derived from it"), and the refs and the notification move in an effect. Doing the whole
  // thing during render reads refs there, which the compiler lint rejects — correctly, since a ref
  // touched during render is a mutation it cannot see.
  const [wasDisabled, setWasDisabled] = useState(disabled);
  const [closedByDisable, setClosedByDisable] = useState(false);
  if (wasDisabled !== disabled) {
    setWasDisabled(disabled);
    if (disabled === true && selectOpen) {
      setSelectOpen(false);
      setClosedByDisable(true);
    } else if (disabled !== true) {
      setClosedByDisable(false); // re-enabled: the next disable is a fresh one
    }
  }
  // ONE drain, used by every close path: the Escape claim, AntD's own dismissal, §7's disable, and
  // unmount. Two properties come from that, and both were wrong when each path notified for itself:
  //
  //  - the owner is told with the callback that was owed AT OPEN, not whichever closure the current
  //    render holds. `onClose` is rebuilt every render, so a late notification could cancel a
  //    question other than the one this list actually asked;
  //  - the notification is ONCE. A second path arriving after the first — AntD emitting
  //    `onOpenChange(false)` in the same gesture the Escape claim already handled — finds nothing
  //    owed and stays quiet.
  const closeOwed = useCallback(() => {
    disposeEscape.current?.();
    disposeEscape.current = undefined;
    const notify = notifyClose.current;
    notifyClose.current = undefined;
    notify?.();
  }, []);
  // LAYOUT, not passive: between the render-time close and a passive effect the control is disabled
  // and its list gone while its Escape layer is still on the stack — an Escape landing in that
  // window would be claimed by a dismissable that no longer exists.
  useLayoutEffect(() => {
    if (!closedByDisable) {
      return;
    }
    closeOwed();
  }, [closedByDisable, closeOwed]);
  // A control unmounted while its list is open (a menu dismissing around it, a cell recycled) would
  // otherwise leave its claim on the stack — and a layer that never disposes swallows every later
  // Escape, which is worse than the bug the stack fixes.
  // Unmounted with the list open — a menu dismissing around this control, a recycled cell — is a
  // close no gesture reports. Without this the request outlives the control and its reply lands on
  // nothing, which is the defect the submenu next door already had.
  useLayoutEffect(
    () => () => {
      closeOwed();
    },
    [closeOwed]
  );
  const resolvedIcon =
    labelStyle === 'icon' || labelStyle === 'both' ? resolveIcon(icon) : undefined;
  // Text shows when the container asks for it, or whenever there's no icon to carry the affordance —
  // never leave a button with neither icon nor text.
  const showText = labelStyle === 'text' || labelStyle === 'both' || resolvedIcon === undefined;
  const tooltip = description ?? (showText ? undefined : label);

  const button = (
    <Button
      size={size}
      // Soft-disabled while pending (see `pending`): the native attribute would blur a focused
      // control and eject a keyboard user from the grid mid-toggle.
      disabled={disabled === true && pending !== true}
      icon={resolvedIcon}
      aria-label={showText ? undefined : label}
      {...(pressed === undefined ? {} : { 'aria-pressed': pressed })}
      {...(pending === true ? { 'aria-busy': true, 'aria-disabled': disabled === true } : {})}
      {...data}
      data-action={name}
      data-label-style={labelStyle}
      {...(pressed === undefined ? {} : { 'data-pressed': String(pressed) })}
      {...(pending === true ? { 'data-pending': 'true' } : {})}
      // Refusal lives HERE, not only in the callers. A soft-disabled button still fires click and
      // Enter/Space — a native one does not — so a model that says "not actionable" has to be obeyed
      // by the primitive, or every future caller has to remember to check it.
      onClick={() => {
        if (disabled !== true) {
          onInvoke();
        }
      }}
    >
      {showText ? label : null}
    </Button>
  );

  // A DROPDOWN is a picker, not a button (ADR-0029 §3). It renders through the same model and the same
  // tooltip wrapper, so it inherits label/description/disabled semantics rather than restating them —
  // but it is a different element, because a button that opens a list is not what `aria-pressed`,
  // `onClick` or a bare `<Button>` describe.
  const control = choice ? (
    <Select
      size={size === 'large' ? 'large' : 'small'}
      disabled={disabled}
      aria-label={label}
      // `?? null`, and it is load-bearing. AntD reads `value === undefined` as "uncontrolled" and
      // then keeps its OWN selection, so picking the same option twice fires no `onChange` at all —
      // an action dropdown is a command list, and re-issuing the same command silently did nothing.
      // `null` is the explicit "controlled, and empty", which is what every action dropdown wants:
      // no surface sets `choice.value` (there is no state source for one), and a command list should
      // not sit there displaying the last command as though it were a setting.
      value={choice.value ?? null}
      loading={choice.busy === true}
      aria-busy={choice.busy === true}
      onOpenChange={(open: boolean) => {
        if (open) {
          choice.onOpen?.();
          notifyClose.current = choice.onClose;
          // This list can be open INSIDE an open menu — the 1.9 menu bar renders inline action
          // controls in the same `<nav>` its outside-mousedown test treats as "inside", so opening
          // this does not dismiss the bar menu. Without a claim, the bar's document-capture handler
          // takes Escape first and closes the menu along with this list.
          disposeEscape.current?.();
          disposeEscape.current = pushEscapeLayer(() => {
            // `claimEscape` has already POPPED this layer, so `closeOwed`'s disposal is a no-op here
            // — but it is the drain that matters: AntD may still emit `onOpenChange(false)` for the
            // same gesture, and that path must then find nothing owed.
            closeOwed();
            setSelectOpen(false);
          });
        } else {
          closeOwed();
        }
        setSelectOpen(open);
      }}
      open={selectOpen}
      // §7: while in flight the list is one NON-SELECTABLE busy row — not the declared values as a
      // placeholder, because a list that changes under the user's cursor is worse than a bare one.
      notFoundContent={
        choice.busy === true ? <span data-dropdown-busy="">Loading…</span> : undefined
      }
      // A dropdown with no pick yet shows the LABEL, not an empty box: the affordance has to say what
      // it does before it says what it holds.
      placeholder={label}
      options={[
        ...choice.values.map((option) => ({
          value: option.value,
          label: option.label,
          ...(option.disabled === true ? { disabled: true } : {}),
          // AntD has no divider inside an option list, and this package ships no stylesheet a class
          // could hang a rule on — so the separator is drawn with a real inline style rather than a
          // hook that would silently draw nothing.
          ...(option.separatorBefore === true
            ? { style: { borderTop: '1px solid var(--sc-color-border, #ccc)' } }
            : {}),
        })),
        // A truncation notice has to be an OPTION, not `notFoundContent`: that only renders when the
        // list is empty, and a truncated list is by definition full. Disabled, so it is a statement
        // rather than a choice.
        ...(choice.truncatedNote === undefined
          ? []
          : [{ value: '\u0000truncated', label: choice.truncatedNote, disabled: true }]),
      ]}
      popupMatchSelectWidth={false}
      // `{...data}` FIRST, then the fixed attributes — the same order the button branch uses, and
      // the order the prop contract documents. Reversed, a caller's `data` could overwrite
      // `data-action`, which is what tests and e2e select on.
      {...data}
      data-action={name}
      data-label-style={labelStyle}
      onChange={(value: string) => {
        choice.onSelect(value);
      }}
    />
  ) : (
    button
  );

  // Wrap in a neutral inline element so the tooltip target still receives hover/focus even when the
  // button is disabled (a disabled native button emits no pointer events, and AntD's icon-only affordance
  // relies on its tooltip to stay discoverable).
  return tooltip !== undefined ? (
    <Tooltip
      title={tooltip}
      // SHIFT it fully inside the window, don't just flip it (#169). AntD's default adjustment does
      // act near an edge — on the topbar's last control it flipped top→bottom and slid ~41px left —
      // and still left the tooltip 3px past the right edge. Three pixels of a decorative popup made
      // the DOCUMENT horizontally scrollable, and in Safari that cascades: the horizontal scrollbar
      // takes height, the 100%-height page then overflows vertically, the vertical scrollbar takes
      // width, and the right-justified topbar cluster moves out from under the pointer reaching for
      // it. Every icon-only affordance has one of these tooltips, so the last control in ANY
      // right-aligned strip meets this; it belongs here rather than at the call sites that happen to
      // sit near an edge today.
      align={{ overflow: { adjustX: true, adjustY: true, shiftX: true, shiftY: true } }}
    >
      <span style={{ display: 'inline-flex' }}>{control}</span>
    </Tooltip>
  ) : (
    control
  );
}
