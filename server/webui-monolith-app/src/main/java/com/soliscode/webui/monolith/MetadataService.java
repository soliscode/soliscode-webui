/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.annotation.PostConstruct;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataChangeListener;
import com.soliscode.webui.metadata.MetadataError;
import com.soliscode.webui.metadata.MetadataRepository;
import com.soliscode.webui.metadata.MetadataValidationException;
import com.soliscode.webui.metadata.ValidationInputs;
import com.soliscode.webui.metadata.ViewTypeCatalog;
import com.soliscode.webui.protocol.generated.v1.MetadataUpdate;
import com.soliscode.webui.protocol.generated.v1.MsgType;

/**
 * Hosts the Metadata Service (doc 07) for the monolith: validates + publishes the bundled
 * Application Definition at startup (fail-fast if it is invalid), serves the active version over
 * METADATA_GET, and pushes METADATA_UPDATE to connected clients when a new version is published
 * (doc 08; live adoption, M3 task 14). Container-instantiated endpoints reach it via {@link #instance()}.
 */
@Component
public final class MetadataService {

    private static final Logger LOG = LoggerFactory.getLogger(MetadataService.class);
    /** The prefix that makes {@code webui.metadata.bundled} a filesystem path rather than a resource. */
    private static final String FILE_PREFIX = "file:";
    /** The default bundled definition; overridden by `webui.metadata.bundled` (e.g. the `demo` profile). */
    private static final String DEFAULT_BUNDLED = "/metadata/dev-harness.json";
    /** The leading `major.minor` of an app version — the two parts the derived "v2" version bumps. */
    private static final Pattern APP_VERSION = Pattern.compile("^(\\d{1,9})\\.(\\d{1,9})");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static volatile @Nullable MetadataService instance;

    private final MetadataRepository repository = new MetadataRepository();
    /** Serializes publishes and subscribes, so the listeners see activations in one order. */
    private final Object publishLock = new Object();
    /**
     * Injected, NOT reached through a static accessor (ADR-0035 §7).
     *
     * <p>The accessor idiom used elsewhere in this package has no ordering guarantee against this
     * class's {@code @PostConstruct}, and this file already null-guards exactly that pattern two
     * methods below. A null guard here would mean the principal check silently does not run at
     * STARTUP — the consumer whose failure is a server that will not boot, and the one this check
     * exists to reach. Constructor injection is resolved before {@code @PostConstruct}, so the
     * capability is guaranteed present.
     */
    private final SessionClaims sessionClaims;
    private final String bundledPath;
    private volatile String activeAppId = "";
    // Components notified on activation (e.g. the Plugin Host source reconciler, ADR-0021 / O7). A new
    // subscriber is immediately reconciled against the active version, so registration order vs the initial
    // publish doesn't matter.
    private final List<MetadataChangeListener> listeners = new CopyOnWriteArrayList<>();
    /**
     * The view types this deployment renders (ADR-0045 D6, #273): core plus installed packs. A
     * constructor input for the {@link #sessionClaims} reason above: the boot publish reads it.
     */
    private final ViewTypeCatalog viewTypes;

    MetadataService(@Value("${webui.metadata.bundled:" + DEFAULT_BUNDLED + "}") final String bundled,
            final SessionClaims claims, final ViewTypeCatalog catalog) {
        this.bundledPath = bundled;
        this.sessionClaims = claims;
        this.viewTypes = catalog;
    }

    @PostConstruct
    void publishBundled() {
        synchronized (publishLock) {
            final String json = read(bundledPath);
            final ValidationInputs inputs = validateVirtualTables(json, viewTypes); // fail-fast on a broken vtable
            validateSourceParams(json);  // ...and on a principal param the session cannot supply
            final AppDefinition published = repository.publish(json, inputs);
            // Set the active app id BEFORE publishing `instance`: audit and theme scoping now derive their
            // app id from activeAppId(), and a caller that saw a non-null instance with a still-blank id would
            // silently fall back to an untrusted/blank scope. Publish the fully-initialized object or nothing.
            this.activeAppId = published.appId();
            activateCommands(published);
            LOG.info("metadata published: app={} version={} etag={}",
                    published.appId(), published.version(), published.etag());
        }
        instance = this;   // last, and outside the lock, which guards this object and not a static
    }

    /**
     * The active application's id (single-app monolith); the audience scope for notifications.
     *
     * @return the app id of the most recently published definition
     */
    public String activeAppId() {
        return activeAppId;
    }

    /**
     * Register a change listener notified on every activation, and immediately reconciled against the
     * currently active version (if any) so it need not race the initial publish. Used to make metadata
     * activation drive the Plugin Host's data sources (ADR-0021 / O7).
     *
     * @param listener the listener; a RuntimeException it throws is logged and does not stop the other
     *     listeners or the publish
     */
    public void subscribe(final MetadataChangeListener listener) {
        synchronized (publishLock) {
            listeners.add(listener);
            repository.active(activeAppId).ifPresent(active -> notify(listener, active));
        }
    }

    private void notifyListeners(final AppDefinition definition) {
        for (final MetadataChangeListener listener : listeners) {
            notify(listener, definition);
        }
    }

    private static void notify(final MetadataChangeListener listener, final AppDefinition definition) {
        try {
            listener.onActivated(definition);
        } catch (final RuntimeException e) {
            LOG.warn("metadata change listener failed for {} {}: {}",
                    definition.appId(), definition.version(), e.getMessage());
        }
    }

    /**
     * Recompile the command catalog from a newly-activated definition onto the running command service, so
     * commands become routable on metadata activation/hot-swap (command-router.md). Best-effort: a command
     * that fails to compile is logged and the prior catalog is kept rather than failing the metadata
     * publish (the definition itself already passed validation).
     */
    private static void activateCommands(final AppDefinition definition) {
        final MarketDataBackend backend = MarketDataBackend.instance();
        if (backend == null || backend.commandService() == null) {
            return;   // backend not started yet; it compiles the active catalog itself at startup
        }
        try {
            backend.commandService().activate(CommandCatalog.compile(definition));
        } catch (final RuntimeException e) {
            LOG.warn("command catalog not activated for {} {}: {}",
                    definition.appId(), definition.version(), e.getMessage());
        }
    }

    /**
     * The running service, or null before startup (container-instantiated endpoints use this).
     *
     * @return the service once the bundled definition is published, or {@code null} before
     */
    public static @Nullable MetadataService instance() {
        return instance;
    }

    /**
     * The active Application Definition for an app, if published.
     *
     * @param appId the application id, as declared in the definition's {@code app.id}
     * @return the app's active version, or empty if none has been published
     */
    public Optional<AppDefinition> active(final String appId) {
        return repository.active(appId);
    }

    /**
     * Publishes a new active version and pushes METADATA_UPDATE to every connected session so clients
     * adopt it live (doc 05). The update carries the new version + etag; clients re-fetch via
     * METADATA_GET (publishing the same version twice is idempotent — versions are immutable).
     *
     * @param json the Application Definition as JSON
     * @return the definition now active: the one just stored, or the identical one already published
     *     under that version
     * @throws MetadataValidationException if the definition is invalid, or its version is already
     *     published with different content; the previously active version stays in force
     */
    public AppDefinition publishAndNotify(final String json) {
        synchronized (publishLock) {
            // Locked (with subscribe/publishBundled) so concurrent republishes activate + notify listeners
            // in a single serialized order — the host never reconciles to an older definition after a newer one.
            // Semantic-check the virtual tables BEFORE repository.publish activates the version, so a type-broken
            // pipeline is rejected and the previously active version stays in force (repository.publish is the
            // atomic activation point — never reached on a bad definition).
            final ValidationInputs inputs = validateVirtualTables(json, viewTypes);
            validateSourceParams(json);
            final AppDefinition published = repository.publish(json, inputs);
            // Keep the active id in step with what was just published. Audit rows and per-app theme/settings
            // scoping are derived from activeAppId(), so a republish under a different app id would otherwise
            // leave every subsequent write attributed to the PREVIOUS app. Set before notifying, so a listener
            // (or a command routed off the back of the notification) already sees the new id.
            this.activeAppId = published.appId();
            // Reconcile data sources BEFORE recompiling commands and telling clients, so a command routed after
            // the update doesn't briefly target a not-yet-started source (O7).
            notifyListeners(published);
            activateCommands(published);
            final SessionManager sessions = SessionManager.instance();
            if (sessions != null) {
                sessions.broadcast(MsgType.MSG_TYPE_METADATA_UPDATE, MetadataUpdate.newBuilder()
                        .setAppId(published.appId())
                        .setVersion(published.version())
                        .setEtag(published.etag())
                        .build());
            }
            LOG.info("metadata updated (pushed METADATA_UPDATE): app={} version={} etag={}",
                    published.appId(), published.version(), published.etag());
            return published;
        }
    }

    /**
     * Dev/diagnostic: republish the derived "v2" definition (see {@link #bundledUpdateJson}).
     *
     * @return the definition now active
     * @throws MetadataValidationException if the derived definition is refused at publish
     */
    public AppDefinition publishBundledUpdate() {
        return publishAndNotify(bundledUpdateJson(read(bundledPath)));
    }

    /**
     * Dev/diagnostic: publish the baseline plus {@code extraPanels} (#275: the probe panel pack's panels,
     * which the bundled document must never name, since a boot without that pack installed would refuse
     * it). Validated like any publish; {@link #publishBundledBaseline} restores the baseline.
     *
     * @param extraPanels a JSON array of panel definitions appended to the baseline's panels
     * @return the definition now active
     * @throws IllegalArgumentException if {@code extraPanels} is not an array
     * @throws MetadataValidationException if the extended definition is refused at publish
     */
    public AppDefinition publishBundledExtended(final JsonNode extraPanels) {
        return publishAndNotify(extendedJson(read(bundledPath), extraPanels));
    }

    /**
     * Dev/diagnostic: re-publish + re-activate the configured baseline definition (push METADATA_UPDATE).
     *
     * @return the definition now active
     * @throws MetadataValidationException if the baseline is refused at publish
     */
    public AppDefinition publishBundledBaseline() {
        return publishAndNotify(read(bundledPath));
    }

    /**
     * A `principal` param must name a claim the session can supply, as its declared type (§7).
     *
     * <p>A RECONCILE rule, not a publish one, and this is the monolith-side hook that makes it one:
     * the rule joins a document to something outside it, which publish — in a module that can see
     * neither this class nor the session — cannot evaluate. It is an INSTANCE method for the same
     * reason the capability is injected rather than looked up.
     *
     * <p>Without it the failure is invisible in the worst way: a `decimal` or `int64` principal param
     * publishes clean, reconciles clean, and then rejects every subscribe for every session, with the
     * author never told and the user told something they cannot act on. That is the "publishes clean,
     * serves nothing" shape, and refusing the declaration is what turns it into a message someone
     * gets.
     */
    private void validateSourceParams(final String json) {
        final JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (final JsonProcessingException e) {
            return; // not parseable — repository.publish's structural validator surfaces it
        }
        final List<MetadataError> errors = new ArrayList<>();
        for (final JsonNode table : root.path("tables")) {
            for (final JsonNode param : table.path("params")) {
                if (!ScopeParam.PROVENANCE_PRINCIPAL.equals(param.path("provenance").asText(""))) {
                    continue;
                }
                final String id = param.path("id").asText("");
                final String declared = param.path("type").asText("string");
                final String supplied = sessionClaims.typeFor(id).orElse(null);
                final String where = "/tables/" + table.path("id").asText("") + "/params/" + id;
                if (supplied == null) {
                    errors.add(new MetadataError(where, "the session cannot supply a claim named '"
                            + id + "', so this principal param can never be scoped"));
                } else if (!supplied.equals(declared)) {
                    errors.add(new MetadataError(where, "the session supplies claim '" + id + "' as "
                            + supplied + ", not " + declared + " — every subscribe would be rejected"));
                }
            }
        }
        if (!errors.isEmpty()) {
            throw new MetadataValidationException(errors);
        }
    }

    /**
     * The publish-time semantic gate for virtual tables (#45): compile every {@code type: virtual} table
     * through {@link VirtualTableSpecParser} (which runs the view engine's authoritative type-check), so a
     * definition with a type-broken pipeline — a bad CEL expression, a mistyped join, a non-numeric
     * aggregate, an ill-formed key — is rejected here as a {@link MetadataValidationException}, BEFORE the
     * atomic {@link MetadataRepository#publish}. Runs on the same thread as publish, so a rejection leaves
     * the active version untouched.
     *
     * <p>It returns what the compile learned that the validator needs: every virtual table's output
     * schema (ADR-0045 D6, #272), kept rather than discarded, so a chart bound to a virtual table is
     * checked by the one validator.
     */
    static ValidationInputs validateVirtualTables(final String json, final ViewTypeCatalog types) {
        final JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (final JsonProcessingException e) {
            // Not parseable as JSON: repository.publish's structural validator surfaces it, and refuses
            // before any check could use the (empty, but authoritative) schemas.
            return ValidationInputs.of(Map.of(), types);
        }
        final VirtualTableCatalog catalog;
        try {
            catalog = VirtualTableSpecParser.parse(root);
        } catch (final IllegalArgumentException e) {
            // Kept: the parser still throws for a document-level problem it cannot attribute to one
            // table. A per-table failure arrives as a refusal below, not as an exception.
            throw new MetadataValidationException(
                    List.of(new MetadataError("/tables", "virtual table: " + e.getMessage())));
        }
        if (!catalog.refusals().isEmpty()) {
            // EVERY refused table, not the first. This gate is what makes a refusing catalog
            // unpublishable, so it has to move in the same change as the parser's per-table
            // isolation (#188): isolating `parse` without reading `refusals()` here would turn a
            // refusal into a clean publish, which is the fail-open #193 describes — created rather
            // than fixed. One MetadataError per table, which is the list model this exception
            // already has and what lets an author fix a document in one pass.
            throw new MetadataValidationException(catalog.refusals().values().stream()
                    .map(reason -> new MetadataError("/tables", "virtual table: " + reason))
                    .toList());
        }
        final Map<String, Map<String, FieldType>> schemas = new LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> schemas.put(id, compiled.outputSchema()));
        return ValidationInputs.of(schemas, types);
    }

    /**
     * The definition named by {@code webui.metadata.bundled} — from the classpath, or from a FILE.
     *
     * <p>The file form exists because an application supplying its own panels could not supply its own
     * definition (#218): this only ever read {@code getResourceAsStream}, so the property could name a
     * resource inside the monolith jar and nothing else, and a plugin jar is isolated and cannot
     * contribute one. Rebuilding the monolith was the only route.
     *
     * <p>A bare path keeps the classpath behaviour exactly, so the default and every existing profile are
     * untouched. Both forms log which source was loaded, because "it silently used the bundled one" is
     * the failure an operator would otherwise debug by guessing — and the three callers (startup, the dev
     * republish, the dev reset) all go through here, so a file-backed definition works for all of them.
     */
    static String read(final String resource) {
        if (resource.startsWith(FILE_PREFIX)) {
            final Path path = Path.of(resource.substring(FILE_PREFIX.length()));
            if (!Files.isRegularFile(path)) {
                // Fail startup rather than fall back to the bundled definition: an operator who named a
                // file meant it, and quietly serving different panels is worse than not starting.
                throw new IllegalStateException("missing metadata file: " + path.toAbsolutePath()
                        + " (from webui.metadata.bundled=" + resource + ")");
            }
            try {
                final String json = Files.readString(path, StandardCharsets.UTF_8);
                LOG.info("loaded metadata from file {}", path.toAbsolutePath());
                return json;
            } catch (final IOException e) {
                throw new UncheckedIOException("failed to read metadata file " + path.toAbsolutePath(), e);
            }
        }
        try (InputStream in = MetadataService.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("missing bundled metadata: " + resource);
            }
            final String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            LOG.info("loaded metadata from classpath resource {}", resource);
            return json;
        } catch (final IOException e) {
            throw new UncheckedIOException("failed to read " + resource, e);
        }
    }

    /**
     * The dev "v2" definition: the ACTIVE baseline plus exactly two ADDITIVE deltas — a {@code lastUpdate}
     * column on the open prices view, and a new {@code panel.top-movers} — republished under a new app
     * version. Derived here rather than bundled as a second file (#164).
     *
     * <p>v2 used to be a hand-maintained copy of the whole document. As the baseline grew — every action,
     * row action and dropdown of ADR-0019/ADR-0029 — the copy silently did not, so republishing it had
     * come to REMOVE all of that from the open prices panel. That made the change breaking, which is
     * exactly what {@code live-readopt.spec} exists to distinguish from an additive one: the acceptance
     * test for adopting an additive change in place was publishing a breaking change and asserting, for
     * months, that the shell failed to adopt it. Two deltas expressed AS two deltas cannot drift.
     *
     * <p>Every anchor it edits is required: a baseline without them throws rather than silently
     * publishing an unpatched copy, which is the same failure in a quieter form. That makes the method
     * specific to the dev-harness baseline — which is what the dev republish endpoint is scoped to.
     */
    static String bundledUpdateJson(final String baselineJson) {
        final JsonNode parsed;
        try {
            parsed = MAPPER.readTree(baselineJson);
        } catch (final JsonProcessingException e) {
            throw new IllegalStateException("baseline metadata is not valid JSON", e);
        }
        if (!(parsed instanceof final ObjectNode root)) {
            throw new IllegalStateException("baseline metadata is not a JSON object");
        }
        final ObjectNode app = object(root.get("app"), "app");
        app.put("version", nextMinor(app.path("version").asText(null)));
        final ArrayNode panels = array(root.get("panels"), "panels");
        final ObjectNode prices = panel(panels, "panel.prices");
        array(prices.at("/view/config/columns"), "panel.prices view columns")
                .add(MAPPER.createObjectNode().put("ref", "lastUpdate").put("width", 220));
        panels.add(topMoversPanel());
        return root.toString();
    }

    /**
     * The baseline with {@code extraPanels} appended. Published versions are immutable, so the version is
     * derived from the CONTENT: the baseline's minor + 2 (+ 1 is the {@link #bundledUpdateJson}
     * derivation's) and a patch from a hash of the panels, so a different panel set is a different
     * version rather than a refused re-publish, and the same set republishes idempotently.
     */
    static String extendedJson(final String baselineJson, final JsonNode extraPanels) {
        if (!extraPanels.isArray()) {
            throw new IllegalArgumentException("'panels' must be an array of panel definitions");
        }
        final ObjectNode root;
        try {
            root = (ObjectNode) MAPPER.readTree(baselineJson);
        } catch (final JsonProcessingException | ClassCastException e) {
            throw new IllegalStateException("baseline metadata is not a JSON object", e);
        }
        final ObjectNode app = object(root.get("app"), "app");
        final String minor = nextMinor(nextMinor(app.path("version").asText(null)));
        final int patch = (extraPanels.toString().hashCode() & Integer.MAX_VALUE) % 1_000_000;
        app.put("version", minor.substring(0, minor.lastIndexOf('.') + 1) + patch);
        final ArrayNode panels = array(root.get("panels"), "panels");
        extraPanels.forEach(panels::add);
        return root.toString();
    }

    /**
     * The version the derived document publishes under: the BASELINE's minor, bumped.
     *
     * <p>A constant here would be a second copy of the baseline's version, which is the coupling this
     * whole method exists to remove. Published versions are immutable, so a baseline that ever reached
     * that constant would make the republish a no-op or a conflict — and `live-readopt.spec` would stop
     * testing adoption without failing, which is how the file this replaced went wrong in the first
     * place.
     */
    private static String nextMinor(final String version) {
        final Matcher matched = APP_VERSION.matcher(version == null ? "" : version);
        if (!matched.find()) {
            throw new IllegalStateException("baseline metadata has no major.minor app version: " + version);
        }
        return matched.group(1) + "." + (Integer.parseInt(matched.group(2)) + 1) + ".0";
    }

    /** The added panel: a second view over the same table, absent from the baseline. */
    private static ObjectNode topMoversPanel() {
        final ObjectNode columns = MAPPER.createObjectNode();
        final ArrayNode cols = columns.putArray("columns");
        cols.addObject().put("ref", "symbol");
        cols.addObject().put("ref", "price").put("flashOnChange", true);
        columns.putArray("defaultSort").addObject().put("column", "price").put("dir", "desc");
        final ObjectNode view = MAPPER.createObjectNode();
        view.put("type", "table").put("table", "prices").set("config", columns);
        final ObjectNode panel = MAPPER.createObjectNode();
        panel.put("id", "panel.top-movers").put("title", "Top Movers").set("view", view);
        return panel;
    }

    private static ObjectNode object(final JsonNode node, final String what) {
        if (node instanceof final ObjectNode obj) {
            return obj;
        }
        throw new IllegalStateException("baseline metadata has no object at: " + what);
    }

    private static ArrayNode array(final JsonNode node, final String what) {
        if (node instanceof final ArrayNode arr) {
            return arr;
        }
        throw new IllegalStateException("baseline metadata has no array at: " + what);
    }

    private static ObjectNode panel(final ArrayNode panels, final String id) {
        for (final JsonNode panel : panels) {
            if (panel instanceof final ObjectNode obj && id.equals(obj.path("id").asText(null))) {
                return obj;
            }
        }
        throw new IllegalStateException("baseline metadata has no panel: " + id);
    }
}
