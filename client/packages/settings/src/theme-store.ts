import type { ConnectionClient } from '@soliscode/connection';
import type { ThemeDefinition, ThemeStore } from '@soliscode/theme';

/**
 * A {@link ThemeStore} backed by the connection's owner-scoped WS_* resource CRUD (kind {@code theme})
 * → the server {@code ThemeRepository} (ADR-0017; theme-engine.md). It serializes a
 * {@link ThemeDefinition} to the resource document and mirrors the definition's id/name onto the
 * resource entry, so the engine's {@code loadUserThemes()} round-trips complete definitions. The
 * {@code (subject, appId)} tenancy is enforced server-side; this client never sees other users' themes.
 *
 * Lives in {@code @soliscode/settings} (which may import both {@code @soliscode/connection} and
 * {@code @soliscode/theme}) so {@code @soliscode/theme} stays connection-free (graph: theme = —).
 */
export function createConnectionThemeStore(
  connection: Pick<ConnectionClient, 'resources'>
): ThemeStore {
  const themes = connection.resources('theme');
  return {
    async list() {
      const entries = await themes.list();
      const out: ThemeDefinition[] = [];
      for (const entry of entries) {
        const parsed = parseTheme(entry.document, entry.id, entry.name);
        if (parsed) {
          out.push(parsed);
        }
      }
      return out;
    },
    async put(theme) {
      const stored = await themes.save(theme.id, theme.name ?? theme.id, JSON.stringify(theme));
      // A WS_* save resolves undefined when the server REJECTED it (resource cap, over-size, or a token
      // the #310 rule refuses, which the client checks first, so only a version mismatch reaches it). Surface
      // that as a rejection so ThemeEngine.saveTheme rolls back its optimistic apply + the editor
      // reports the failure — never report a phantom success that vanishes on the next load.
      if (!stored) {
        throw new Error(
          'theme save rejected by the server (resource limit, over-size or an invalid token)'
        );
      }
      return stored.id;
    },
    async delete(id) {
      await themes.remove(id);
    },
  };
}

/**
 * Parse a stored theme document back into a {@link ThemeDefinition}, taking id + name from the
 * (authoritative) resource entry. A corrupt/unrecognized document is skipped (returns null) rather than
 * crashing the boot — a malformed stored theme should never break the picker.
 */
function parseTheme(document: string, id: string, name: string): ThemeDefinition | null {
  let raw: unknown;
  try {
    raw = JSON.parse(document);
  } catch {
    return null;
  }
  if (typeof raw !== 'object' || raw === null) {
    return null;
  }
  const kind = (raw as { kind?: unknown }).kind;
  if (kind !== 'color' && kind !== 'density') {
    return null;
  }
  const definition = raw as ThemeDefinition;
  return { ...definition, id, name: name || definition.name };
}
