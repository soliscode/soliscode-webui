/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.annotation.PostConstruct;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.AppDefinition;

/**
 * Resource-level RBAC (doc 09 §Authorization): a subscribe is allowed only if the session's roles
 * satisfy the resource's {@code requiredRoles}. The role set comes from the access token's
 * {@code realm_access.roles} (re-evaluated on every TOKEN_REFRESH).
 *
 * <p><b>The DOCUMENT is the policy (#203).</b> This class used to read
 * {@code webui.rbac.tables.<tableRef>} from configuration and nothing else — an MVP bridge whose own
 * javadoc said "until the Metadata Service supplies {@code requiredRoles} per resource" — and nothing
 * outside tests ever set that property. So every {@code requiredRoles} in a bundled document gated
 * nothing at all: not subscription, and not visibility either, because {@code MetadataFilter} applies
 * its role test to apps, panels, commands and actions and never to a table. The declaration was inert.
 *
 * <p>It now indexes the active definition on every activation, which is what the MVP comment always
 * said would happen "without changing the enforcement points". Three of the four enforcement points
 * still ask exactly what they asked before; the subscribe gate, the role-downgrade sweep (through
 * {@link #canKeep}, against the current and the committed contract) and the {@code ACTION_PARAMS_GET}
 * table check now ask {@link #canRead} instead of {@link #canSubscribe} —
 * the same question, plus the same question about every table the named one READS. The fourth, the
 * metadata filter, is untouched: it never applied a role test to a table at all.
 *
 * <h2>ONE deployment, ONE app</h2>
 *
 * <p>This index is global while {@code MetadataRepository} keeps an active version per app id, so it
 * rests on an assumption worth writing down rather than leaving to be discovered: a deployment serves
 * ONE app. {@code MetadataService.activeAppId} is a single last-writer-wins field, the served source
 * set is frozen at boot, and nothing in production republishes at all.
 *
 * <p>An activation under a DIFFERENT app id therefore <b>denies everything</b> instead of merging.
 * Merging cannot be made safe: the other app's tables are still subscribable (frozen source set), so
 * an empty {@code requiredRoles} in the new document would CLEAR a gate this deployment is still
 * enforcing, and the new app's app-level gate replaces the old one wholesale. Both are loosenings, and
 * the strict composition — every app's requirement, conjoined — is machinery this index does not have
 * and an unsupported configuration does not earn. So the policy reverts to the deny-all sentinel while
 * REMEMBERING whose app this deployment serves: only an activation of that app can restore it, the
 * second app can never be served, and the ERROR says so. A visible refusal on a configuration nothing
 * supports is the cheap failure; a silently loosened gate is not.
 *
 * <h2>The composition is a CONJUNCTION of disjunctions, and the distinction is the whole rule</h2>
 *
 * <p>{@code requiredRoles} is <b>any-of</b>: holding one of the named roles is enough. So combining two
 * sources by UNION <i>adds alternatives</i> and LOOSENS the gate — a design review caught exactly that
 * mistake here, where the first draft of this change reasoned "more required roles ⇒ fewer sessions
 * admitted", which is true of a conjunction and false of this disjunction. A config requirement of
 * {@code viewer} unioned with a document requirement of {@code admin} would have admitted a
 * viewer-only session to an admin-only table.
 *
 * <p>So each source is its own gate and all of them must pass:
 * <pre>
 *   satisfies(app roles) &amp;&amp; satisfies(table's document roles) &amp;&amp; satisfies(table's config roles)
 *   satisfies(S) = S is empty || S intersects the session's roles
 * </pre>
 * Every conjunct can only ever remove sessions, so the deprecated config override can only ADD a
 * requirement — never cancel one — which is the property that lets it keep working untouched.
 *
 * <h2>Deny by default, because the alternative is invisible</h2>
 *
 * <p>The index starts as {@link #NOT_INDEXED} and that state DENIES. An empty map would admit every
 * table, and the window is real: {@code MetadataService.publishBundled} does not notify listeners, so
 * the only thing that delivers the active document is the immediate reconcile inside
 * {@code subscribe(...)} — and a registration missed on bean ordering would never be retried, since in
 * production nothing republishes. An allow-all gate looks exactly like a working one; a deny-all gate
 * does not. Hence the constructor injection too: Spring fully initializes {@code MetadataService}
 * (including its {@code @PostConstruct} publish) before this constructor runs, so the reconcile below
 * cannot find a blank service.
 */
@Component
public final class ResourceAuthorizer {

    private static final Logger LOG = LoggerFactory.getLogger(ResourceAuthorizer.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The index before any activation has been seen: it DENIES, and says so when asked. */
    private static final Policy NOT_INDEXED = new Policy("", Set.of(), Map.of(), false);

    private static volatile @Nullable ResourceAuthorizer instance;

    private final Environment env;

    private final MetadataService metadata;

    private volatile Policy policy = NOT_INDEXED;

    /**
     * Create the authorizer, DENYING every table until the first activation is indexed, and publish it
     * through {@link #instance()}.
     *
     * @param environment where the deprecated {@code webui.rbac.tables.<tableRef>} overrides are read
     * @param metadataService the metadata service, initialised first, whose activations are indexed
     */
    public ResourceAuthorizer(final Environment environment, final MetadataService metadataService) {
        this.env = environment;
        this.metadata = metadataService;
        instance = this;
    }

    /**
     * Register for activations, which also reconciles against the already-active version.
     *
     * <p>Separate from the constructor so a listener callback cannot run against a half-built object.
     */
    @PostConstruct
    void indexActiveDefinition() {
        metadata.subscribe(this::onActivated);
    }

    /**
     * The running authorizer, or null before startup (container-instantiated endpoints use this).
     *
     * @return the authorizer once constructed, or {@code null} before
     */
    public static @Nullable ResourceAuthorizer instance() {
        return instance;
    }

    /**
     * Re-index on activation. Never throws: {@code MetadataService} logs and continues on a listener
     * error, so a throw here would leave the previous policy in place with only a warn line to say so.
     *
     * <p>A parse failure keeps the PREVIOUS policy rather than clearing it, because clearing is the
     * open direction. It is also unreachable for a document that reaches activation — the same string
     * has already been through {@code MetadataValidator} and the virtual-table parser — but written
     * this way so that it does not depend on remaining unreachable.
     */
    // Package-private so a test can drive the REAL activation path rather than a seam that bypasses
    // it: the index, the app gate and the deny-by-default sentinel are all only observable through it.
    void onActivated(final AppDefinition definition) {
        boolean indexed = false;
        try {
            final JsonNode root = MAPPER.readTree(definition.json());
            final Policy previous = policy;
            if (!previous.appId().isEmpty() && !previous.appId().equals(definition.appId())) {
                // See the class javadoc: one deployment, one app, and a second one is refused rather
                // than merged. The REMEMBERED id is the app this deployment serves, not the intruder,
                // so a repeat of the intruder stays denied and an activation of the right app recovers.
                LOG.error("RBAC policy NOT indexed: app={} is not the app this deployment serves"
                        + " ({}), and two policies cannot be merged without loosening one — every"
                        + " subscribe is refused until that app is activated again",
                        definition.appId(), previous.appId());
                policy = new Policy(previous.appId(), Set.of(), Map.of(), false);
                return;
            }
            final Set<String> appRoles = rolesOf(root.path("app"));
            final Map<String, Set<String>> tables = new LinkedHashMap<>(previous.tables());
            for (final JsonNode table : root.path("tables")) {
                final String id = table.path("id").asText("");
                if (!id.isEmpty()) {
                    // PUT, not merge: a table present with an empty `requiredRoles` is a deliberate
                    // loosening and takes effect. A table ABSENT from this document keeps whatever it
                    // required before — the served source set is frozen at boot, so a table dropped
                    // from the document can still be subscribed, and forgetting its requirement
                    // would open it.
                    tables.put(id, rolesOf(table));
                }
            }
            policy = new Policy(definition.appId(), appRoles, Map.copyOf(tables), true);
            LOG.info("RBAC policy indexed: app={} appRoles={} gatedTables={}", definition.appId(),
                    appRoles, tables.entrySet().stream().filter(e -> !e.getValue().isEmpty())
                            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
            indexed = true;
        } catch (final RuntimeException | com.fasterxml.jackson.core.JacksonException e) {
            // ERROR, not warn: a security policy that has stopped tracking the document is not a
            // routine condition, and the previous policy staying in force is the quiet part.
            LOG.error("RBAC policy NOT re-indexed for app={} — the previous policy stays in force",
                    definition.appId(), e);
        }
        if (!indexed) {
            return;
        }
        // OUTSIDE the try, and only on success: a live subscription authorized under the PREVIOUS policy
        // must be re-asked (#233). The other edge — a republished scope contract — is swept by
        // `MarketDataBackend`'s activation hook, which `@DependsOn` orders AFTER this listener, so that
        // hook already sees this index and this sweep is redundant under the ordinary order. Mutation
        // confirmed that: removing it fails no test. It stays because the order is an annotation away
        // from changing, the sweep is idempotent, and the failure it would leave is a disclosure.
        //
        // A failure here must not be logged as "policy NOT re-indexed", which is why it is not in the try:
        // the index IS in force, and only the sweep failed. NULL-GUARDED because this runs before there is
        // a session manager: `SessionManager` depends on this bean and publishes its instance in its own
        // `@PostConstruct`, so the first activation — the one reconciled inside `subscribe` above — sees
        // null here, as do the tests that drive this method directly.
        final SessionManager sessions = SessionManager.instance();
        if (sessions != null) {
            sessions.reauthorizeAll();
        }
    }

    /** {@code requiredRoles} on a node, or empty. */
    private static Set<String> rolesOf(final JsonNode node) {
        final JsonNode required = node.path("requiredRoles");
        if (!required.isArray()) {
            return Set.of();
        }
        return required.valueStream().filter(JsonNode::isTextual).map(JsonNode::asText)
                .filter(role -> !role.isBlank()).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * The roles {@code tableRef} requires from CONFIGURATION (empty ⇒ no configured requirement).
     *
     * @deprecated since #203 the document's {@code requiredRoles} is the policy. This override
     *     survives so a deployment that set it is not silently loosened on upgrade, and it can only
     *     ever ADD a requirement — see the class javadoc on why that needs a conjunction. Move the
     *     requirement into the table's declaration.
     * @param tableRef the table id, as named in {@code webui.rbac.tables.<tableRef>}
     * @return the roles in the table's comma-separated property, trimmed and without blanks, or empty
     *     if none are configured
     */
    @Deprecated(since = "#203")
    public Set<String> requiredRoles(final String tableRef) {
        final String configured = env.getProperty("webui.rbac.tables." + tableRef, "");
        return Arrays.stream(configured.split(","))
                .map(String::trim)
                .filter(role -> !role.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * True iff {@code roles} satisfy every gate over {@code tableRef} — see the class javadoc.
     *
     * @param roles the session's roles (its token's realm roles, or DEV mode's configured ones)
     * @param tableRef the table a subscription names
     * @return {@code true} if the app gate, the table's document gate and its configured gate all pass;
     *     always {@code false} before an activation has been indexed, or after one for a different app
     */
    public boolean canSubscribe(final Set<String> roles, final String tableRef) {
        final Policy current = policy;
        if (!current.indexed()) {
            // Before the first activation nothing is known, and "nothing is known" is not "nothing is
            // required". Denying here is visible; admitting is not.
            return false;
        }
        return satisfies(roles, current.appRoles())
                && satisfies(roles, current.tables().getOrDefault(tableRef, Set.of()))
                && satisfies(roles, requiredRoles(tableRef));
    }

    /**
     * Whether {@code roles} may read {@code tableRef} AND every table it reads (#203).
     *
     * <p>A virtual table's own {@code requiredRoles} is its door; its ROWS come from its inputs. So a
     * virtual table that declares no roles over a gated source hands out exactly the data the source's
     * gate exists to withhold, and checking the named table alone is the bypass — reachable by an
     * author simply forgetting a line. This is the composite every reader of a table asks, and it
     * lives here, in one implementation, because three callers ask it: the subscribe gate, the
     * role-downgrade sweep (through {@link #canKeep}, against the current and the committed contract) and
     * the {@code ACTION_PARAMS_GET} table check. A gate applied at admission
     * and not on downgrade holds only until someone's roles change, which is the one moment it exists
     * for; a gate applied at subscribe and not where a client-supplied {@code table_ref} reaches a
     * servicer that will read rows under it is the same hole with a different door.
     *
     * <p>{@code inputs}, not {@code closure} and not {@code reached()}. {@code reached} is derived
     * from params, so a virtual table that declares none has an empty one — and that is precisely the
     * laundering case. {@code closure} is the transitive PHYSICAL set, which drops intermediate
     * virtual tables by construction, so a requirement on one would gate nothing. {@code inputs} is
     * every table the pipeline reads at either kind. Empty for a physical table and for a null
     * contract (an unknown or unserved table), so this costs a physical subscribe nothing.
     *
     * <p><strong>What this does NOT cover</strong>, so it is not mistaken for coverage: the contract a
     * live subscription committed to is the one the sweep re-authorizes against, and
     * {@code VirtualScopeContract.Table.equals} projects the inputs out — so a republish that
     * re-points a virtual table at a differently-gated source with an identical output schema fences
     * nobody. Within doc 09 (which asks for the sweep on a ROLE change), and a gap — see #233.
     *
     * @param roles the session's roles (its token's realm roles, or DEV mode's configured ones)
     * @param tableRef the table a subscription names
     * @param contract the subscription's contract for {@code tableRef}, or null when it has none
     * @return {@code true} if {@link #canSubscribe} admits {@code tableRef} and every one of the
     *     contract's inputs
     */
    public boolean canRead(final Set<String> roles, final String tableRef,
            final VirtualScopeContract.@Nullable Table contract) {
        return canSubscribe(roles, tableRef)
                && (contract == null
                        || contract.inputs().stream().allMatch(input -> canSubscribe(roles, input)));
    }

    /**
     * Whether a LIVE subscription may keep running: {@link #canRead} of what its table reads NOW, and of
     * what it read when the subscription was admitted (#233).
     *
     * <p><strong>A subscription's gate is MONOTONIC over its life: a republish may ADD requirements to it
     * and never remove them.</strong> Two halves, and each closes something the other cannot.
     *
     * <p>NOW, because a republish that re-points a virtual table at a differently-gated source changes
     * nothing the activation fence compares — {@code VirtualScopeContract.Table.equals} projects the
     * input set out, and must, or a cosmetic rename of an intermediate would fence every subscriber of
     * the table above it. The reconcile reuses the retained output table when the schema is unchanged, so
     * the live subscription is not stranded on a detached table: it keeps its view and is re-fed from the
     * NEW inputs. Without this half it streams rows from a source the session may not read.
     *
     * <p>THEN, because every way the current view can be EMPTIER than the committed one would check fewer
     * inputs than the subscription was admitted against — a table this republish un-served, an id absent
     * from the new document, a read landing mid-activation. An incomplete view may never PERMIT, and
     * keeping the committed set as a floor closes all of those at once. The alternative was to prove that
     * {@code VirtualTableService.unserve}'s empty-schema fence had already run, and that fence is enqueued
     * on a pool — an ordering between two pooled tasks is not a thing to rest a gate on.
     *
     * <p>Costs one blip by design: a subscription whose roles shrink, on a table since re-pointed to
     * something it may read, is dropped where {@code current} alone would allow it. Its re-subscribe is
     * accepted against the current contract alone, so the floor binds only the live subscription.
     *
     * @param roles     the session's roles (its token's realm roles, or DEV mode's configured ones)
     * @param tableRef  the table the live subscription reads
     * @param current   what {@code tableRef} reads now, from the active contract
     * @param committed what it read when this subscription was admitted, or null when it remembered none
     * @return {@code true} if {@link #canRead} passes against both {@code current} and {@code committed}
     */
    public boolean canKeep(final Set<String> roles, final String tableRef,
            final VirtualScopeContract.Table current, final VirtualScopeContract.@Nullable Table committed) {
        return canRead(roles, tableRef, current) && canRead(roles, tableRef, committed);
    }

    /** Any-of: no requirement, or the session holds one of the required roles. */
    private static boolean satisfies(final Set<String> roles, final Set<String> required) {
        return required.isEmpty() || !Collections.disjoint(roles, required);
    }

    /**
     * The indexed policy: whose app it is, the app's gate, each table's gate, and whether anything has
     * been indexed at all.
     */
    private record Policy(String appId, Set<String> appRoles, Map<String, Set<String>> tables,
            boolean indexed) {
    }
}
