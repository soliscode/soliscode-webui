/**
 * A form that edits one row (metadataVersion 1.34, ADR-0055 D7): the record view's one-row subscription,
 * state machine and param controls, presented as the command's form instead of a label/value list.
 *
 * The form loads ONCE per scope and never overwrites a value. A row change it does not already match shows
 * "changed since it was loaded" with Reload, whether or not anything was edited, so nobody submits values
 * they did not see. The one exception is the form's own success: it re-baselines to the row as of the
 * result and then follows the row until the next edit, so an amend landing late, or a value the servicer
 * normalised, does not warn about itself. A deleted row disables submit; a re-scope remounts the form.
 */
import {
  CommandForm,
  compareDecimal,
  fromCommandValue,
  type CommandDefinition,
  type FieldDeclaration,
  type FormNotice,
} from '@soliscode/components';
import type {
  CommandValue,
  ConnectionClient,
  FrameScheduler,
  PanelRow,
} from '@soliscode/connection';
import type { CommandHandle, CommandTracker } from '@soliscode/data';
import { Alert, Button } from 'antd';
import { useEffect, useMemo, useRef, useState, type ReactElement } from 'react';

import type { ViewModel } from './interpreter.js';
import type { ParamSink } from './link-coordinator.js';
import type { MountedView, PanelHost, ViewAdoptResult } from './panel-host.js';
import type { ParamControlsHost } from './param-controls.js';
import type { MountPortal } from './portal-mount.js';
import { mountRecordView, type RecordState } from './record-view.js';

type Wire = Readonly<Record<string, CommandValue>>;

// The field contract's own decimal form (field-contract.ts DECIMAL_RE), and not ReDoS-able for the reason
// given there: `\d` and `\.` are disjoint, so no input has two ways to match a prefix.
// eslint-disable-next-line security/detect-unsafe-regex
const DECIMAL_CELL = /^-?\d+(\.\d+)?$/;

/** What a cell loads as: an exact wire value, or why it cannot be loaded. */
type Loaded = { value: CommandValue } | { tooLarge: true } | { mismatch: true };

/**
 * A row cell as the param's wire value (ADR-0055 D7). The row store decodes int64 and timestamp cells to
 * numbers (`worker-core.ts`), so one past 2^53 is already rounded: it is not loaded, since a rounded id or
 * time is a wrong value that looks right.
 */
export function cellToWire(type: string, cell: unknown): Loaded {
  switch (type) {
    case 'string':
    case 'enum':
      return typeof cell === 'string' ? { value: { t: type, v: cell } } : { mismatch: true };
    case 'int64':
    case 'timestamp':
      if (typeof cell !== 'number' || !Number.isInteger(cell)) {
        return { mismatch: true };
      }
      return Number.isSafeInteger(cell)
        ? { value: { t: type, v: BigInt(cell) } }
        : { tooLarge: true };
    case 'decimal':
      return typeof cell === 'string' && DECIMAL_CELL.test(cell)
        ? { value: { t: 'decimal', v: cell } }
        : { mismatch: true };
    case 'float64':
      return typeof cell === 'number' ? { value: { t: 'float64', v: cell } } : { mismatch: true };
    case 'bool':
      return typeof cell === 'boolean' ? { value: { t: 'bool', v: cell } } : { mismatch: true };
    default:
      return { mismatch: true };
  }
}

/** Exact equality of two wire values (D7): bigint, the decimal comparison, and NaN equal to NaN. */
export function wireEquals(a: CommandValue | undefined, b: CommandValue | undefined): boolean {
  if (a === undefined || b === undefined) {
    return a === b;
  }
  if (a.t !== b.t) {
    return false;
  }
  if (a.t === 'decimal' && b.t === 'decimal') {
    return compareDecimal(a.v, b.v) === 0;
  }
  if (a.t === 'float64' && b.t === 'float64') {
    return a.v === b.v || (Number.isNaN(a.v) && Number.isNaN(b.v));
  }
  return a.v === b.v;
}

/**
 * An identity param's value from the scope string, decoded with the rules the server's scope filter uses
 * (`RowFilters`: trimmed; an int64 may carry a sign; a bool is case-insensitive). Never a different row: a
 * scope the client cannot decode (one only Java parses, such as `1e3` for a source-param int64, or `+1.5` for a
 * decimal the field contract refuses) is underivable and blocks submit. Exact: the scope, never the cell.
 */
function scopeToWire(type: string, raw: string): CommandValue | undefined {
  const text = raw.trim();
  if (type === 'int64' || type === 'timestamp') {
    return /^[+-]?\d+$/.test(text) ? { t: type, v: BigInt(text) } : undefined;
  }
  if (type === 'decimal') {
    // The field contract's own form: a scope it would refuse could only show an error the user cannot fix.
    return DECIMAL_CELL.test(text) ? { t: 'decimal', v: text } : undefined;
  }
  if (type === 'bool') {
    const lower = text.toLowerCase();
    return lower === 'true' || lower === 'false' ? { t: 'bool', v: lower === 'true' } : undefined;
  }
  if (type === 'float64') {
    const n = Number(text);
    return text !== '' && Number.isFinite(n) ? { t: 'float64', v: n } : undefined;
  }
  return type === 'string' || type === 'enum' ? { t: type, v: raw } : undefined;
}

interface RowFrame {
  readonly state: RecordState;
  readonly row: PanelRow | undefined;
  readonly refusal: string;
  readonly scope: Readonly<Record<string, string>>;
  readonly generation: number;
}

interface RowEditProps {
  readonly frame: RowFrame;
  readonly view: ViewModel;
  readonly command: CommandDefinition;
  readonly tracker: CommandTracker;
  readonly host: PanelHost | undefined;
  /** The panel is badged for reload: its binding no longer matches the command the server validates (D9). */
  readonly stale: boolean;
}

/** What the row says now, for every mapped param that can be loaded exactly. */
function rowWire(
  view: ViewModel,
  command: CommandDefinition,
  row: PanelRow,
  identity: Identity
): {
  wire: Record<string, CommandValue>;
  tooLarge: string[];
  cleared: string[];
  keyMismatch: string[];
} {
  const types = new Map(command.params.map((p) => [p.id, p.type]));
  const wire: Record<string, CommandValue> = { ...identity.wire };
  const tooLarge: string[] = [];
  const cleared: string[] = [];
  const keyMismatch: string[] = [];
  for (const [param, column] of Object.entries(view.form?.load ?? {})) {
    if (identity.params.has(param)) {
      // The identity comes from the scope (exact), never the cell. But the CELL says what type the key
      // really is: on a virtual table publish could not check it, and a string key "001" read as an int64
      // param would send 1, naming another row. A key whose cell is not the param's type blocks submit.
      if ('mismatch' in cellToWire(types.get(param) ?? '', row.fields[column])) {
        keyMismatch.push(param);
      }
      continue;
    }
    const loaded = cellToWire(types.get(param) ?? '', row.fields[column]);
    if ('value' in loaded) {
      wire[param] = loaded.value;
    } else if ('tooLarge' in loaded) {
      tooLarge.push(param);
    } else {
      // Not convertible (possible only on a virtual table): left EMPTY, never at the param's default,
      // which an untouched form would otherwise send as if it came from the row.
      cleared.push(param);
      if (row.fields[column] !== undefined) {
        console.warn(
          `[forms] column '${column}' does not load as param '${param}'; leaving it empty`
        );
      }
    }
  }
  return { wire, tooLarge, cleared, keyMismatch };
}

/** The row's identity (D7): every param loaded from a key column, and their values from the scope. */
interface Identity {
  /** Every key-loaded param: read-only whether or not its value could be derived. */
  readonly params: ReadonlySet<string>;
  /** Their exact values, from the scope. */
  readonly wire: Wire;
  /** Key-loaded params whose value the scope does not give: the form cannot name its row. */
  readonly underivable: readonly string[];
}

/** A wire record as a comparable string (a bigint keeps its digits): what changed is a value question. */
function signature(wire: Wire): string {
  return JSON.stringify(
    Object.entries(wire)
      .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
      .map(([k, v]) => [k, v.t, typeof v.v === 'bigint' ? `${v.v.toString()}n` : v.v])
  );
}

/** The identity params (D7): each loaded from a key column, valued from the scope, read-only. */
function identityOf(
  view: ViewModel,
  command: CommandDefinition,
  scope: Readonly<Record<string, string>>
): Identity {
  const keys = new Set(view.keyColumns ?? []);
  const types = new Map(command.params.map((p) => [p.id, p.type]));
  const params = new Set<string>();
  const wire: Record<string, CommandValue> = {};
  const underivable: string[] = [];
  for (const [param, column] of Object.entries(view.form?.load ?? {})) {
    if (!keys.has(column)) {
      continue;
    }
    params.add(param);
    const name = Object.entries(view.params ?? {}).find(([, p]) => p.scopes === column)?.[0];
    const text = name === undefined ? undefined : scope[name];
    const value = text === undefined ? undefined : scopeToWire(types.get(param) ?? '', text);
    if (value === undefined) {
      underivable.push(param);
    } else {
      wire[param] = value;
    }
  }
  return { params, wire, underivable };
}

/** One loaded scope's session: remounted per generation, so a re-scope discards edits (D7). */
export function RowEditSession({
  frame,
  view,
  command,
  tracker,
  host,
  stale,
}: RowEditProps): ReactElement {
  const identity = useMemo(
    () => identityOf(view, command, frame.scope),
    [view, command, frame.scope]
  );
  const current = frame.row === undefined ? undefined : rowWire(view, command, frame.row, identity);

  // The values loaded and sent until edited; replaced by a reload or by the form's own success.
  const [baseline, setBaseline] = useState<{
    wire: Record<string, CommandValue>;
    tooLarge: string[];
    cleared: string[];
    /**
     * Unmapped fields carried across a remount under keep, as the CONTROLS' values (drafts included: an
     * invalid value is not on the wire, and a cleared one is a key holding undefined), never as wire values.
     */
    unmapped: Readonly<Record<string, unknown>>;
    key: number;
  }>();
  const [formWire, setFormWire] = useState<Wire>({});
  const [formValues, setFormValues] = useState<Readonly<Record<string, unknown>>>({});
  const [edits, setEdits] = useState(0);
  const [inFlight, setInFlight] = useState(false);
  const [follow, setFollow] = useState(false);
  const [done, setDone] = useState(false);
  // What the row said when last seen, as a value: the store patches a row object IN PLACE
  // (PanelStore.apply), so an identity check would miss a delta to the same row.
  const [seenRow, setSeenRow] = useState<string | undefined>(undefined);
  // What the result's re-baseline reads: the row and the form AS OF THE RESULT, not as of the render the
  // submit closed over (a result arrives renders later).
  const latest = useRef({ current, formWire, formValues });
  useEffect(() => {
    latest.current = { current, formWire, formValues };
  });

  const load = (
    from: { wire: Record<string, CommandValue>; tooLarge: string[]; cleared: string[] },
    unmapped: Readonly<Record<string, unknown>>
  ): void => {
    setBaseline((prev) => ({
      wire: from.wire,
      tooLarge: from.tooLarge,
      cleared: from.cleared,
      unmapped,
      key: (prev?.key ?? 0) + 1,
    }));
    setFormWire(from.wire);
    setEdits(0);
  };

  // The first row of this scope loads the form (once); after the form's own success, a row change
  // reloads it while nothing has been edited. Decided during render, the derived-state pattern.
  const rowNow = current === undefined ? undefined : signature(current.wire);
  if (rowNow !== seenRow) {
    setSeenRow(rowNow);
    // Never while a command is in flight: a remount would hand the command off and show a form that is
    // not in flight, which could be submitted again.
    if (current !== undefined && (baseline === undefined || (follow && edits === 0 && !inFlight))) {
      load(current, baseline?.unmapped ?? {});
    }
  }

  // Stable per loaded baseline: the form re-decides its rules whenever `held` changes identity, and a new
  // object every render would loop through `onWire` back into this component.
  const held = useMemo(() => (baseline === undefined ? undefined : baseline.wire), [baseline]);
  const initialValues = useMemo(
    () =>
      held === undefined
        ? undefined
        : {
            // A mapped param that could not be loaded is left EMPTY, never at its declared default: the
            // "re-enter it" notice beside a default would read as a loaded value.
            ...Object.fromEntries(
              [
                ...(baseline?.tooLarge ?? []),
                ...(baseline?.cleared ?? []),
                // an underivable key shows empty, never a default that is not the row's id
                ...identity.underivable,
              ].map((p) => [p, undefined])
            ),
            ...Object.fromEntries(Object.entries(held).map(([p, v]) => [p, fromCommandValue(v)])),
            // the drafts carried under keep, as the user left them
            ...baseline?.unmapped,
          },
    [held, baseline, identity]
  );
  const readOnly = identity.params;

  if (baseline === undefined || held === undefined) {
    return <RowMessage frame={frame} />;
  }

  const mapped = Object.keys(view.form?.load ?? {});
  const conflict =
    !inFlight &&
    current !== undefined &&
    mapped.some(
      (p) =>
        baseline.wire[p] !== undefined &&
        current.wire[p] !== undefined &&
        !wireEquals(current.wire[p], baseline.wire[p]) &&
        !wireEquals(current.wire[p], formWire[p])
    );
  const deleted = frame.state === 'not-found';

  const unmappedOf = (values: Readonly<Record<string, unknown>>): Record<string, unknown> =>
    Object.fromEntries(Object.entries(values).filter(([p]) => !mapped.includes(p)));

  const reload = (): void => {
    if (current !== undefined) {
      setFollow(false);
      setDone(false);
      load(current, {}); // Reload is a first load: mapped from the row, the rest to defaults
    }
  };

  // Tracks the command in flight, so the notice is held while the form is read-only (D7).
  const watched = Object.assign(Object.create(tracker) as CommandTracker, {
    submit: (...args: Parameters<CommandTracker['submit']>): CommandHandle => {
      const [id, params, opts] = args;
      const handle = tracker.submit(id, params, opts);
      setInFlight(true);
      // onChange may fire a terminal at once, before the disposer is returned: hold it in an object.
      const sub: { off?: () => void; done: boolean } = { done: false };
      sub.off = handle.onChange((state) => {
        if (state.phase === 'result' || state.phase === 'reject' || state.phase === 'timeout') {
          setInFlight(false);
          sub.done = true;
          sub.off?.();
        }
      });
      if (sub.done) {
        sub.off();
      }
      return handle;
    },
  });

  const onSuccess = view.form?.onSuccess ?? 'keep';
  const notices = (
    <>
      {baseline.tooLarge.map((p) => (
        <Alert
          key={p}
          type="warning"
          showIcon
          title={`${titleOf(command, p)}: too large to load exactly; re-enter it.`}
        />
      ))}
      {conflict ? (
        <Alert
          type="warning"
          showIcon
          title="This row has changed since it was loaded."
          action={
            <Button size="small" onClick={reload}>
              Reload
            </Button>
          }
        />
      ) : null}
      {done && edits === 0 ? <Alert type="success" showIcon title="Done." /> : null}
    </>
  );

  return (
    <CommandForm
      key={baseline.key}
      command={command}
      tracker={watched}
      held={held}
      initialValues={initialValues}
      readOnly={readOnly}
      {...(view.form?.layout === undefined ? {} : { layout: view.form.layout })}
      {...(host?.notify === undefined ? {} : { notify: (n: FormNotice) => host.notify?.(n) })}
      onSuccess={onSuccess === 'close' ? 'close' : 'keep'}
      onClose={() => host?.requestClose?.()}
      onResult={() => {
        // Re-baseline to the row as of the result (D7): mapped params only; `keep` leaves the unmapped
        // as the user left them, `reset` returns them to their defaults.
        setDone(true);
        setFollow(true);
        const asOfResult = latest.current;
        const keep = onSuccess !== 'reset';
        load(
          asOfResult.current ?? {
            wire: baseline.wire,
            tooLarge: baseline.tooLarge,
            cleared: baseline.cleared,
          },
          // Under keep, the unmapped controls as the user left them: a draft, a cleared field (a key
          // holding undefined, so never back at its default) and a value hidden by a rule alike.
          keep ? unmappedOf(asOfResult.formValues) : {}
        );
      }}
      onWire={(wire, edited, values) => {
        setFormWire(wire);
        setFormValues(values);
        setEdits(edited.size);
        if (edited.size > 0) {
          setFollow(false); // the follow window ends at the first edit after a success
          setDone(false);
        }
      }}
      {...(stale
        ? { blocked: 'This form changed; reload it to submit.' }
        : identity.underivable.length > 0
          ? { blocked: `This form cannot name its row (${identity.underivable.join(', ')}).` }
          : (current?.keyMismatch.length ?? 0) > 0
            ? {
                blocked: `This form's key does not match its row's (${current?.keyMismatch.join(', ') ?? ''}).`,
              }
            : deleted
              ? { blocked: 'This row no longer exists.' }
              : frame.state === 'refused'
                ? { blocked: `This row is no longer available: ${frame.refusal}` }
                : frame.row === undefined
                  ? // e.g. a gap recovery re-resolving to loading: keep the edits, send nothing until the
                    // current subscription confirms the row exists (D7)
                    { blocked: 'Waiting for the row…' }
                  : {})}
      banner={notices}
    />
  );
}

function titleOf(command: CommandDefinition, id: string): string {
  return command.params.find((p: FieldDeclaration) => p.id === id)?.title ?? id;
}

/** What a form shows before its row has loaded: the record view's states, in its words. */
function RowMessage({ frame }: { frame: RowFrame }): ReactElement {
  const [title, detail] =
    frame.state === 'unset'
      ? ['Nothing selected', 'Link this panel to a list, or pick a value.']
      : frame.state === 'refused'
        ? ['Cannot edit this record', frame.refusal]
        : frame.state === 'not-found'
          ? ['No longer available', 'Nothing matches the selection any more.']
          : ['Loading…', ''];
  return (
    <div className="sc-record-empty" style={{ padding: 16, fontSize: 12 }}>
      <div style={{ fontWeight: 600, marginBottom: 4 }}>{title}</div>
      {detail === '' ? null : <div>{detail}</div>}
    </div>
  );
}

/**
 * Mount a row-editing form view. Returns the record view's handle, whose param sink the shell hands to
 * `wireViewLinking`, so a `parameter` reaction writes the scope the form edits (ADR-0033 §1).
 */
export function mountRowEditForm(
  container: HTMLElement,
  view: ViewModel,
  viewKey: string,
  deps: {
    connection: ConnectionClient;
    frames: FrameScheduler;
    tracker: CommandTracker;
    getCommand: (id: string) => CommandDefinition | undefined;
    mountPortal: MountPortal;
    host?: PanelHost;
    controls?: ParamControlsHost;
  }
): MountedView & { params: ParamSink } {
  let portal: ReturnType<MountPortal> | undefined;
  let stale = false;
  let last: RowFrame | undefined;
  // The definition the form renders: replaced in place by an additive update (readopt, D9).
  let current = view;
  const present = (frame: RowFrame): void => {
    last = frame;
    const command = deps.getCommand(current.command ?? '');
    portal?.render(
      command === undefined ? (
        <RowMessage
          frame={{ ...frame, state: 'refused', refusal: 'The form references an unknown command.' }}
        />
      ) : (
        <RowEditSession
          key={frame.generation}
          frame={frame}
          view={current}
          command={command}
          tracker={deps.tracker}
          host={deps.host}
          stale={stale}
        />
      )
    );
  };
  const mounted = mountRecordView(
    container,
    view,
    deps.connection,
    deps.frames,
    deps.host,
    deps.controls,
    {
      attach: (body) => {
        const portalHost = document.createElement('div');
        portalHost.className = 'sc-form-portal-host';
        portalHost.style.cssText = 'height:100%;min-height:0;overflow:auto';
        body.replaceChildren(portalHost);
        portal = deps.mountPortal(`${viewKey}#row-edit`, portalHost);
      },
      present,
      dispose: () => {
        portal?.dispose();
      },
    }
  );
  return {
    ...mounted,
    // Additive re-adoption (D9): a layout, onSuccess, or command change re-renders in place on the same
    // row; a change to which row the form edits is breaking, so it never reaches here.
    readopt: (next: ViewModel): ViewAdoptResult => {
      if (deps.getCommand(next.command ?? '') === undefined) {
        return 'needs-reload';
      }
      current = next;
      if (last !== undefined) {
        present(last);
      }
      return 'adopted';
    },
    stale: () => {
      stale = true;
      if (last !== undefined) {
        present(last);
      }
    },
  };
}
