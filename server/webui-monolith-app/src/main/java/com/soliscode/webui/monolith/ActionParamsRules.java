/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.protocol.ActionId;
import com.soliscode.webui.protocol.generated.v1.ActionParams;
import com.soliscode.webui.protocol.generated.v1.ActionParamsError;
import com.soliscode.webui.protocol.generated.v1.ActionParamsGet;
import com.soliscode.webui.protocol.generated.v1.FieldValue;
import com.soliscode.webui.protocol.generated.v1.ListValue;

/**
 * Whether an {@code ACTION_PARAMS_GET} can be serviced, and how a servicer's answer is encoded.
 *
 * <p>Pure, and extracted for that reason (ADR-0035 slice 5c-ii). It decides from a request, an index
 * and four facts — it touches no socket, no lock and no subscription — so it was the part of
 * {@link ResumableSession} least entitled to be there, and the part most easily tested on its own.
 * The session keeps what only a session can do: the budget, the send, and the correlation.
 *
 * <p>Moving it is what makes room for the read set. {@code ResumableSession} has reached its
 * file-length cap three times in one issue, and the alternative on offer — extracting the
 * {@code SUB_STATE}/{@code TABLE_STATUS} delivery tier — would have carried two monitors out by
 * reference and orphaned the runtime lock-order check that guards them, which is the
 * "a check that cannot fail" shape this issue has paid for repeatedly. Cutting the logic that holds
 * no locks costs nothing and proves itself.
 */
final class ActionParamsRules {

    // A selection larger than this cannot usefully drive one set of defaults, and bounding it here
    // keeps one reply well inside the frame budget — the same reasoning as MAX_RANGE_KEYS beside it.
    private static final int MAX_ACTION_PARAM_KEYS = 1_000;

    private ActionParamsRules() {
    }

    /** Encode a servicer's answer, or throw — the caller contains it. */
    static ActionParams build(final ActionParamsService.Answer answer) {
        if (answer == null || answer.error() != null) {
            final ActionParamsService.Failure error = answer == null ? null : answer.error();
            return ActionParams.newBuilder()
                    .setError(ActionParamsError.newBuilder()
                            .setCode(error == null ? "ACTION_PARAMS_FAILED" : error.code())
                            .setMessage(error == null
                                    ? "the servicer answered nothing" : error.message())
                            .build())
                    .build();
        }
        final ActionParams.Builder reply = ActionParams.newBuilder();
        for (final Map.Entry<String, Object> entry : answer.defaults().entrySet()) {
            // `FieldValues`, not this class's own private twin. There are two encoders in this
            // package already — pre-existing drift — and the shared one covers strictly more (lists,
            // and now every Number). Adding a third for defaults would have been the same mistake a
            // third time.
            reply.putDefaults(entry.getKey(), FieldValues.toFieldValue(entry.getValue()));
        }
        for (final Map.Entry<String, List<String>> entry : answer.options().entrySet()) {
            final ListValue.Builder values = ListValue.newBuilder();
            for (final String value : entry.getValue()) {
                values.addValues(FieldValue.newBuilder().setStringValue(value).build());
            }
            reply.putOptions(entry.getKey(), values.build());
        }
        return reply.build();
    }

    /** A refusal to service a request: a stable code plus a human message. */
    record Rejection(String code, String message) { }

    /**
     * Decide whether an ACTION_PARAMS_GET can be serviced, and why not when it cannot.
     *
     * <p>Pure and package-private so the rules can be tested without a socket: the session's own tests
     * are integration tests over a real WebSocket, and rules that can only be reached that way tend to
     * be tested for the one case someone thought of.
     *
     * <p><strong>The order is the design.</strong>
     *
     * <ul>
     *   <li><b>Bounds first</b>, because an oversized request should not cost a metadata filter.</li>
     *   <li><b>Staleness before existence</b>: a client that resolved against an older document may
     *       legitimately name an action this one no longer has, and calling that "no such action"
     *       tells the user their action vanished when metadata simply moved under them.</li>
     *   <li><b>Existence before availability</b>: an id that names nothing is the client's error
     *       whether or not this deployment could have serviced it, and reporting UNAVAILABLE for it
     *       would send a client hunting for a missing plugin over its own typo.</li>
     *   <li><b>UNKNOWN_ACTION covers "hidden by entitlement" too</b>, because the index is built from
     *       the FILTERED definition, and it covers a TABLE the session cannot subscribe to for the
     *       same reason. Neither is "forbidden" — that distinction is exactly what would prove the
     *       thing exists.</li>
     * </ul>
     *
     * @return why the request cannot be serviced, or null when it can
     */
    static @Nullable Rejection classify(final ActionParamsGet request, final ActionIndex index,
            final String activeVersion, final String activeEtag, final boolean serviceable,
            final boolean tableAllowed, final long elapsedMs) {
        if (request.getSelectionKeysCount() > MAX_ACTION_PARAM_KEYS) {
            return new Rejection("ACTION_PARAMS_TOO_MANY_KEYS",
                    "at most " + MAX_ACTION_PARAM_KEYS + " selection keys");
        }
        final Rejection stale = staleMetadata(request, activeVersion, activeEtag);
        if (stale != null) {
            return stale;
        }
        // ONE lookup, used by every check below it. Two — a `contains` here and an `entry` later —
        // would make the later one's non-nullness an invariant held by the ORDER of the checks, and
        // this method's whole subject is that the order is free to change.
        final ActionIndex.Entry entry = index.entry(request.getAction());
        if (ActionId.parse(request.getAction()) == null || entry == null
                || !tableAllowed || !tableBelongsToAction(request, entry)) {
            // `tableAllowed` folds in with existence, and answers with the SAME code, because a
            // distinct one would prove the table is real and merely forbidden. The table is
            // client-supplied and reaches the servicer, which will read rows under it — the action
            // being checked says nothing about the table, and a plugin author would reasonably assume
            // otherwise.
            return new Rejection("ACTION_PARAMS_UNKNOWN_ACTION",
                    "no such action in the active metadata");
        }
        if (entry.kind() != ActionIndex.TargetKind.COMMAND) {
            // The action is real; it simply has no server-side parameters, because only a command has
            // a parameter schema for a servicer to answer about. Its own code, not UNKNOWN_ACTION:
            // the client knows the target kind at interpret time and should not have asked, and
            // overloading UNKNOWN_ACTION here would make one code mean "absent", "hidden" AND "not
            // this kind of thing" — three different bugs behind one message.
            return new Rejection("ACTION_PARAMS_NOT_PARAMETERIZED",
                    "action '" + request.getAction() + "' does not target a command");
        }
        if (!serviceable) {
            // BEFORE the deadline, though it costs nothing and the deadline guards the expensive part.
            // UNAVAILABLE is a DEPLOYMENT FACT the client acts on permanently — it stops asking and
            // falls back to what its document declares. DEADLINE_EXCEEDED is transient and invites a
            // retry. Reporting the transient one for the permanent condition would have every client
            // on a slow server retry forever against a feature that is not there.
            //
            // The client should never reach this at all: the capability was not advertised, so it
            // should not have asked. Answering rather than ignoring is deliberate — a request that
            // gets no reply is indistinguishable from a lost one.
            return new Rejection("ACTION_PARAMS_UNAVAILABLE",
                    "this deployment services no action parameters");
        }
        // UNSIGNED. The field is a proto `uint32` and Java's accessor returns a signed int, so a
        // deadline above 2^31-1 arrives negative and `> 0` would read it as "no deadline" — the check
        // turning itself off for exactly the values that most want bounding.
        final long deadlineMs = Integer.toUnsignedLong(request.getDeadlineMs());
        if (deadlineMs > 0 && elapsedMs >= deadlineMs) {
            // The CALLER'S deadline (1.17), checked last of all: every check above is a map lookup or
            // a string compare, and what this actually guards is the servicer below — plugin code of
            // unbounded duration. A client past its deadline has closed the form it was opening, so
            // running a plugin for it buys nothing and can cost a query.
            //
            // Measured from when this SERVER started work, which is the only clock either end can read.
            // The client's deadline started earlier, so this is conservative in the safe direction: it
            // never gives up on a caller that is still waiting.
            return new Rejection("ACTION_PARAMS_DEADLINE_EXCEEDED",
                    "the caller's " + deadlineMs + "ms deadline passed before a servicer ran");
        }
        return null;
    }

    /** Whether the client resolved against other metadata than the active document: its version, or its ETAG. */
    private static @Nullable Rejection staleMetadata(final ActionParamsGet request, final String activeVersion,
            final String activeEtag) {
        if (!request.getMetadataVersion().isEmpty()
                && !request.getMetadataVersion().equals(activeVersion)) {
            return new Rejection("ACTION_PARAMS_STALE_METADATA",
                    "the client resolved against metadata version " + request.getMetadataVersion()
                            + "; the active version is " + activeVersion);
        }
        if (!request.getMetadataEtag().isEmpty() && !request.getMetadataEtag().equals(activeEtag)) {
            // Same version, different ETAG: the client sees a different ENTITLEMENT-filtered view of
            // it than this session does, so an id resolved there may not mean the same thing here.
            return new Rejection("ACTION_PARAMS_STALE_METADATA",
                    "the client resolved against a different filtered view of this version");
        }
        return null;
    }

    /**
     * The servicer's request for one that {@link #classify} did not reject against {@code index}: its
     * id parses and the index holds it, because each of those is one of its refusals.
     */
    static ActionParamsService.Request serviceable(final ActionParamsGet request, final ActionIndex index) {
        final ActionId.Parsed action = Objects.requireNonNull(ActionId.parse(request.getAction()),
                "classify refuses an action id that does not parse");
        final ActionIndex.Entry entry = Objects.requireNonNull(index.entry(request.getAction()),
                "classify refuses an action id the index does not hold");
        return new ActionParamsService.Request(action, request.getAction(), entry.commandId(),
                entry.sourceId(), request.getTableRef(), List.copyOf(request.getSelectionKeysList()));
    }

    /**
     * Does the request's {@code table_ref} belong to the action it names?
     *
     * <p>The table is CLIENT-SUPPLIED and reaches a servicer that will read rows under it. Checking
     * only that the session may subscribe to it proves the caller is entitled to the table — not that
     * the table has anything to do with the action, so a row action on one grid could be asked about a
     * selection in another. A view- or row-scoped action is declared inside a view, and that view's
     * own table is the answer; the document knows it, and the request does not get to.
     *
     * <p>A global or panel action is declared against no view, so there is nothing to match and the
     * RBAC check stands alone — that is the honest limit of what this can prove, not an oversight.
     * A request that carries no table is asking about no selection.
     */
    private static boolean tableBelongsToAction(final ActionParamsGet request,
            final ActionIndex.Entry entry) {
        if (entry.viewTable().isEmpty()) {
            return true;
        }
        if (request.getTableRef().isEmpty()) {
            // An absent table is only a hole when there is a SELECTION to read under it. `tableAllowed`
            // short-circuits on empty too, so keys-without-a-table would otherwise slip past both
            // checks and reach a servicer with rows to look up and nothing saying where — and a plugin
            // holding one symbol-keyed table and one order-keyed one has nothing left to tell them
            // apart. With no keys there is nothing to read, and a view action opening a dropdown over
            // no selection is an ordinary shape; refusing it would break the request the ADR's own
            // `optionsFromServer` describes.
            return request.getSelectionKeysCount() == 0;
        }
        return entry.viewTable().equals(request.getTableRef());
    }
}
