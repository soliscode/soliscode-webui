package com.soliscode.webui.transport.spi;

import com.soliscode.webui.common.field.FieldType;

/** A column's id and type (doc 07 table definition). */
public record ColumnSchema(String id, FieldType type) {}
