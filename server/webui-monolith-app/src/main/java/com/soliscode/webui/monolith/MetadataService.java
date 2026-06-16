package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataRepository;

/**
 * Hosts the Metadata Service (doc 07) for the monolith: validates + publishes the bundled
 * Application Definition at startup (fail-fast if it is invalid) and serves the active version over
 * METADATA_GET (doc 08). Container-instantiated endpoints reach it via {@link #instance()}; the full
 * service (multiple apps, publish API, METADATA_UPDATE) arrives with M3 tasks 13–14.
 */
@Component
public final class MetadataService {

    private static final Logger log = LoggerFactory.getLogger(MetadataService.class);
    private static final String BUNDLED = "/metadata/dev-harness.json";
    private static volatile MetadataService instance;

    private final MetadataRepository repository = new MetadataRepository();

    @PostConstruct
    void publishBundled() {
        final AppDefinition published = repository.publish(read(BUNDLED));
        instance = this;
        log.info("metadata published: app={} version={} etag={}",
                published.appId(), published.version(), published.etag());
    }

    /** The running service, or null before startup (container-instantiated endpoints use this). */
    public static MetadataService instance() {
        return instance;
    }

    /** The active Application Definition for an app, if published. */
    public Optional<AppDefinition> active(final String appId) {
        return repository.active(appId);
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
