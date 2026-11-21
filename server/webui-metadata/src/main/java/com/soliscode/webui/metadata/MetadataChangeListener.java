/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

/**
 * A component notified when an Application Definition version is activated (metadata-service.md). The
 * Metadata Service calls {@link #onActivated} on every activation (initial publish + republish) and, when
 * a listener subscribes, once for the already-active version — so a listener need not care whether it
 * registered before or after the initial publish.
 *
 * <p>Used to make metadata activation drive runtime behaviour: the Plugin Host reconciles its data sources
 * from the definition's {@code dataSources[]} (ADR-0021 / O7). Implementations run on the activation path,
 * so they must return promptly and must not throw (the service logs and continues on a listener error).
 */
@FunctionalInterface
public interface MetadataChangeListener {

    /**
     * React to a newly-activated Application Definition version.
     *
     * @param definition the version that is now active for its app
     */
    void onActivated(AppDefinition definition);
}
