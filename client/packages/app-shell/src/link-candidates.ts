/**
 * Naming the panels a link control can point at (ADR-0031).
 *
 * The window picker (#119) could name a window by the SET of panels in it, which is discriminating.
 * A panel has only its own title, which is not: the same catalog panel open in three windows yields
 * three identical `Prices` rows, and the read-back on the sink ("follows: Prices") has the same
 * defect. So a candidate is titled, and then disambiguated by where it lives — but only when it
 * needs to be, because a suffix on every row is noise in the common case where every candidate is
 * in the window the user is looking at.
 */

/** One window's panels, as the live registry mirror reports them. */
export interface WindowPanels {
  /** The window's saved key; the requesting window passes its own so its panels read as local. */
  savedKey: string;
  /** True for the window the control was invoked from. */
  local: boolean;
  /** `panelId → instanceId` for the panels that have an identity (ADR-0031 mints one per open panel). */
  instances: Record<string, string | undefined>;
}

/** A pickable source, ready to render. */
export interface LinkCandidate {
  /** The instance id an edge will name. */
  value: string;
  /** Panel title, disambiguated by window when the same title appears in more than one. */
  label: string;
  /** Set when the candidate can be picked but would do nothing, with the reason to show. */
  disabledReason?: string;
}

/**
 * Why following this source would do nothing, or undefined when it would do something (ADR-0032).
 *
 * The INTERSECTION of what the source emits with what the sink consumes, replacing the old
 * `emits: boolean`. That boolean could not survive framework panel events: read as "declared emits"
 * it disables every plain table, so a sink that consumes panel events — the event log — can follow
 * NOTHING it exists to observe; read as "emits anything" it is true of every table, so it stops
 * discriminating at all and a chart that consumes only `fdc3.instrument` happily offers a source
 * that will never speak to it.
 *
 * Exported because the pick refusal must reach the same verdict as the list. Two spellings of "can
 * this source help this sink" is how a candidate reads disabled in one surface and links in the other.
 */
export function inertReasonFor(
  emits: ReadonlySet<string>,
  sinkConsumes: ReadonlySet<string>
): string | undefined {
  if (emits.size === 0) {
    return 'emits nothing to follow';
  }
  for (const type of emits) {
    if (sinkConsumes.has(type)) {
      return undefined;
    }
  }
  // Distinguished from "emits nothing" on purpose: the two are different problems for the user. One
  // says the source is silent; this says the pair does not speak the same language, which is a fact
  // about the SINK as much as the source.
  return 'emits nothing this panel consumes';
}

/**
 * Build the candidate list for one sink.
 *
 * Excluded: the sink itself (a panel following itself receives nothing — origin exclusion — and
 * would read as broken), and the sources it already follows. Everything else is offered, INCLUDING
 * panels that cannot emit: an inert candidate is listed **disabled with the reason** rather than
 * dropped, because a panel the user can see, absent from the list with no explanation, is worse than
 * one that says why it would not help.
 */
export function linkCandidates(
  windows: readonly WindowPanels[],
  options: {
    /** The sink's own instance id, so it cannot be offered itself. */
    ownInstanceId: string | undefined;
    /** Instances the sink already follows. */
    existingSources: readonly string[];
    /** Panel title, or undefined when the app no longer declares that panel. */
    titleOf: (panelId: string) => string | undefined;
    /**
     * The context types a panel EMITS — its declared `emits`, plus the framework panel-event types
     * for a panel with at least one table view (ADR-0032).
     */
    emitsTypes: (panelId: string) => ReadonlySet<string>;
    /** The context types the SINK consumes. A candidate emitting none of them is listed disabled. */
    sinkConsumes: ReadonlySet<string>;
    /** A human name for a window, used only when a title needs disambiguating. */
    windowLabel: (savedKey: string) => string;
  }
): LinkCandidate[] {
  const already = new Set(options.existingSources);
  const rows: {
    value: string;
    title: string;
    savedKey: string;
    local: boolean;
    /** Why this candidate cannot help, or undefined when it can. */
    inertReason: string | undefined;
  }[] = [];
  for (const window of windows) {
    for (const [panelId, instanceId] of Object.entries(window.instances)) {
      if (instanceId === undefined || instanceId === options.ownInstanceId) {
        continue;
      }
      if (already.has(instanceId)) {
        continue; // already followed: offering it again would be a no-op the user cannot see
      }
      const title = options.titleOf(panelId);
      if (title === undefined) {
        // A panel the app no longer declares. An id is not a name (the same rule the window picker
        // applies), and there is nothing else to call it, so it is not offered.
        continue;
      }
      rows.push({
        value: instanceId,
        title,
        savedKey: window.savedKey,
        local: window.local,
        inertReason: inertReasonFor(options.emitsTypes(panelId), options.sinkConsumes),
      });
    }
  }

  // Disambiguate only where a title actually repeats. A window suffix on every row would be noise in
  // the common case — one window, all titles distinct — and the local window is never suffixed: it
  // is where the user already is, so "here" needs no name.
  const titleCounts = new Map<string, number>();
  for (const row of rows) {
    titleCounts.set(row.title, (titleCounts.get(row.title) ?? 0) + 1);
  }

  return rows
    .map((row) => {
      const ambiguous = (titleCounts.get(row.title) ?? 0) > 1;
      const label =
        ambiguous && !row.local ? `${row.title} — ${options.windowLabel(row.savedKey)}` : row.title;
      return {
        value: row.value,
        label,
        ...(row.inertReason === undefined ? {} : { disabledReason: row.inertReason }),
      };
    })
    .sort((a, b) => a.label.localeCompare(b.label));
}
