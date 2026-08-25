package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.protocol.v1.ActionParamsGet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The ACTION_PARAMS_GET decision rules (ADR-0029 §7, #148 slice 6).
 *
 * <p>Tested here rather than through a socket because the session's own tests are integration tests,
 * and a rule reachable only that way tends to be tested for the one case someone thought of. The
 * ORDER of the checks is as much the subject as the checks themselves.
 */
class ActionParamsRulesTest {

    private static final ActionIndex INDEX = ActionIndex.of("""
            { "app": { "id": "a" },
              "panels": [ { "id": "p", "view": { "id": "v", "actions": [ { "name": "act" } ] } } ] }
            """);

    private static ActionParamsGet.Builder request() {
        return ActionParamsGet.newBuilder()
                .setAction("view:p/v#act")
                .setTableRef("t")
                .setMetadataVersion("3")
                .setMetadataEtag("e");
    }

    private static ResumableSession.Rejection classify(final ActionParamsGet get,
            final boolean serviceable) {
        return ResumableSession.classifyActionParams(get, INDEX, "3", "e", serviceable, true);
    }

    @Test
    void aWellFormedRequestForAKnownActionIsServiceable() {
        assertNull(classify(request().build(), true));
    }

    @Test
    void anOversizedSelectionIsRefusedBEFOREAnythingElseIsComputed() {
        // Bounds first: an oversized request should not cost a metadata filter, and it is refused even
        // when everything else about it is wrong too.
        final ActionParamsGet.Builder get = ActionParamsGet.newBuilder()
                .setAction("nonsense")
                .setMetadataVersion("999");
        for (int i = 0; i < 1_001; i++) {
            get.addSelectionKeys("k" + i);
        }
        assertEquals("ACTION_PARAMS_TOO_MANY_KEYS", classify(get.build(), true).code());
    }

    @Test
    void aStaleVERSIONIsReportedAsStale_notAsAMissingAction() {
        // A client that resolved against an older document may legitimately name an action this one no
        // longer has. Reporting that as "no such action" tells the user their action vanished, when
        // metadata simply moved under them — so staleness is checked FIRST.
        final ActionParamsGet get = request().setAction("view:p/v#gone").setMetadataVersion("2").build();
        final ResumableSession.Rejection rejection = classify(get, true);
        assertEquals("ACTION_PARAMS_STALE_METADATA", rejection.code());
    }

    @Test
    void aStaleETAG_sameVersion_isAlsoStale() {
        // Same version, a DIFFERENT entitlement-filtered view of it: the client resolved its id against
        // a different set of actions, so the id may not mean the same thing here.
        assertEquals("ACTION_PARAMS_STALE_METADATA",
                classify(request().setMetadataEtag("other").build(), true).code());
    }

    @Test
    void aClientThatSendsNoMetadataIdentityIsNotTreatedAsStale() {
        // The fields are optional; an empty one is "I am not claiming a version", not "version empty".
        assertNull(classify(request().setMetadataVersion("").setMetadataEtag("").build(), true));
    }

    @Test
    void anUnknownActionIsUnknown_evenWhenNothingCouldHaveServicedIt() {
        // Existence before availability: an id that names nothing is the client's error whether or not
        // this deployment has a servicer, and answering UNAVAILABLE would send a client hunting for a
        // missing plugin over its own typo.
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION",
                classify(request().setAction("view:p/v#nope").build(), false).code());
    }

    @Test
    void aMalformedIdIsUnknown_notAParseError() {
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION",
                classify(request().setAction("act").build(), true).code());
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION",
                classify(request().setAction("").build(), true).code());
    }

    @Test
    void anActionHiddenByEntitlementIsUNKNOWN_neverForbidden() {
        // The index is built from the FILTERED definition, so an action this principal cannot see is
        // simply absent. A distinct "forbidden" code is exactly what would prove it exists.
        final ActionIndex hidden = ActionIndex.of("""
                { "app": { "id": "a" }, "panels": [ { "id": "p", "view": { "id": "v" } } ] }
                """);
        final ResumableSession.Rejection rejection = ResumableSession.classifyActionParams(
                request().build(), hidden, "3", "e", true, true);
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION", rejection.code());
    }

    @Test
    void aTableTheSessionCannotSubscribeToIsUNKNOWN_neverForbidden() {
        // `table_ref` is client-supplied and reaches the servicer, which reads rows under it. The
        // action check says nothing about the table, and a plugin author would reasonably assume
        // otherwise. Same code as a missing action, because a distinct one proves the table is real.
        //
        // Tested here rather than through the endpoint because `canSubscribe` allows any table with
        // no `requiredRoles` — including one that does not exist — and no BUNDLED table declares any,
        // so the deny path is unreachable in the dev profile the integration test runs under.
        final ResumableSession.Rejection rejection = ResumableSession.classifyActionParams(
                request().build(), INDEX, "3", "e", true, false);
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION", rejection.code());
    }

    @Test
    void anAllowedTablePassesTheSameRequestThrough() {
        assertNull(ResumableSession.classifyActionParams(request().build(), INDEX, "3", "e", true, true));
    }

    @Test
    void theKeyCapBoundaryIsInclusive() {
        // 1000 keys is legal; 1001 is not. Without this, `>` drifting to `>=` would reject a legal
        // selection and every test would stay green.
        final ActionParamsGet.Builder get = request();
        for (int i = 0; i < 1_000; i++) {
            get.addSelectionKeys("k" + i);
        }
        assertNull(classify(get.build(), true), "exactly at the cap is allowed");
        assertEquals("ACTION_PARAMS_TOO_MANY_KEYS",
                classify(get.addSelectionKeys("one-too-many").build(), true).code());
    }

    @Test
    void aKnownActionWithNoServicerIsUNAVAILABLE() {
        // The slice-6 production state. A well-behaved client never reaches it — the capability was
        // never advertised — but answering beats ignoring: an unanswered request is indistinguishable
        // from a lost one, and the client would sit on it until its own deadline.
        final ResumableSession.Rejection rejection = classify(request().build(), false);
        assertNotNull(rejection);
        assertEquals("ACTION_PARAMS_UNAVAILABLE", rejection.code());
    }
}
