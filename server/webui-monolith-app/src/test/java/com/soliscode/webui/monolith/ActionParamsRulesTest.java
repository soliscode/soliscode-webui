/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.protocol.generated.v1.ActionParams;
import com.soliscode.webui.protocol.generated.v1.ActionParamsGet;
import com.soliscode.webui.protocol.generated.v1.FieldValue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
              "panels": [ { "id": "p", "view": { "id": "v", "table": "t", "actions": [
                { "name": "act", "target": { "command": "cmd.x" } },
                { "name": "just-opens", "target": { "openPanel": "p" } } ] } } ] }
            """);

    private static ActionParamsGet.Builder request() {
        return ActionParamsGet.newBuilder()
                .setAction("view:p/v#act")
                .setTableRef("t")
                .setMetadataVersion("3")
                .setMetadataEtag("e");
    }

    private static ActionParamsRules.Rejection classify(final ActionParamsGet get,
            final boolean serviceable) {
        return ActionParamsRules.classify(get, INDEX, "3", "e", serviceable, true, 0L);
    }

    @Test
    void aWellFormedRequestForAKnownActionIsServiceable() {
        assertNull(classify(request().build(), true));
    }

    @Test
    void anActionThatTargetsNoCommandIsNotParameterized() {
        // A real action with nothing to answer about: only a command has a parameter schema. Its own
        // code, because UNKNOWN_ACTION already means "absent" AND "hidden by entitlement", and a third
        // meaning would make the one a client can act on indistinguishable from the two it cannot.
        final ActionParamsGet get = request().setAction("view:p/v#just-opens").build();

        assertEquals("ACTION_PARAMS_NOT_PARAMETERIZED", classify(get, true).code());
    }

    @Test
    void notParameterizedIsDecidedBEFOREServiceability() {
        // A property of the ACTION, not of the deployment. Reporting UNAVAILABLE for it would send a
        // client hunting for a missing plugin over an action that never had parameters.
        final ActionParamsGet get = request().setAction("view:p/v#just-opens").build();

        assertEquals("ACTION_PARAMS_NOT_PARAMETERIZED", classify(get, false).code());
    }

    @Test
    void aTableThatIsNotTheActionsOwnViewTableIsRefused() {
        // `table_ref` is client-supplied and reaches a servicer that reads rows under it. Entitlement
        // says the caller may see the table; it says nothing about the table having anything to do with
        // the action, so a row action on one grid could be asked about a selection in another.
        final ActionParamsGet get = request().setTableRef("some-other-table").build();

        // The SAME code as "no such action": a distinct one would prove the table is real.
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION", classify(get, true).code());
    }

    @Test
    void theActionsOwnViewTableIsAccepted() {
        // The ACCEPT direction. A check asserted only by its rejection can be inverted and every
        // rejection test still passes.
        assertNull(classify(request().setTableRef("t").build(), true));
    }

    @Test
    void aSelectionWithNoTableIsRefusedForAViewScopedAction() {
        // The hole an "empty table_ref means nothing to check" rule left open: the RBAC check ALSO
        // short-circuits on empty, so a row action could carry selection keys past both and reach a
        // servicer with rows to look up and nothing saying where.
        final ActionParamsGet get = request().setTableRef("").addSelectionKeys("O-1").build();

        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION", classify(get, true).code());
    }

    @Test
    void noSelectionAndNoTableIsAnOrdinaryRequest() {
        // The other side of that rule, and the reason it is not simply "the table is required": a view
        // action opening a dropdown over NO selection has nothing to read, and refusing it would break
        // the very request `optionsFromServer` describes.
        assertNull(classify(request().setTableRef("").build(), true));
    }

    @Test
    void unavailableWinsOverAnExpiredDeadline() {
        // UNAVAILABLE is a DEPLOYMENT FACT the client acts on permanently — it stops asking and falls
        // back to what its document declares. DEADLINE_EXCEEDED is transient and invites a retry.
        // Reporting the transient one for the permanent condition would have every client on a slow
        // server retry forever against a feature that is not there.
        final ActionParamsGet get = request().setTableRef("t").setDeadlineMs(1).build();

        assertEquals("ACTION_PARAMS_UNAVAILABLE",
                ActionParamsRules.classify(get, INDEX, "3", "e", false, true, 5_000L).code());
    }

    @Test
    void anActionDeclaredAgainstNoViewCarriesNoTableToMatch() {
        // A global or panel action is declared inside no view, so there is nothing to match against and
        // the entitlement check stands alone — the honest limit of what this can prove.
        final ActionIndex global = ActionIndex.of("""
                { "app": { "id": "a" },
                  "actions": [ { "name": "g", "target": { "command": "cmd.x" } } ] }
                """);
        final ActionParamsGet get = ActionParamsGet.newBuilder().setAction("global:#g")
                .setTableRef("anything").setMetadataVersion("3").setMetadataEtag("e").build();

        assertNull(ActionParamsRules.classify(get, global, "3", "e", true, true, 0L));
    }

    @Test
    void aCallerThatHasAlreadyGivenUpIsNotServiced() {
        final ActionParamsGet get = request().setTableRef("t").setDeadlineMs(500).build();

        assertEquals("ACTION_PARAMS_DEADLINE_EXCEEDED",
                ActionParamsRules.classify(get, INDEX, "3", "e", true, true, 500L).code());
    }

    @Test
    void aCallerStillInsideItsDeadlineIsServiced() {
        // The ACCEPT direction, and the boundary: the deadline is exceeded AT it, not before it.
        final ActionParamsGet get = request().setTableRef("t").setDeadlineMs(500).build();

        assertNull(ActionParamsRules.classify(get, INDEX, "3", "e", true, true, 499L));
    }

    @Test
    void aDeadlineAbove2Pow31IsStillADeadline() {
        // The field is a proto `uint32` and Java's accessor returns a SIGNED int, so this value
        // arrives negative. Read with `> 0` it would mean "no deadline" — the check switching itself
        // off for exactly the values that most want bounding, and silently.
        final ActionParamsGet get =
                request().setTableRef("t").setDeadlineMs(Integer.MIN_VALUE).build();

        assertEquals("ACTION_PARAMS_DEADLINE_EXCEEDED", ActionParamsRules
                .classify(get, INDEX, "3", "e", true, true, 3_000_000_000L).code());
    }

    @Test
    void aRequestWithNoDeadlineIsNeverRefusedForOne() {
        // Absent (0) is the pre-1.17 shape, and an older client must not become unserviceable by
        // omitting a field it has never heard of.
        final ActionParamsGet get = request().setTableRef("t").build();

        assertNull(ActionParamsRules.classify(get, INDEX, "3", "e", true, true, 999_999L));
    }

    @Test
    void theDeadlineIsCheckedLASTSoAClientLearnsWhatWasActuallyWrong() {
        // Every check above it is a map lookup or a string compare; what the deadline guards is the
        // SERVICER. A stale-metadata request past its deadline is still stale metadata, and that is the
        // one of the two the client can do something about.
        final ActionParamsGet get =
                request().setTableRef("t").setMetadataVersion("999").setDeadlineMs(1).build();

        assertEquals("ACTION_PARAMS_STALE_METADATA",
                ActionParamsRules.classify(get, INDEX, "3", "e", true, true, 5_000L).code());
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
    void aStaleVERSIONIsReportedAsStaleNotAsAMissingAction() {
        // A client that resolved against an older document may legitimately name an action this one no
        // longer has. Reporting that as "no such action" tells the user their action vanished, when
        // metadata simply moved under them — so staleness is checked FIRST.
        final ActionParamsGet get = request().setAction("view:p/v#gone").setMetadataVersion("2").build();
        final ActionParamsRules.Rejection rejection = classify(get, true);
        assertEquals("ACTION_PARAMS_STALE_METADATA", rejection.code());
    }

    @Test
    void aStaleETAGSameVersionIsAlsoStale() {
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
    void anUnknownActionIsUnknownEvenWhenNothingCouldHaveServicedIt() {
        // Existence before availability: an id that names nothing is the client's error whether or not
        // this deployment has a servicer, and answering UNAVAILABLE would send a client hunting for a
        // missing plugin over its own typo.
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION",
                classify(request().setAction("view:p/v#nope").build(), false).code());
    }

    @Test
    void aMalformedIdIsUnknownNotAParseError() {
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION",
                classify(request().setAction("act").build(), true).code());
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION",
                classify(request().setAction("").build(), true).code());
    }

    @Test
    void anActionHiddenByEntitlementIsUNKNOWNNeverForbidden() {
        // The index is built from the FILTERED definition, so an action this principal cannot see is
        // simply absent. A distinct "forbidden" code is exactly what would prove it exists.
        final ActionIndex hidden = ActionIndex.of("""
                { "app": { "id": "a" }, "panels": [ { "id": "p", "view": { "id": "v" } } ] }
                """);
        final ActionParamsRules.Rejection rejection = ActionParamsRules.classify(
                request().build(), hidden, "3", "e", true, true, 0L);
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION", rejection.code());
    }

    @Test
    void aTableTheSessionCannotSubscribeToIsUNKNOWNNeverForbidden() {
        // `table_ref` is client-supplied and reaches the servicer, which reads rows under it. The
        // action check says nothing about the table, and a plugin author would reasonably assume
        // otherwise. Same code as a missing action, because a distinct one proves the table is real.
        //
        // Tested here because this is the CLASSIFIER's half: that a forbidden table folds into the
        // same code as a missing action. Whether the caller computes `tableAllowed` correctly is a
        // different question, and since #203 it has its own end-to-end exerciser —
        // `SwpAuthIntegrationTest.anActionParamsRequestCannotNameAViewOverAForbiddenInput`, both
        // directions. The old note here said the deny path was "unreachable in the dev profile
        // because no bundled table declares requiredRoles": demo-system had declared them all along,
        // and since #203 they are enforced.
        final ActionParamsRules.Rejection rejection = ActionParamsRules.classify(
                request().build(), INDEX, "3", "e", true, false, 0L);
        assertEquals("ACTION_PARAMS_UNKNOWN_ACTION", rejection.code());
    }

    @Test
    void anAllowedTablePassesTheSameRequestThrough() {
        assertNull(ActionParamsRules.classify(
                request().setTableRef("t").build(), INDEX, "3", "e", true, true, 0L));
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
        final ActionParamsRules.Rejection rejection = classify(request().build(), false);
        assertNotNull(rejection);
        assertEquals("ACTION_PARAMS_UNAVAILABLE", rejection.code());
    }

    /** A servicer that answers nothing at all is reported as a failure, not encoded as an empty answer. */
    @Test
    void aMissingAnswerIsEncodedAsAFailure() {
        final ActionParams reply = ActionParamsRules.build(null);
        assertTrue(reply.hasError());
        assertEquals("ACTION_PARAMS_FAILED", reply.getError().getCode());
        assertEquals("the servicer answered nothing", reply.getError().getMessage());
    }

    /** A servicer's own failure travels as its code and message, and carries no defaults. */
    @Test
    void aServicersFailureIsEncodedAsItsOwnCodeAndMessage() {
        final ActionParams reply = ActionParamsRules.build(ActionParamsService.Answer.failed("NO_DESK", "no desk"));
        assertTrue(reply.hasError());
        assertEquals("NO_DESK", reply.getError().getCode());
        assertEquals("no desk", reply.getError().getMessage());
        assertEquals(0, reply.getDefaultsCount());
    }

    /** A successful answer carries its defaults and option lists, and no error. */
    @Test
    void anAnswerIsEncodedAsItsDefaultsAndOptions() {
        final ActionParams reply = ActionParamsRules.build(ActionParamsService.Answer.of(
                Map.of("qty", 100L), Map.of("side", List.of("BUY", "SELL"))));
        assertFalse(reply.hasError());
        assertEquals(100L, reply.getDefaultsOrThrow("qty").getInt64Value());
        assertEquals(List.of("BUY", "SELL"), reply.getOptionsOrThrow("side").getValuesList().stream()
                .map(FieldValue::getStringValue).toList());
    }
}
