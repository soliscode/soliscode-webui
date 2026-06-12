# Text/Code Editors

**Phase:** Phase 2

## Summary

An editor component (Monaco) provides text/code viewing and editing as a panel type. Editor-backed
views bind content to a table cell or query result and save through the command flow. Scope per
[../system/02-scope-and-phases.md](../system/02-scope-and-phases.md).

## User stories

- As an operator, I view a job's config (YAML) in a panel with syntax highlighting.
- As a power user, I edit a stored script and save it; the save is a command with the usual
  ack/reject lifecycle.

## Functional behavior

- T1. `panelType: "editor"` hosts a Monaco editor in a Panel; standard panel header and status
  strip apply ([layout-and-windowing.md](layout-and-windowing.md) T5).
- T2. Content binding: view config names the content source — a `QUERY` (one-shot fetch) or a
  subscribed single-record field; subscribed content shows an "updated on server" banner with a
  diff/reload choice rather than overwriting local edits.
- T3. Language modes: view config sets `language` (json, yaml, sql, javascript, plaintext, …);
  Monaco's standard highlighting, bracket matching, find/replace apply. Editor colors derive
  from the active color theme (Monaco theme generated from tokens).
- T4. Read-only vs editable per view config and user roles; read-only is the default.
- T5. **Save-as-command**: saving sends the view-configured command with the content as a param;
  lifecycle UX (sent/acked/result/reject/timeout) per [forms.md](forms.md) T7–T10, with reject
  messages shown in the editor's status area. Dirty state marks the tab; closing dirty prompts.
- T6. View state persists cursor/scroll position and folding; content drafts are not persisted
  unless the view declares it.
- T7. Loaded lazily: Monaco bundles load on first editor-panel open, never in the base shell
  bundle (protects L7 and R1 for non-editor users).

## Non-functional notes

- L5 (save ack/reject visibility), L3 (editor input is local; no data-plane involvement),
  R1 (lazy chunk, single shared Monaco instance services per-window editors), Q1 (Monaco is MIT).

## Metadata/config surface

Editor view config per [../system/07-metadata-schema.md](../system/07-metadata-schema.md):
content binding (query/table+field ref), `language`, `readOnly`, save command ref + param
mapping, `requiredRoles`.

## Out of scope

- IDE features: IntelliSense against external schemas, debugging, multi-file projects.
- Collaborative editing (out of scope project-wide).
- MVP delivery — this entire feature is Phase 2.
