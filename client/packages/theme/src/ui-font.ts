/**
 * The framework's UI font stack — ONE definition for every surface (#225).
 *
 * <p>Before this existed nothing set `font-family` on `html` or `body` in any app, so every element
 * that did not declare its own inherited the UA default: measured, `body`, the dockview tabs and
 * their titles, the tab bar, the group view, the panel header and the view toolbar all computed to
 * `Times`, while the grid and the statusbar computed to `system-ui` because they each hardcoded it.
 * `system-ui, sans-serif` appeared at eleven sites in seven files — a rule asserted everywhere and
 * established nowhere.
 *
 * It is NOT a theme token. A font family varies by neither the colour nor the density axis, and
 * ADR-0017's partition ("axes never define the same token", rejected at publish/save) forces a token
 * onto exactly one of them — where, per #134's argument for dock sizing, it would be frozen into every
 * saved user theme of that axis. {@link ThemeEngine} therefore writes it as a STANDARD CSS property,
 * the way `color-scheme` rides along with the tokens (#116). One verified consequence: `mergeTokens`
 * is unchanged, so the server's bundled `/theme/token-base-v1.json` needs no regeneration and publish
 * validation is untouched.
 *
 * The stack is AntD's own, with two deliberate differences:
 *
 *   - **`system-ui` is unquoted and first.** AntD's token spells it `"system-ui"`, and a quoted name
 *     is a FAMILY NAME, not the CSS-wide generic — so AntD's entry never resolves to the platform UI
 *     font and leans on `-apple-system`/`Segoe UI` instead. Unquoted, this picks the right face on
 *     every platform including the ones the rest of the list does not name.
 *   - The emoji families are KEPT. They are why a glyph like U+1F517 renders in colour, which this
 *     codebase already reasons about (`panel-tab.tsx` picks a chain-less glyph to stay monochrome) —
 *     dropping them would change emoji rendering inside every AntD control as a side effect of a
 *     font-family change.
 *
 * Fed to AntD's `fontFamily` as well, so the shell chrome, the grid and every AntD control agree
 * EXACTLY rather than approximately (they resolve to the same face on macOS today and can diverge
 * anywhere else).
 */
export const UI_FONT_FAMILY =
  'system-ui, -apple-system, "Segoe UI", Roboto, "Helvetica Neue", Arial, ' +
  '"Noto Sans", sans-serif, "Apple Color Emoji", "Segoe UI Emoji", "Segoe UI Symbol", ' +
  '"Noto Color Emoji"';
