/**
 * The edge store (ADR-0031). The interesting cases are the ones where an edge lives somewhere other
 * than the panel you are acting on: a link is stored on the SINK and names the SOURCE, so "unlink
 * this panel" has to reach state this window may not even be able to write.
 */
import type { ConnectionClient } from '@soliscode/connection';
import { describe, expect, it, vi } from 'vitest';

import {
  channelForInstance,
  createPanelLinks,
  LINK_CUT_TTL_MS,
  parseLinkCut,
  parseLinkRelink,
} from './panel-links.js';
import type { PanelFramework } from './workspace-document.js';

function fakeConnection(windowId = 'w-self') {
  const join = vi.fn();
  const leave = vi.fn();
  const recordAction = vi.fn();
  const connection = {
    linkBus: { join, leave, broadcast: vi.fn(), onContext: () => () => undefined },
    recordAction,
    windowId: () => windowId,
  } as unknown as ConnectionClient;
  return { connection, join, leave, recordAction };
}

const framework = (entries: Record<string, PanelFramework> = {}): Map<string, PanelFramework> =>
  new Map(Object.entries(entries));

describe('createPanelLinks', () => {
  it('links: records the source, joins ITS channel, and audits', () => {
    const { connection, join, recordAction } = fakeConnection();
    const map = framework({ 'panel.chart': { instanceId: 'i-chart' } });
    const links = createPanelLinks(connection, map);

    links.link('panel.chart', 'i-watchlist');

    expect(map.get('panel.chart')?.linkSources).toEqual(['i-watchlist']);
    // The channel joined is the SOURCE's, not the sink's: a panel listens on the channels of the
    // panels it follows and broadcasts only on its own, which is what makes a mutual pair unable to
    // ping-pong at all rather than merely suppressed.
    expect(join).toHaveBeenCalledWith('panel.chart', channelForInstance('i-watchlist'));
    expect(recordAction).toHaveBeenCalledWith('panel.link', {
      panelId: 'panel.chart',
      detail: { source: 'i-watchlist' },
    });
  });

  it('links are a SET, in add order, and re-linking the same source is a no-op', () => {
    const { connection, join } = fakeConnection();
    const map = framework({ 'panel.blotter': { instanceId: 'i-blotter' } });
    const links = createPanelLinks(connection, map);

    links.link('panel.blotter', 'i-a');
    links.link('panel.blotter', 'i-b');
    links.link('panel.blotter', 'i-a');

    expect(links.sources('panel.blotter')).toEqual(['i-a', 'i-b']);
    expect(join).toHaveBeenCalledTimes(2); // the repeat joined nothing a second time
  });

  it('refuses to make a panel follow itself', () => {
    // Origin exclusion means such a link would deliver nothing, so it is not a harmless no-op — it
    // is a link the user drew, that renders as a link, and never does anything.
    const { connection, join } = fakeConnection();
    const map = framework({ 'panel.chart': { instanceId: 'i-chart' } });
    const links = createPanelLinks(connection, map);

    links.link('panel.chart', 'i-chart');

    expect(links.sources('panel.chart')).toEqual([]);
    expect(join).not.toHaveBeenCalled();
  });

  it('preserves the rest of the entry — identity and panel-scope settings', () => {
    // The entry is shared with panel settings (ADR-0028), so every write here is field-level: a
    // link and its removal must leave a user's overrides exactly where they were.
    const { connection } = fakeConnection();
    const map = framework({
      'panel.chart': { instanceId: 'i-chart', settings: { 'grid.density': 'compact' } },
    });
    const links = createPanelLinks(connection, map);

    links.link('panel.chart', 'i-w');
    links.unlinkAll('panel.chart');

    expect(map.get('panel.chart')).toEqual({
      instanceId: 'i-chart',
      settings: { 'grid.density': 'compact' },
    });
  });

  describe('unlinkAll', () => {
    it('cuts BOTH directions: what this panel follows, and what follows it', () => {
      // The half that is easy to miss is the second: those edges are stored on OTHER panels, so an
      // unlink that only cleared its own sources would leave the panel silently driving them.
      const { connection, leave } = fakeConnection();
      const map = framework({
        'panel.chart': { instanceId: 'i-chart', linkSources: ['i-watchlist'] },
        'panel.blotter': { instanceId: 'i-blotter', linkSources: ['i-chart', 'i-watchlist'] },
      });
      const links = createPanelLinks(connection, map);

      const cut = links.unlinkAll('panel.chart');

      expect(cut?.instanceId).toBe('i-chart');
      expect(map.get('panel.chart')?.linkSources).toBeUndefined();
      // The follower kept its OTHER source: unlinking one panel must not blank the rest.
      expect(map.get('panel.blotter')?.linkSources).toEqual(['i-watchlist']);
      expect(leave).toHaveBeenCalledWith('panel.chart', channelForInstance('i-watchlist'));
      expect(leave).toHaveBeenCalledWith('panel.blotter', channelForInstance('i-chart'));
    });

    it('cuts local followers itself rather than waiting for its own broadcast', () => {
      // `broadcastToWindows` excludes the sender, so a cut that relied on the round trip would work
      // across windows and do nothing in the window the user is looking at — which is the common
      // case for two panels the same person just linked.
      const { connection } = fakeConnection();
      const map = framework({
        'panel.chart': { instanceId: 'i-chart' },
        'panel.blotter': { instanceId: 'i-blotter', linkSources: ['i-chart'] },
      });
      const links = createPanelLinks(connection, map);

      links.unlinkAll('panel.chart');

      expect(map.get('panel.blotter')?.linkSources).toBeUndefined();
    });

    it('audits each cut edge, attributed to the window that asked', () => {
      // Whoever APPLIES an edge records it: the initiator cannot enumerate edges held by windows it
      // cannot see, so auditing there would silently omit exactly the cuts nobody is watching.
      const { connection, recordAction } = fakeConnection('w-initiator');
      const map = framework({
        // The subject FOLLOWS something as well as being followed, so both directions are in play.
        // With no sources of its own, the outbound audit simply could not arise — and it did not.
        'panel.chart': { instanceId: 'i-chart', linkSources: ['i-watchlist'] },
        'panel.blotter': { instanceId: 'i-blotter', linkSources: ['i-chart'] },
      });
      const links = createPanelLinks(connection, map);

      links.unlinkAll('panel.chart');

      // INBOUND: the follower's edge, applied by this window on the follower's behalf.
      expect(recordAction).toHaveBeenCalledWith('panel.unlink', {
        panelId: 'panel.blotter',
        detail: { source: 'i-chart', by: 'w-initiator' },
      });
      // OUTBOUND: the panel's own edge. Both are applied HERE, so both are recorded here — the trail
      // for "unlink this panel" has to say what it stopped following, not only who stopped following
      // it.
      expect(recordAction).toHaveBeenCalledWith('panel.unlink', {
        panelId: 'panel.chart',
        detail: { source: 'i-watchlist', by: 'w-initiator' },
      });
    });

    it('is undefined for a panel with no identity — there is nothing to cut', () => {
      const { connection } = fakeConnection();
      const links = createPanelLinks(connection, framework({ 'panel.x': {} }));
      expect(links.unlinkAll('panel.x')).toBeUndefined();
    });
  });

  describe('applyCut', () => {
    it("drops this window's edges naming the cut instance", () => {
      const { connection, leave } = fakeConnection();
      const map = framework({
        'panel.blotter': { instanceId: 'i-blotter', linkSources: ['i-remote', 'i-other'] },
      });
      const links = createPanelLinks(connection, map);

      links.applyCut({ instanceId: 'i-remote', by: 'w-other', at: Date.now() });

      expect(map.get('panel.blotter')?.linkSources).toEqual(['i-other']);
      expect(leave).toHaveBeenCalledWith('panel.blotter', channelForInstance('i-remote'));
    });

    it('ignores an EXPIRED cut', () => {
      // A predicate with no expiry lives forever in every peer and can undo a re-link made long
      // afterwards — and it cannot be bounded by the issuer's session, because a killed window
      // announces nothing (the same reason pick mode will need a lease).
      const { connection } = fakeConnection();
      const map = framework({
        'panel.blotter': { instanceId: 'i-blotter', linkSources: ['i-remote'] },
      });
      const links = createPanelLinks(connection, map);

      links.applyCut(
        { instanceId: 'i-remote', by: 'w-other', at: Date.now() - LINK_CUT_TTL_MS - 1 },
        Date.now()
      );

      expect(map.get('panel.blotter')?.linkSources).toEqual(['i-remote']);
    });

    it('is idempotent — a duplicate delivery changes nothing', () => {
      const { connection } = fakeConnection();
      const map = framework({ 'panel.b': { instanceId: 'i-b', linkSources: ['i-x'] } });
      const links = createPanelLinks(connection, map);
      const cut = { instanceId: 'i-x', by: 'w', at: Date.now() };

      links.applyCut(cut);
      links.applyCut(cut);

      expect(map.get('panel.b')?.linkSources).toBeUndefined();
    });
  });

  it('reconcile drops a closed panel entirely — bus, edges and identity', () => {
    // All three, because a reopened panel must be a NEW panel: keeping the identity would let it
    // inherit followers the user linked to something they closed.
    const { connection, leave } = fakeConnection();
    const map = framework({
      'panel.gone': { instanceId: 'i-gone', linkSources: ['i-a'], settings: { a: 1 } },
      'panel.here': { instanceId: 'i-here' },
    });
    const links = createPanelLinks(connection, map);

    links.reconcile(new Set(['panel.here']));

    expect(map.has('panel.gone')).toBe(false);
    expect(map.has('panel.here')).toBe(true);
    expect(leave).toHaveBeenCalledWith('panel.gone');
  });

  it('seed writes, joins and NOTIFIES — a restored or defaulted link is not a user action', () => {
    // Without the notify the chrome shows a panel following nothing while it demonstrably follows:
    // the tab reads its sources once at mount and only re-reads when told. And without the audit
    // exemption a first-run default would file `panel.link` events the user never performed.
    const { connection, join, recordAction } = fakeConnection();
    const map = framework({ 'panel.chart': { instanceId: 'i-chart' } });
    const links = createPanelLinks(connection, map);
    const notified: string[] = [];
    links.subscribe((panelId) => notified.push(panelId));

    links.seed('panel.chart', ['i-x', 'i-y']);

    expect(map.get('panel.chart')?.linkSources).toEqual(['i-x', 'i-y']);
    expect(join).toHaveBeenCalledWith('panel.chart', channelForInstance('i-x'));
    expect(join).toHaveBeenCalledWith('panel.chart', channelForInstance('i-y'));
    expect(notified).toEqual(['panel.chart']);
    expect(recordAction).not.toHaveBeenCalled();
  });

  it('unlinkAll clears the panel’s OWN sources even with no identity to broadcast', () => {
    // An entry can hold sources without an id — a duplicate id dropped at parse, say. Returning
    // early there left the user pressing Unlink on a panel that went on following everything.
    const { connection, leave } = fakeConnection();
    const map = framework({ 'panel.chart': { linkSources: ['i-a'] } });
    const links = createPanelLinks(connection, map);

    expect(links.unlinkAll('panel.chart')).toBeUndefined(); // nothing to broadcast…
    expect(map.get('panel.chart')?.linkSources).toBeUndefined(); // …but it stopped following
    expect(leave).toHaveBeenCalledWith('panel.chart', channelForInstance('i-a'));
  });
});

describe('parseLinkRelink', () => {
  it('accepts a well-formed discharge in the right scope', () => {
    const at = Date.now() - 1_000;
    expect(
      parseLinkRelink({ swpLink: 'relink', scope: 'app:ws', instanceId: 'i-1', at }, 'app:ws')
    ).toEqual({ instanceId: 'i-1', at });
  });

  it('clamps a future-dated discharge, so it cannot answer every later cut', () => {
    const before = Date.now();
    const parsed = parseLinkRelink(
      { swpLink: 'relink', scope: 'app:ws', instanceId: 'i-1', at: before + 1e9 },
      'app:ws'
    );
    expect(parsed?.at).toBeLessThanOrEqual(Date.now());
    expect(parsed?.at).toBeGreaterThanOrEqual(before);
  });

  it('ignores another app’s discharge, and anything malformed', () => {
    for (const payload of [
      null,
      { swpLink: 'relink', scope: 'other:ws', instanceId: 'i-1', at: 1 },
      { swpLink: 'relink', scope: 'app:ws', at: 1 },
      { swpLink: 'relink', scope: 'app:ws', instanceId: '', at: 1 },
      { swpLink: 'relink', scope: 'app:ws', instanceId: 'i-1' }, // no stamp: unorderable
      { swpLink: 'relink', scope: 'app:ws', instanceId: 'i-1', at: Number.NaN },
      { swpLink: 'cut', scope: 'app:ws', instanceId: 'i-1', at: 1 },
    ]) {
      expect(parseLinkRelink(payload, 'app:ws')).toBeNull();
    }
  });
});

describe('parseLinkCut', () => {
  const cut = { instanceId: 'i-1', by: 'w-1', at: 1 };

  it('accepts a well-formed cut in the right scope', () => {
    expect(parseLinkCut({ swpLink: 'cut', scope: 'app:ws', cut }, 'app:ws')).toEqual(cut);
  });

  it('ignores another app/workspace’s cut on the shared bus', () => {
    // Same-origin windows of a DIFFERENT app share the broadcast bus; a scope check is the only
    // thing stopping one app's unlink from deleting another's links.
    expect(parseLinkCut({ swpLink: 'cut', scope: 'other:ws', cut }, 'app:ws')).toBeNull();
  });

  it('clamps a FUTURE-dated stamp to receipt, so a cut can always expire', () => {
    // `now - at > TTL` is never true for a future `at`, so an unclamped one would make the predicate
    // permanent: every save would strip that instance's edges for the rest of the session. Clamped
    // in the parser rather than at a call site, where the guard could be deleted for free.
    const before = Date.now();
    const parsed = parseLinkCut(
      { swpLink: 'cut', scope: 'app:ws', cut: { instanceId: 'i-1', by: 'w', at: before + 1e9 } },
      'app:ws'
    );
    expect(parsed?.at).toBeLessThanOrEqual(Date.now());
    expect(parsed?.at).toBeGreaterThanOrEqual(before);
  });

  it('leaves a past stamp alone', () => {
    const at = Date.now() - 5_000;
    expect(
      parseLinkCut(
        { swpLink: 'cut', scope: 'app:ws', cut: { instanceId: 'i', by: 'w', at } },
        'app:ws'
      )?.at
    ).toBe(at);
  });

  it('ignores anything malformed — this message DELETES links', () => {
    for (const payload of [
      null,
      'cut',
      { swpLink: 'cut', scope: 'app:ws' },
      { swpLink: 'cut', scope: 'app:ws', cut: { instanceId: '', by: 'w', at: 1 } },
      { swpLink: 'cut', scope: 'app:ws', cut: { instanceId: 'i', by: 'w', at: 'soon' } },
      { swpLink: 'cut', scope: 'app:ws', cut: { instanceId: 'i', by: 'w', at: Number.NaN } },
      { swpRegistry: 'fragment', scope: 'app:ws' },
    ]) {
      expect(parseLinkCut(payload, 'app:ws')).toBeNull();
    }
  });
});
