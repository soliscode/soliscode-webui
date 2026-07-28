package com.soliscode.webui.monolith;

import java.util.LinkedHashSet;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataChangeListener;
import com.soliscode.webui.transport.spi.DemandPublisher;

/**
 * Declares the UI server's demanded table set from the active metadata (issue #45). A virtual table running
 * here reads physical source tables via taps, so the adapter must be told to feed those sources even when no
 * client subscribes to them directly. The demand set is therefore the sources this server serves directly
 * (its base) UNION every virtual table's transitive {@link VirtualTableCatalog.Compiled#physicalSourceClosure
 * physical-source closure}.
 *
 * <p>Recomputed on each activation — a republish that adds/removes a virtual table changes the closure — and
 * declared as the FULL set ({@link DemandPublisher#demand} is a full-set replace, so a source no longer
 * needed by any virtual table drops out). This listener is subscribed BEFORE the source reconciler, so the
 * demand is written to the bus before the host (re)starts sources.
 *
 * <p><b>Adapter-side adoption is poll-bounded on republish.</b> The plugin host's {@code DemandRouter} is
 * intentionally poll-based (it reconciles sources against the last <i>polled</i> demand so a never-polled
 * transient can't stick), so a source (re)started by the same republish catches up from the last poll and
 * converges to the just-declared demand on the next poll (~1s). This is only observable when a republish both
 * adds a virtual table AND (re)starts the physical source in its closure; the new source's data then appears
 * within one poll interval — an eventual-consistency window, not loss. Making the adapter adopt demand
 * synchronously (a push refresh when demand is written) is a tracked plugin-host follow-up (#45). At startup
 * the router is created after this demand is declared, so there is no such window.
 */
final class VirtualTableDemand implements MetadataChangeListener {

    private static final Logger log = LoggerFactory.getLogger(VirtualTableDemand.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DemandPublisher demandPublisher;
    private final Set<String> baseDemand;

    VirtualTableDemand(final DemandPublisher publisher, final Set<String> servedSources) {
        this.demandPublisher = publisher;
        this.baseDemand = Set.copyOf(servedSources);
    }

    @Override
    public void onActivated(final AppDefinition definition) {
        final Set<String> demand = new LinkedHashSet<>(baseDemand);
        try {
            VirtualTableSpecParser.parse(MAPPER.readTree(definition.json())).virtualTables().values()
                    .forEach(compiled -> demand.addAll(compiled.physicalSourceClosure()));
        } catch (final JsonProcessingException | RuntimeException e) {
            // The definition already passed the publish gate, so a failure here is unexpected — still declare
            // the base demand (the directly-served sources) rather than dropping demand entirely.
            log.warn("could not compute virtual-table demand for {} {}: {}",
                    definition.appId(), definition.version(), e.getMessage());
        }
        demandPublisher.demand(demand);
        log.info("declared demand for {} source table(s): {}", demand.size(), demand);
    }
}
