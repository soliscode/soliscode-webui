/**
 * The imperative twin of {@link LabeledAction} — one affordance rendered as DOM, for hosts that are not
 * React trees (ADR-0029 §2 amendment, #148 slice 1b-1a).
 *
 * The grid renders inline row affordances into pooled cells it updates in place, per frame. React
 * portals were rejected for exactly that reason, so the control has to be built and updated
 * imperatively — but it must not become a *second* opinion about what an action looks like.
 *
 * So the **model is shared and only the rendering differs**: both consume a `LabeledActionModel`, which
 * is what `presentAction` already produces, and both resolve the icon from the same path data. The two
 * can still differ in markup, and do; what they cannot do is disagree about which glyph a toggle shows,
 * whether a disabled action is disabled, or what its accessible name is.
 */
import { openChoicePopup, type ClosePopup } from './choice-popup.js';
import { iconElement } from './icon-registry.js';
import type { LabeledActionModel, LabelStyle } from './labeled-action.js';

/** A rendered affordance, updated in place for the lifetime of its pooled cell. */
export interface InlineAffordance {
  readonly el: HTMLButtonElement;
  /** Re-render from a new model. The element identity never changes — the cell is never rebuilt. */
  update(model: LabeledActionModel, labelStyle: LabelStyle): void;
  /**
   * Dismiss an open dropdown list without disposing the control.
   *
   * The caller has to be able to say "the subject under this affordance just changed" — a pooled cell
   * is released and rebound to a DIFFERENT row while its element, and any list hanging off it,
   * survive. A list left open would then be picked against a row it was never opened over, which is
   * the recycling defect this whole surface is built to avoid, in dropdown form.
   */
  closePopup(): void;
  dispose(): void;
}

/**
 * Build an affordance button. The caller owns placement; this owns the button's content and state.
 *
 * `tabIndex = -1` from birth: the grid is a single tab stop and owns focus entirely (grid.md, *Inline
 * row affordances, and how focus works*). A control that arrived tabbable would put every affordance of
 * every visible row into the page tab sequence, which is the failure that contract exists to prevent.
 */
export function createInlineAffordance(): InlineAffordance {
  const el = document.createElement('button');
  el.type = 'button';
  el.className = 'sc-inline-affordance';
  el.tabIndex = -1;
  let onInvoke: (() => void) | undefined;
  let actionable = true;
  let choice: LabeledActionModel['choice'];
  let closePopup: ClosePopup | undefined;
  // Refusal lives HERE, not only in the callers. While pending the button is only ARIA-disabled (see
  // below), so it still fires click and Enter/Space — a native disabled one does not.
  const handleClick = (): void => {
    if (!actionable) {
      return;
    }
    if (choice) {
      // A dropdown has no "the action" to invoke without a value, so the click OPENS rather than
      // invokes — and a second click on an open list closes it, which is what a picker does.
      if (closePopup) {
        closePopup();
        closePopup = undefined;
        // No `onClose` here: `closePopup` routes through the popup's own `close`, which notifies.
        // Calling it again would be harmless (cancel is idempotent) and misleading about who owns it.
        return;
      }
      const current = choice;
      // OPEN first, then ask (ADR-0029 §7, #152). `onOpen` redraws synchronously so the busy row can
      // appear, and that redraw rebuilds an open popup — but only if it can see one. Asking first
      // left `closePopup` unset when the redraw ran, so the rebuild was skipped and the
      // declared-value list opened right after it: the exact defect this issue is.
      closePopup = openChoicePopup(el, {
        ...current,
        onSelect: (value) => {
          closePopup = undefined;
          current.onSelect(value);
        },
      });
      current.onOpen?.();
      return;
    }
    onInvoke?.();
  };
  el.addEventListener('click', handleClick);

  const iconHost = document.createElement('span');
  iconHost.className = 'sc-inline-affordance-icon';
  const textHost = document.createElement('span');
  textHost.className = 'sc-inline-affordance-label';
  el.append(iconHost, textHost);

  let renderedIcon: string | undefined;

  return {
    el,
    update(model, labelStyle) {
      onInvoke = model.onInvoke;
      // An OPEN list has to be rebuilt when its values change, not just the button behind it. The
      // popup is imperative DOM built from the model as it was at open, so a reply landing while the
      // user is looking at the list would otherwise leave them reading — and picking from — the
      // declared values it opened with. This is what turns §7's busy row into the answer.
      const before = choice;
      choice = model.choice;
      // §7: an error, a timeout or an empty answer disables the control, and "the popup closes, focus
      // returns to the trigger". Rebuilding instead REOPENED an empty list over a control that had
      // just been disabled — and a disabled trigger cannot be clicked to close it, so the only exit
      // was an outside click, with focus already gone to `document.body`.
      //
      // The rule lives here rather than in each owner: any surface that disables a control while its
      // list is open needs it, and the owners are exactly the places that keep forgetting.
      if (model.disabled === true && closePopup !== undefined) {
        closePopup({ restoreFocus: true });
        closePopup = undefined;
      } else if (closePopup !== undefined && before !== undefined && choice !== undefined) {
        const values = choice.values;
        // By CONTENT, not identity. This read as a value comparison while `values` was a list of
        // strings; an option is an object now (#119), and every producer allocates fresh ones each
        // render — so identity would report "changed" on every redraw and silently rebuild an OPEN
        // popup, resetting the roving index under the user's cursor on any streaming delta. The
        // exact failure the silent-rebuild machinery below exists to keep rare.
        const changed =
          before.values.length !== values.length ||
          before.values.some((option, i) => {
            const next = values[i];
            return (
              next === undefined ||
              option.value !== next.value ||
              option.label !== next.label ||
              option.separatorBefore !== next.separatorBefore
            );
          }) ||
          before.busy !== choice.busy;
        if (changed) {
          const opened = choice;
          // SILENT: a rebuild is not a dismissal. Notifying here cancelled the very request whose
          // reply caused the rebuild — `onOpen` asks, the synchronous redraw sees `busy` change,
          // this closes, `close` notifies, the owner cancels, and the answer is dropped. Two
          // separate fixes, each right alone, wrong together.
          closePopup({ silent: true });
          closePopup = openChoicePopup(el, {
            ...opened,
            onSelect: (value) => {
              closePopup = undefined;
              opened.onSelect(value);
            },
          });
        }
      }
      actionable = model.disabled !== true;
      // `choice` present ⇒ a dropdown, and the button must SAY so: without these a screen reader
      // announces a plain button that mysteriously moves focus into a list.
      if (choice) {
        el.setAttribute('aria-haspopup', 'listbox');
        if (!el.hasAttribute('aria-expanded')) {
          el.setAttribute('aria-expanded', 'false');
        }
      } else {
        el.removeAttribute('aria-haspopup');
        el.removeAttribute('aria-expanded');
      }
      // Soft-disabled while PENDING, natively disabled otherwise. Disabling the focused element blurs
      // it, and the grid reads that blur as "focus left the action cell" — so a keyboard user who
      // activates an inline toggle would be ejected from cell-interaction mode by their own click.
      // Unavailable-but-focusable is exactly what `aria-disabled` is for (ADR-0029 §2; grid.md,
      // *Inline row affordances, and how focus works*). jsdom does not blur on disable, so this is
      // pinned by asserting the attributes rather than the focus it protects.
      el.disabled = model.disabled === true && model.pending !== true;

      // `pressed` present ⇒ a toggle. Absent must stay ABSENT: a button reporting aria-pressed="false"
      // tells a screen reader it is an unpressed toggle, which is a different control (labeled-action.tsx
      // makes the same distinction, for the same reason).
      if (model.pressed === undefined) {
        el.removeAttribute('aria-pressed');
        el.removeAttribute('data-pressed');
      } else {
        el.setAttribute('aria-pressed', String(model.pressed));
        el.setAttribute('data-pressed', String(model.pressed));
      }
      // In-flight (ADR-0029 §2): announced, and left showing the OLD state. The React twin does the
      // same — a state one renderer knows about and the other does not is the drift the shared model
      // exists to prevent, which is why they landed together.
      // A DROPDOWN's in-flight state lives on the choice, not on `pending` (which is the toggle's
      // bound-submit state). Reading only `pending` left the one surface that opens a popup silently
      // waiting: no busy row until this MR, and no announcement on the trigger at all.
      if (model.pending === true || choice?.busy === true) {
        el.setAttribute('aria-busy', 'true');
        // `data-pending` is the TOGGLE's optimistic-state hook, and a dropdown awaiting its options
        // is not in that state — it styles and tests differently.
        if (model.pending === true) {
          el.setAttribute('data-pending', 'true');
        }
        el.setAttribute('aria-disabled', String(model.disabled === true));
      } else {
        el.removeAttribute('aria-busy');
        el.removeAttribute('data-pending');
        el.removeAttribute('aria-disabled');
      }

      const wantIcon = labelStyle === 'icon' || labelStyle === 'both';
      // Keyed on the ref so a per-frame update does not rebuild an unchanged SVG — the cell is hot.
      const iconKey = wantIcon ? refKey(model.icon) : undefined;
      if (iconKey !== renderedIcon) {
        iconHost.replaceChildren();
        const icon = wantIcon ? iconElement(model.icon) : undefined;
        if (icon) {
          iconHost.appendChild(icon);
        }
        renderedIcon = iconKey;
      }
      const showText =
        labelStyle === 'text' || labelStyle === 'both' || iconHost.firstChild === null;
      textHost.textContent = showText ? model.label : '';
      // The accessible name is the label either way; the tooltip falls back to it only when the text is
      // hidden, so an icon-only affordance stays discoverable — the same rule LabeledAction applies.
      el.setAttribute('aria-label', model.label);
      const tooltip = model.description ?? (showText ? undefined : model.label);
      if (tooltip === undefined) {
        el.removeAttribute('title');
      } else {
        el.title = tooltip;
      }
    },
    closePopup() {
      closePopup?.(); // routes through `close`, which notifies `onClose` — see choice-popup.ts
      closePopup = undefined;
    },
    dispose() {
      // An open list outlives its cell otherwise: the popup is on `document.body`, so nothing else
      // would ever remove it, and it would keep pointing at a recycled anchor.
      closePopup?.(); // routes through `close`, which notifies `onClose` — see choice-popup.ts
      closePopup = undefined;
      el.removeEventListener('click', handleClick);
      el.remove();
    },
  };
}

/** A stable key for an icon ref, so an unchanged icon is not rebuilt on every frame. */
function refKey(ref: LabeledActionModel['icon']): string | undefined {
  if (ref === undefined) {
    return undefined;
  }
  return typeof ref === 'string' ? `n:${ref}` : `a:${ref.asset}`;
}
