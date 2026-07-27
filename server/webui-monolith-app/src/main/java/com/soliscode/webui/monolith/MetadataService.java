package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataChangeListener;
import com.soliscode.webui.metadata.MetadataError;
import com.soliscode.webui.metadata.MetadataRepository;
import com.soliscode.webui.metadata.MetadataValidationException;
import com.soliscode.webui.protocol.v1.MetadataUpdate;
import com.soliscode.webui.protocol.v1.MsgType;

/**
 * Hosts the Metadata Service (doc 07) for the monolith: validates + publishes the bundled
 * Application Definition at startup (fail-fast if it is invalid), serves the active version over
 * METADATA_GET, and pushes METADATA_UPDATE to connected clients when a new version is published
 * (doc 08; live adoption, M3 task 14). Container-instantiated endpoints reach it via {@link #instance()}.
 */
@Component
public final class MetadataService {

    private static final Logger log = LoggerFactory.getLogger(MetadataService.class);
    /** The default bundled definition; overridden by `webui.metadata.bundled` (e.g. the `demo` profile). */
    private static final String DEFAULT_BUNDLED = "/metadata/dev-harness.json";
    /** A second bundled definition (adds a view) used by the dev republish endpoint to exercise live adoption. */
    private static final String BUNDLED_UPDATE = "/metadata/dev-harness-v2.json";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static volatile MetadataService instance;

    private final MetadataRepository repository = new MetadataRepository();
    private final String bundledPath;
    private volatile String activeAppId = "";
    // Components notified on activation (e.g. the Plugin Host source reconciler, ADR-0021 / O7). A new
    // subscriber is immediately reconciled against the active version, so registration order vs the initial
    // publish doesn't matter.
    private final List<MetadataChangeListener> listeners = new CopyOnWriteArrayList<>();

    MetadataService(@Value("${webui.metadata.bundled:" + DEFAULT_BUNDLED + "}") final String bundled) {
        this.bundledPath = bundled;
    }

    @PostConstruct
    synchronized void publishBundled() {
        final String json = read(bundledPath);
        validateVirtualTables(json); // fail-fast at startup on a type-broken virtual table
        final AppDefinition published = repository.publish(json);
        // Set the active app id BEFORE publishing `instance`: audit and theme scoping now derive their
        // app id from activeAppId(), and a caller that saw a non-null instance with a still-blank id would
        // silently fall back to an untrusted/blank scope. Publish the fully-initialized object or nothing.
        this.activeAppId = published.appId();
        instance = this;
        activateCommands(published);
        log.info("metadata published: app={} version={} etag={}",
                published.appId(), published.version(), published.etag());
    }

    /** The active application's id (single-app monolith); the audience scope for notifications. */
    public String activeAppId() {
        return activeAppId;
    }

    /**
     * Register a change listener notified on every activation, and immediately reconciled against the
     * currently active version (if any) so it need not race the initial publish. Used to make metadata
     * activation drive the Plugin Host's data sources (ADR-0021 / O7).
     */
    public synchronized void subscribe(final MetadataChangeListener listener) {
        listeners.add(listener);
        repository.active(activeAppId).ifPresent(active -> notify(listener, active));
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
            log.warn("metadata change listener failed for {} {}: {}",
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
            log.warn("command catalog not activated for {} {}: {}",
                    definition.appId(), definition.version(), e.getMessage());
        }
    }

    /** The running service, or null before startup (container-instantiated endpoints use this). */
    public static MetadataService instance() {
        return instance;
    }

    /** The active Application Definition for an app, if published. */
    public Optional<AppDefinition> active(final String appId) {
        return repository.active(appId);
    }

    /**
     * Publishes a new active version and pushes METADATA_UPDATE to every connected session so clients
     * adopt it live (doc 05). The update carries the new version + etag; clients re-fetch via
     * METADATA_GET (publishing the same version twice is idempotent — versions are immutable).
     */
    public synchronized AppDefinition publishAndNotify(final String json) {
        // synchronized (with subscribe/publishBundled) so concurrent republishes activate + notify listeners
        // in a single serialized order — the host never reconciles to an older definition after a newer one.
        // Semantic-check the virtual tables BEFORE repository.publish activates the version, so a type-broken
        // pipeline is rejected and the previously active version stays in force (repository.publish is the
        // atomic activation point — never reached on a bad definition).
        validateVirtualTables(json);
        final AppDefinition published = repository.publish(json);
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
        log.info("metadata updated (pushed METADATA_UPDATE): app={} version={} etag={}",
                published.appId(), published.version(), published.etag());
        return published;
    }

    /** Dev/diagnostic: republish the bundled "v2" definition (adds a view) to exercise live adoption. */
    public AppDefinition publishBundledUpdate() {
        return publishAndNotify(read(BUNDLED_UPDATE));
    }

    /** Dev/diagnostic: re-publish + re-activate the configured baseline definition (push METADATA_UPDATE). */
    public AppDefinition publishBundledBaseline() {
        return publishAndNotify(read(bundledPath));
    }

    /**
     * The publish-time semantic gate for virtual tables (#45): compile every {@code type: virtual} table
     * through {@link VirtualTableSpecParser} (which runs the view engine's authoritative type-check), so a
     * definition with a type-broken pipeline — a bad CEL expression, a mistyped join, a non-numeric
     * aggregate, an ill-formed key — is rejected here as a {@link MetadataValidationException}, BEFORE the
     * atomic {@link MetadataRepository#publish}. Malformed JSON is left to the structural validator inside
     * publish. Runs on the same thread as publish, so a rejection leaves the active version untouched.
     */
    private static void validateVirtualTables(final String json) {
        final JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (final JsonProcessingException e) {
            return; // not parseable as JSON — repository.publish's structural validator surfaces it
        }
        try {
            VirtualTableSpecParser.parse(root);
        } catch (final IllegalArgumentException e) {
            throw new MetadataValidationException(
                    List.of(new MetadataError("/tables", "virtual table: " + e.getMessage())));
        }
    }

    private static String read(final String resource) {
        try (InputStream in = MetadataService.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("missing bundled metadata: " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new UncheckedIOException("failed to read " + resource, e);
        }
    }
}
