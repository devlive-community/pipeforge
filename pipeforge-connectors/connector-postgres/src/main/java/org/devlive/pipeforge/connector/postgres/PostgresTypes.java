/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.postgres;

import java.math.BigDecimal;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.devlive.pipeforge.api.type.DataType;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.api.type.TypeRoot;
import org.devlive.pipeforge.connector.jdbc.JdbcColumn;
import org.devlive.pipeforge.connector.jdbc.JdbcTypeConverter;
import org.devlive.pipeforge.connector.jdbc.JdbcTypeSettings;
import org.jspecify.annotations.Nullable;

/**
 * PostgreSQL's types, as the mapping table {@code type-mapping.yaml} of the plugin lists them:
 *
 * <ul>
 *   <li>{@code timestamptz} is an instant ({@code TIMESTAMP_LTZ}), {@code timestamp} a local time;
 *       an instant written into a {@code timestamp} is the local time of the job's time zone;
 *   <li>{@code json} and {@code jsonb} are {@code JSON}; {@code numeric} without a precision or with
 *       more than 38 digits is {@code STRING}, which keeps every digit and {@code NaN};
 *   <li>{@code uuid}, {@code interval}, {@code money}, network addresses, bit strings, {@code xml}
 *       and {@code timetz} are their text; arrays of numbers, booleans and text are {@code ARRAY};
 *   <li>written: unbounded strings as {@code text}, {@code JSON} as {@code jsonb}, {@code INT8} as
 *       {@code smallint}; fractional seconds stop at 6 digits.
 * </ul>
 */
public final class PostgresTypes extends JdbcTypeConverter {

    /** Types read as their text: exact, and written back the same way. */
    static final Set<String> TEXT_TYPES = Set.of(
            "uuid",
            "interval",
            "money",
            "inet",
            "cidr",
            "macaddr",
            "macaddr8",
            "bit",
            "varbit",
            "xml",
            "timetz",
            "tsvector",
            "tsquery");

    /** The element types of arrays the dialect reads and writes, by PostgreSQL name. */
    static final Map<String, DataType> ARRAY_ELEMENTS = Map.of(
            "bool", DataTypes.BOOLEAN(),
            "int2", DataTypes.INT16(),
            "int4", DataTypes.INT32(),
            "int8", DataTypes.INT64(),
            "float4", DataTypes.FLOAT32(),
            "float8", DataTypes.FLOAT64(),
            "text", DataTypes.STRING(),
            "varchar", DataTypes.STRING());

    /** The fractional digits PostgreSQL keeps. */
    static final int MAX_FRACTION = 6;

    public PostgresTypes(String dialect, JdbcTypeSettings settings) {
        super(dialect, settings);
    }

    @Override
    protected @Nullable DataType logical(JdbcColumn column) {
        String type = column.typeName().toLowerCase(Locale.ROOT);
        if (type.equals("timestamptz")) {
            return DataTypes.TIMESTAMP_LTZ(Math.min(9, column.scale()));
        }
        if (type.equals("json") || type.equals("jsonb")) {
            return DataTypes.JSON();
        }
        if (type.equals("numeric") && (column.size() <= 0 || column.size() > DataTypes.MAX_DECIMAL_PRECISION)) {
            return DataTypes.STRING();
        }
        if (type.equals("uuid")) {
            return DataTypes.STRING(36);
        }
        if (TEXT_TYPES.contains(type)) {
            return DataTypes.STRING();
        }
        if (type.startsWith("_")) {
            DataType element = ARRAY_ELEMENTS.get(type.substring(1));
            // an array of other elements is read as its text
            return element == null ? null : DataTypes.ARRAY(element);
        }
        return super.logical(column);
    }

    @Override
    protected @Nullable Object fetch(ResultSet rs, int index, DataType type, String column) throws SQLException {
        if (type.root() != TypeRoot.ARRAY) {
            return super.fetch(rs, index, type, column);
        }
        Array array = rs.getArray(index);
        if (array == null) {
            return null;
        }
        try {
            Object[] values = (Object[]) array.getArray();
            List<Object> list = new ArrayList<>(values.length);
            for (Object value : values) {
                list.add(element(value, type.elementType()));
            }
            return list;
        } finally {
            array.free();
        }
    }

    /** An element of an array as the engine represents its type. */
    private static @Nullable Object element(@Nullable Object value, DataType type) {
        if (!(value instanceof Number number)) {
            return value;
        }
        return switch (type.root()) {
            case INT16 -> number.shortValue();
            case INT32 -> number.intValue();
            case INT64 -> number.longValue();
            case FLOAT32 -> number.floatValue();
            case FLOAT64 -> number.doubleValue();
            case DECIMAL -> number instanceof BigDecimal decimal ? decimal : new BigDecimal(number.toString());
            default -> value;
        };
    }

    /**
     * pgjdbc reads a text value whole whatever the setter, and takes a stream of bytes only with an
     * int length: text is bound as a string, bytes as a stream of their length.
     */
    @Override
    protected void bindLarge(
            PreparedStatement statement, int index, org.devlive.pipeforge.api.row.LobRef lob, DataType type)
            throws SQLException {
        if (lob.text()) {
            statement.setString(index, (String) lob.materialize());
            return;
        }
        if (lob.length() > Integer.MAX_VALUE) {
            throw new SQLException("a bytea value of " + lob.length() + " bytes is larger than PostgreSQL takes");
        }
        try {
            statement.setBinaryStream(
                    index, org.devlive.pipeforge.connector.jdbc.JdbcStreams.track(lob.open()), (int) lob.length());
        } catch (java.io.IOException e) {
            throw new SQLException("cannot open a large value: " + e.getMessage(), e);
        }
    }

    @Override
    protected void bind(PreparedStatement statement, int index, Object value, DataType type) throws SQLException {
        if (type.root() != TypeRoot.ARRAY) {
            super.bind(statement, index, value, type);
            return;
        }
        statement.setArray(
                index,
                statement.getConnection().createArrayOf(arrayElement(type.elementType()), ((List<?>) value).toArray()));
    }

    /** The PostgreSQL name of an array's element type. */
    static String arrayElement(DataType element) {
        return switch (element.root()) {
            case BOOLEAN -> "bool";
            case INT8, INT16 -> "int2";
            case INT32 -> "int4";
            case INT64 -> "int8";
            case FLOAT32 -> "float4";
            case FLOAT64 -> "float8";
            case DECIMAL -> "numeric";
            case STRING -> "text";
            default -> throw new IllegalArgumentException("the postgres dialect cannot write arrays of " + element);
        };
    }

    @Override
    protected int sqlType(DataType type) {
        return type.root() == TypeRoot.ARRAY ? Types.ARRAY : super.sqlType(type);
    }

    @Override
    protected @Nullable JdbcColumn nativeOf(DataType type) {
        return switch (type.root()) {
            case BOOLEAN -> column(Types.BOOLEAN, "boolean", 0, 0);
            case INT8, INT16 -> column(Types.SMALLINT, "smallint", 0, 0);
            case INT32 -> column(Types.INTEGER, "integer", 0, 0);
            case INT64 -> column(Types.BIGINT, "bigint", 0, 0);
            case FLOAT32 -> column(Types.REAL, "real", 0, 0);
            case FLOAT64 -> column(Types.DOUBLE, "double precision", 0, 0);
            case DECIMAL -> column(Types.NUMERIC, "numeric", type.precision(), type.scale());
            case STRING -> type.length() == null
                    ? column(Types.VARCHAR, "text", 0, 0)
                    : column(Types.VARCHAR, "varchar", length(type.length()), 0);
            case JSON -> column(Types.OTHER, "jsonb", 0, 0);
            case BYTES -> column(Types.BINARY, "bytea", 0, 0);
            case DATE -> column(Types.DATE, "date", 0, 0);
            case TIME -> column(Types.TIME, "time", 0, Math.min(MAX_FRACTION, type.precision()));
            case TIMESTAMP -> column(Types.TIMESTAMP, "timestamp", 0, Math.min(MAX_FRACTION, type.precision()));
            case TIMESTAMP_LTZ -> column(
                    Types.TIMESTAMP_WITH_TIMEZONE, "timestamptz", 0, Math.min(MAX_FRACTION, type.precision()));
            case ARRAY -> ARRAY_ELEMENTS.containsValue(type.elementType().nullable())
                            || type.elementType().root() == TypeRoot.INT8
                    ? column(Types.ARRAY, "_" + arrayElement(type.elementType()), 0, 0)
                    : null;
            default -> null;
        };
    }

    /** {@code timestamptz} holds instants; the driver reports it as {@code TIMESTAMP}. */
    @Override
    protected boolean zoned(JdbcColumn column) {
        return column.typeName().equalsIgnoreCase("timestamptz") || super.zoned(column);
    }

    @Override
    public String ddl(JdbcColumn column) {
        String name = column.typeName();
        if (name.equals("text")) {
            return name;
        }
        if (name.startsWith("_")) {
            return name.substring(1) + "[]";
        }
        return super.ddl(column);
    }
}
