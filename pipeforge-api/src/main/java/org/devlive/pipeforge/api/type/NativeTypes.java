/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.table.Column;

/**
 * The column options that carry native types (protocol review N3): the type a column has in its
 * system, and the mark of a native type the connector cannot read as such.
 */
@Evolving
public final class NativeTypes {

    /** The native type of a column as its system writes it, e.g. {@code BIGINT UNSIGNED}. */
    public static final String NATIVE_TYPE = "native-type";

    /**
     * Marks a column whose native type the connector does not support: its values are read as
     * text or bytes; the value is the native type.
     */
    public static final String UNSUPPORTED_NATIVE_TYPE = "unsupported-native-type";

    private NativeTypes() {}

    /** {@code column} with its native type. */
    public static Column withNativeType(Column column, String nativeType) {
        Map<String, String> options = new HashMap<>(column.options());
        options.put(NATIVE_TYPE, nativeType);
        return new Column(column.name(), column.type(), column.comment(), column.defaultValue(), options);
    }

    /**
     * A column of an unsupported native type, read as {@code readAs} ({@code STRING} or
     * {@code BYTES}) and marked.
     */
    public static Column unsupported(String name, DataType readAs, String nativeType) {
        if (readAs.root() != TypeRoot.STRING && readAs.root() != TypeRoot.BYTES) {
            throw new IllegalArgumentException("An unsupported native type is read as STRING or BYTES, not " + readAs);
        }
        return new Column(
                name, readAs, null, null, Map.of(NATIVE_TYPE, nativeType, UNSUPPORTED_NATIVE_TYPE, nativeType));
    }

    /** The native type of a column, if its connector recorded one. */
    public static Optional<String> nativeType(Column column) {
        return Optional.ofNullable(column.options().get(NATIVE_TYPE));
    }

    /** Whether the connector could not read the native type of the column as such. */
    public static boolean isUnsupported(Column column) {
        return column.options().containsKey(UNSUPPORTED_NATIVE_TYPE);
    }
}
