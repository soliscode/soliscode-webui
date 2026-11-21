/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.List;
import java.util.Objects;

/**
 * A virtual table's definition (doc 07 §Tables): its id, the left source table its pipeline reads from,
 * and the ordered pipeline of {@link StageSpec stages}. The typed form the
 * {@link VirtualTablePipelineFactory} compiles into a runnable {@link OperatorPipeline}; the Metadata
 * Service produces it from the JSON definition.
 *
 * @param id          the virtual table id
 * @param sourceTable the left (streaming) source table the pipeline starts from
 * @param pipeline    the ordered operator stages
 */
public record VirtualTableSpec(String id, String sourceTable, List<StageSpec> pipeline) {

    /**
     * Validates the components and copies the pipeline.
     *
     * @throws IllegalArgumentException if the pipeline is empty
     */
    public VirtualTableSpec {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sourceTable, "sourceTable");
        pipeline = List.copyOf(Objects.requireNonNull(pipeline, "pipeline"));
        if (pipeline.isEmpty()) {
            throw new IllegalArgumentException("virtual table '" + id + "' has an empty pipeline");
        }
    }
}
