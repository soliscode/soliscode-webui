package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.ViewTypeCatalog;

/**
 * The deployment's view types (ADR-0045 D1/D6): the core types, every FIRST-PARTY panel pack declaration
 * on the classpath ({@code packs/<id>/pack.json}, #273/#274), and every OPERATOR pack in
 * {@code webui.packs.dir} (#275), which the client loads from {@code /packs} at startup.
 *
 * <p>A declaration that does not parse fails the boot, naming the file: it is a build or install error,
 * and the boot publish could not validate a view of its types anyway. So does an id two packs share,
 * naming both, whichever kinds they are: an operator pack cannot replace a first-party one.
 */
@Configuration
public class ViewTypeConfiguration {

    static final String FIRST_PARTY_PATTERN = "classpath*:packs/*/pack.json";

    @Bean
    public OperatorPacks operatorPacks(@Value("${webui.packs.dir:}") final String dir) {
        return OperatorPacks.read(dir);
    }

    @Bean
    public ViewTypeCatalog viewTypeCatalog(final OperatorPacks operatorPacks) {
        return load(FIRST_PARTY_PATTERN, operatorPacks);
    }

    /** The shipped catalog with no operator packs (tests, and the first-party-only deployment). */
    ViewTypeCatalog viewTypeCatalog() {
        return load(FIRST_PARTY_PATTERN, OperatorPacks.none());
    }

    static ViewTypeCatalog load(final String pattern) {
        return load(pattern, OperatorPacks.none());
    }

    static ViewTypeCatalog load(final String pattern, final OperatorPacks operatorPacks) {
        final ObjectMapper mapper = new ObjectMapper();
        final Map<String, JsonNode> declarations = new LinkedHashMap<>();
        try {
            for (final Resource r : new PathMatchingResourcePatternResolver().getResources(pattern)) {
                try (InputStream in = r.getInputStream()) {
                    declarations.put(r.getDescription(), mapper.readTree(in));
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read panel pack declarations (" + pattern + ")", e);
        }
        operatorPacks.packs().values().forEach(p -> declarations.put(p.origin(), p.declaration()));
        // Name BOTH origins of a shared id: the catalog alone could name only the id.
        final Map<String, String> originById = new LinkedHashMap<>();
        declarations.forEach((origin, json) -> {
            final String id = json.path("id").asText("");
            final String other = originById.putIfAbsent(id, origin);
            if (other != null && !id.isEmpty()) {
                throw new IllegalArgumentException("two panel packs declare the id '" + id + "': " + other
                        + " and " + origin);
            }
        });
        return ViewTypeCatalog.fromDeclarations(declarations);
    }
}
