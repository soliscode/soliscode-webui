package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.ViewTypeCatalog;

/**
 * The deployment's view types (ADR-0045 D1/D6, #273): the core types plus every FIRST-PARTY panel pack
 * declaration on the classpath ({@code packs/<id>/pack.json}).
 *
 * <p>Operator-installed packs ({@code webui.packs.dir}) are deliberately not read yet. A pack the server
 * accepts must be one the client can render: first-party packs are compiled into the shell, operator
 * packs need the startup loader (#275), and reading them before it exists would let a document
 * publish clean and render nothing.
 *
 * <p>A declaration that does not parse fails the boot, naming the file: it is a build error in this
 * deployment, and the boot publish could not validate a view of its types anyway.
 */
@Configuration
public class ViewTypeConfiguration {

    static final String FIRST_PARTY_PATTERN = "classpath*:packs/*/pack.json";

    @Bean
    public ViewTypeCatalog viewTypeCatalog() {
        return load(FIRST_PARTY_PATTERN);
    }

    static ViewTypeCatalog load(final String pattern) {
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
        return ViewTypeCatalog.fromDeclarations(declarations);
    }
}
