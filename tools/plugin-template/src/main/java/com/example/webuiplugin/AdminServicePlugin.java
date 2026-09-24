package com.example.webuiplugin;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * A PULL source — the shape for config data behind a request/response API (REST, RPC, a query).
 *
 * <p><strong>Read {@code webui-plugin-rest} first.</strong> It is an in-repo REST-backed source and it
 * already solves the part that is easy to get wrong: it builds a JDK {@code HttpClient} in
 * {@code start()} and closes it in {@code stop()} — a client that owns a selector thread and a worker
 * pool, with a lifetime matched to the source's rather than to {@code init}. Copy that shape.
 *
 * <p>What it is NOT is a template for the table: it declares {@code QUERY} and {@code COMMAND}, not
 * {@code SNAPSHOT}, so it answers ad-hoc queries rather than serving a streaming table. This class is
 * the pull-table half; its HTTP lifecycle is the half to take from there.
 *
 * <p>It implements {@link #snapshot} and nothing else. The host drives it on the table's declared
 * {@code refreshMs}, on a scheduler it owns, diffs the answer against what it already holds, and turns
 * that into record/patch/delete traffic. You keep no timer, no prior state and no diff — that is the
 * bargain, and it is why a pull source is the cheaper shape when the data can be fetched.
 *
 * <p><strong>The diff has a contract.</strong> Return the whole scope in any order and it is diffed by
 * key. If you cannot — you hit a row cap — say so with {@code truncated()}: a truncated answer never
 * generates deletes, because the rows beyond the cut say nothing about themselves. A truncating source
 * must also be STABLY ordered, or each read picks a different arbitrary subset and the diff churns.
 *
 * <p><strong>A key change is a delete plus an insert</strong>, so a {@link RecordKey} must identify the
 * same entity across reads. If your entity's identity is a composite, put the composite in the key.
 */
public final class AdminServicePlugin implements DataSourcePlugin {

    /** Must match the `plugin` field of a `dataSource` in the metadata document. */
    public static final String PLUGIN_ID = "example.admin";

    /**
     * MUST EQUAL the {@code solis.spi.version} property in the POM. Discovery compares the manifest
     * header against this with {@code equals}, not a compatibility check, and a mismatch refuses the
     * jar. Two files, no build-time check — which is what the packaging IT is for.
     */
    private static final Version SPI_VERSION = Version.of(0, 5, 0);

    private PluginContext ctx;

    /** Public no-arg constructor: discovery instantiates reflectively. */
    public AdminServicePlugin() {
    }

    @Override
    public PluginDescriptor descriptor() {
        // SNAPSHOT alone declares a pull source. `supportedParams` is what this plugin can be SCOPED
        // by: the host refuses at start a table declaring a param not listed here, so the declaration
        // and the code cannot drift silently.
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), SPI_VERSION,
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("venue"), Set.of());
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        // Read config here: context.config() carries the `config` map of the metadata `dataSource`,
        // with ${ENV} already resolved. Fail LOUDLY for a missing required value — a source that
        // starts without its base URL is one that fails on every read with no explanation.
    }

    @Override
    public void start() {
        // Nothing to start for a pull source: the host owns the cadence.
    }

    @Override
    public void stop() {
        // Release anything init/start acquired — an HTTP client, a connection. Nothing may be
        // delivered to a listener after this returns.
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        // The SCOPE, if the table declares params. Hand this object back unchanged if you ever call
        // ctx.invalidate(...) — scopes compare by value AND value type, so a rebuilt map does not match.
        final String venue = request.params().has("venue") ? request.params().getString("venue") : null;

        // PARAMS ARE UNTRUSTED INPUT. This one reaches your admin service, so confine it the way a
        // path or a query fragment would be confined: validate against what you serve, never
        // concatenate it into a URL or a query. Whatever you refuse, refuse it on EVERY read — the
        // subscribe-time check is a message, not the boundary.
        final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        // ... call the admin service; put one FieldMap per row, keyed by its identity ...

        final Iterator<Map.Entry<RecordKey, FieldMap>> iterator = rows.entrySet().iterator();
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return iterator;
            }

            @Override
            public boolean truncated() {
                return false;   // true if you cut the answer — see the class javadoc
            }

            @Override
            public void close() {
                // Release anything the read held open. Called whether or not the rows were drained.
            }
        };
    }

    /**
     * Why this scope cannot be served, or empty (ADR-0035 §6). Optional, and ADVISORY.
     *
     * <p>It is never a substitute for validating in {@code snapshot}: the host may not call it at all,
     * abandons a slow answer, and a scope legitimate when it was opened can stop being so.
     *
     * <p><strong>Return ONE reason per kind of refusal.</strong> A reason that discriminates among
     * failures tells a caller what exists where it may not look — if "you may not read that" and "that
     * is not there" read differently, the message is an existence oracle. Log the detail; return the
     * constant. Never render an exception: a {@code FileSystemException}'s message is the path.
     */
    @Override
    public java.util.Optional<String> refuseScope(final TableSpec table, final FieldMap params) {
        return java.util.Optional.empty();
    }

    @Override
    public HealthStatus health() {
        // Polled by the supervisor; may be called concurrently with anything, including stop().
        return HealthStatus.up();
    }
}
