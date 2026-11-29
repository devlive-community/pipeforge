/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.table.Column;

/**
 * The type mapping of one system (unified schema design, section 2): native columns to logical
 * ones when reading, logical columns to native ones when writing or creating tables, and the
 * value converters of each column. Each dialect or connector provides its own, in its plugin.
 *
 * @param <NativeT> how the system describes a column, e.g. a JDBC column type with its size
 */
@Evolving
public interface TypeConverter<NativeT> {

    /**
     * The logical column of a native one. A type the converter does not know is read as
     * {@code STRING} or {@code BYTES} and marked with {@link NativeTypes#UNSUPPORTED_NATIVE_TYPE}.
     */
    Column toLogical(NativeT nativeColumn);

    /**
     * The native column to write a logical one into, after the type hints of the sink. A column
     * that fits no native type follows {@code type.lossy}: it fails with {@code PF-TYPE-0001} or
     * {@code PF-TYPE-0002}, or is written as a string.
     */
    NativeT toNative(Column logical, TypeHints hints);

    /** The converter of the values the system returns for {@code nativeColumn} into logical values. */
    ValueConverter reader(Column logical, NativeT nativeColumn);

    /** The converter of logical values into the values the system takes for {@code nativeColumn}. */
    ValueConverter writer(Column logical, NativeT nativeColumn);
}
