/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.mysql;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Locale;
import org.devlive.pipeforge.api.type.DataType;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.api.type.TypeRoot;
import org.devlive.pipeforge.connector.jdbc.JdbcColumn;
import org.devlive.pipeforge.connector.jdbc.JdbcTypeConverter;
import org.devlive.pipeforge.connector.jdbc.JdbcTypeSettings;
import org.jspecify.annotations.Nullable;

/**
 * MySQL's types, as the mapping table {@code type-mapping.yaml} of the plugin lists them:
 *
 * <ul>
 *   <li>unsigned integers take the next wider type, {@code BIGINT UNSIGNED} a {@code DECIMAL(20,
 *       0)}; {@code YEAR} is {@code INT16}; {@code BIT(n)} with more than one bit {@code BYTES};
 *   <li>{@code TIMESTAMP}, which MySQL stores in UTC, is an instant ({@code TIMESTAMP_LTZ}) while
 *       {@code DATETIME} is a local time; an instant written into a {@code DATETIME} is the local
 *       time of the job's time zone;
 *   <li>the zero date {@code 0000-00-00} reads as {@code type.zero-date} says;
 *   <li>strings up to 16,383 characters are written as {@code VARCHAR}, longer ones as {@code
 *       LONGTEXT}; fractional seconds stop at 6 digits.
 * </ul>
 */
public final class MySqlTypes extends JdbcTypeConverter {

    /** The longest {@code VARCHAR} of a utf8mb4 table, in characters. */
    static final int MAX_VARCHAR = 16_383;

    /** The longest {@code VARBINARY}, in bytes. */
    static final int MAX_VARBINARY = 65_535;

    /** The fractional digits MySQL keeps. */
    static final int MAX_FRACTION = 6;

    public MySqlTypes(String dialect, JdbcTypeSettings settings) {
        super(dialect, settings);
    }

    @Override
    protected @Nullable DataType logical(JdbcColumn column) {
        String type = column.typeName().toUpperCase(Locale.ROOT);
        boolean unsigned = type.contains("UNSIGNED");
        if (type.startsWith("TINYINT") && unsigned) {
            return DataTypes.INT16();
        }
        if ((type.startsWith("SMALLINT") || type.startsWith("MEDIUMINT")) && unsigned) {
            return DataTypes.INT32();
        }
        if (type.startsWith("MEDIUMINT")) {
            return DataTypes.INT32();
        }
        if (type.startsWith("INT") && unsigned) {
            return DataTypes.INT64();
        }
        if (type.startsWith("BIGINT") && unsigned) {
            return DataTypes.DECIMAL(20, 0);
        }
        return switch (type) {
            case "YEAR" -> DataTypes.INT16();
            case "BIT" -> column.size() > 1 ? DataTypes.BYTES() : DataTypes.BOOLEAN();
            case "JSON" -> DataTypes.JSON();
            case "TIMESTAMP" -> DataTypes.TIMESTAMP_LTZ(fraction(column, 19));
            case "DATETIME" -> DataTypes.TIMESTAMP(fraction(column, 19));
            case "TIME" -> DataTypes.TIME(fraction(column, 8));
            default -> super.logical(column);
        };
    }

    /**
     * The fractional digits of a time type. Connector/J reports them only in the display size: {@code
     * hh:mm:ss.fff} is 12 for a {@code TIME(3)}, whose whole part is 8 characters.
     */
    private static int fraction(JdbcColumn column, int whole) {
        if (column.scale() > 0) {
            return column.scale();
        }
        return column.size() > whole + 1 ? Math.min(9, column.size() - whole - 1) : 0;
    }

    /** A zero date fails the getter: it reads as {@code type.zero-date} says. */
    @Override
    protected @Nullable Object fetch(ResultSet rs, int index, DataType type, String column) throws SQLException {
        if (type.root() != TypeRoot.DATE
                && type.root() != TypeRoot.TIMESTAMP
                && type.root() != TypeRoot.TIMESTAMP_LTZ) {
            return super.fetch(rs, index, type, column);
        }
        try {
            return super.fetch(rs, index, type, column);
        } catch (SQLException e) {
            if (!zeroDate(e)) {
                throw e;
            }
            return settings().zeroDate().value(column, type.root());
        }
    }

    /** Whether Connector/J refused a zero date. */
    static boolean zeroDate(SQLException error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("zero date")) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected @Nullable JdbcColumn nativeOf(DataType type) {
        return switch (type.root()) {
            case BOOLEAN -> column(Types.BIT, "BOOLEAN", 1, 0);
            case INT32 -> column(Types.INTEGER, "INT", 0, 0);
            case FLOAT32 -> column(Types.REAL, "FLOAT", 0, 0);
            case FLOAT64 -> column(Types.DOUBLE, "DOUBLE", 0, 0);
            case STRING -> type.length() == null || length(type.length()) > MAX_VARCHAR
                    ? column(Types.LONGVARCHAR, "LONGTEXT", 0, 0)
                    : column(Types.VARCHAR, "VARCHAR", length(type.length()), 0);
            case BYTES -> type.length() == null || type.length() > MAX_VARBINARY
                    ? column(Types.LONGVARBINARY, "LONGBLOB", 0, 0)
                    : column(Types.VARBINARY, "VARBINARY", type.length(), 0);
            case JSON -> column(Types.LONGVARCHAR, "JSON", 0, 0);
            case TIME -> column(Types.TIME, "TIME", 0, Math.min(MAX_FRACTION, type.precision()));
            case TIMESTAMP -> column(Types.TIMESTAMP, "DATETIME", 0, Math.min(MAX_FRACTION, type.precision()));
            case TIMESTAMP_LTZ -> column(Types.TIMESTAMP, "TIMESTAMP", 0, Math.min(MAX_FRACTION, type.precision()));
            case ARRAY, MAP, ROW -> null;
            default -> super.nativeOf(type);
        };
    }

    /** MySQL counts characters; utf8mb4 takes up to 4 bytes a character. */
    @Override
    protected int maxBytesPerCharacter() {
        return 4;
    }

    /** {@code TIMESTAMP} holds instants: Connector/J converts them into the session's zone, UTC. */
    @Override
    protected boolean zoned(JdbcColumn column) {
        return column.typeName().equalsIgnoreCase("TIMESTAMP") || super.zoned(column);
    }

    @Override
    public String ddl(JdbcColumn column) {
        if (column.typeName().equals("BOOLEAN") || column.typeName().equals("JSON")) {
            return column.typeName();
        }
        return super.ddl(column);
    }

    /**
     * Connector/J builds the whole statement in memory and writes nothing for a character stream
     * without a length: large text is bound as a string; bytes stay a stream.
     */
    @Override
    protected void bindLarge(
            java.sql.PreparedStatement statement, int index, org.devlive.pipeforge.api.row.LobRef lob, DataType type)
            throws SQLException {
        if (lob.text()) {
            statement.setString(index, (String) lob.materialize());
            return;
        }
        super.bindLarge(statement, index, lob, type);
    }
}
