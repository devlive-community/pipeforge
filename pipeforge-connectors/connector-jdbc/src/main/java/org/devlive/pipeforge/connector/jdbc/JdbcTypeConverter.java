/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataType;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.api.type.LossyPolicy;
import org.devlive.pipeforge.api.type.NativeTypes;
import org.devlive.pipeforge.api.type.TypeConverter;
import org.devlive.pipeforge.api.type.TypeHints;
import org.devlive.pipeforge.api.type.TypeRoot;
import org.devlive.pipeforge.api.type.ValueConverter;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * The types of a database through JDBC (unified schema design, section 2): the ANSI mapping of
 * the standard {@link Types}, which dialects extend with their own types. A converter is made for
 * a node with its {@link JdbcTypeSettings}; its readers and writers are made once per column.
 *
 * <ul>
 *   <li>a type the dialect does not know is read as its text ({@code STRING}) and marked {@code
 *       unsupported-native-type};
 *   <li>{@code TIMESTAMP_LTZ} is an instant: written into a column without a time zone it is the
 *       local time of the job's time zone, and a {@code TIMESTAMP} written into a column with one
 *       is taken in that zone;
 *   <li>the native type a column is written as is its type hint, else the dialect's default; a
 *       type that does not fit follows {@code type.lossy}.
 * </ul>
 */
public class JdbcTypeConverter implements TypeConverter<JdbcColumn> {

    /** Strings at least this long are unbounded; drivers report their maximum for unbounded types. */
    protected static final int UNBOUNDED_LENGTH = 1_000_000_000;

    private static final Pattern NATIVE = Pattern.compile(
            "\\s*([A-Za-z][A-Za-z0-9_ ]*?)\\s*(?:\\(\\s*(\\d+)\\s*(?:,\\s*(\\d+)\\s*)?\\))?\\s*([A-Za-z ]*)\\s*");

    /** The {@link Types} code of the common native type names, for type hints. */
    private static final Map<String, Integer> SQL_TYPES = Map.ofEntries(
            Map.entry("BOOLEAN", Types.BOOLEAN),
            Map.entry("BOOL", Types.BOOLEAN),
            Map.entry("BIT", Types.BIT),
            Map.entry("TINYINT", Types.TINYINT),
            Map.entry("SMALLINT", Types.SMALLINT),
            Map.entry("INT2", Types.SMALLINT),
            Map.entry("MEDIUMINT", Types.INTEGER),
            Map.entry("INT", Types.INTEGER),
            Map.entry("INTEGER", Types.INTEGER),
            Map.entry("INT4", Types.INTEGER),
            Map.entry("BIGINT", Types.BIGINT),
            Map.entry("INT8", Types.BIGINT),
            Map.entry("REAL", Types.REAL),
            Map.entry("FLOAT4", Types.REAL),
            Map.entry("FLOAT", Types.FLOAT),
            Map.entry("DOUBLE", Types.DOUBLE),
            Map.entry("DOUBLE PRECISION", Types.DOUBLE),
            Map.entry("FLOAT8", Types.DOUBLE),
            Map.entry("DECIMAL", Types.DECIMAL),
            Map.entry("NUMERIC", Types.NUMERIC),
            Map.entry("CHAR", Types.CHAR),
            Map.entry("CHARACTER", Types.CHAR),
            Map.entry("VARCHAR", Types.VARCHAR),
            Map.entry("CHARACTER VARYING", Types.VARCHAR),
            Map.entry("NVARCHAR", Types.NVARCHAR),
            Map.entry("TEXT", Types.LONGVARCHAR),
            Map.entry("TINYTEXT", Types.LONGVARCHAR),
            Map.entry("MEDIUMTEXT", Types.LONGVARCHAR),
            Map.entry("LONGTEXT", Types.LONGVARCHAR),
            Map.entry("CLOB", Types.CLOB),
            Map.entry("BINARY", Types.BINARY),
            Map.entry("VARBINARY", Types.VARBINARY),
            Map.entry("BLOB", Types.BLOB),
            Map.entry("TINYBLOB", Types.LONGVARBINARY),
            Map.entry("MEDIUMBLOB", Types.LONGVARBINARY),
            Map.entry("LONGBLOB", Types.LONGVARBINARY),
            Map.entry("BYTEA", Types.BINARY),
            Map.entry("DATE", Types.DATE),
            Map.entry("TIME", Types.TIME),
            Map.entry("DATETIME", Types.TIMESTAMP),
            Map.entry("TIMESTAMP", Types.TIMESTAMP),
            Map.entry("TIMESTAMPTZ", Types.TIMESTAMP_WITH_TIMEZONE),
            Map.entry("TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE),
            Map.entry("JSON", Types.OTHER),
            Map.entry("JSONB", Types.OTHER));

    private final String dialect;
    private final JdbcTypeSettings settings;

    public JdbcTypeConverter(String dialect, JdbcTypeSettings settings) {
        this.dialect = dialect;
        this.settings = settings;
    }

    public JdbcTypeSettings settings() {
        return settings;
    }

    // ------------------------------------------------------------------ reading

    @Override
    public Column toLogical(JdbcColumn column) {
        DataType type = logical(column);
        if (type == null) {
            return NativeTypes.unsupported(
                    column.name(),
                    column.nullable() ? DataTypes.STRING() : DataTypes.STRING().notNull(),
                    column.typeName());
        }
        // the native type goes with the column, for explain and the field mapper's match-type
        return NativeTypes.withNativeType(
                Column.of(column.name(), column.nullable() ? type : type.notNull()), ddl(column));
    }

    /**
     * The logical type of a native column, nullable; {@code null} when the dialect does not know
     * it. Dialects add their own types and fall back to this ANSI mapping.
     */
    protected @Nullable DataType logical(JdbcColumn column) {
        return switch (column.sqlType()) {
            case Types.BIT, Types.BOOLEAN -> DataTypes.BOOLEAN();
            case Types.TINYINT -> DataTypes.INT8();
            case Types.SMALLINT -> DataTypes.INT16();
            case Types.INTEGER -> DataTypes.INT32();
            case Types.BIGINT -> DataTypes.INT64();
            case Types.REAL -> DataTypes.FLOAT32();
            case Types.FLOAT, Types.DOUBLE -> DataTypes.FLOAT64();
            case Types.NUMERIC, Types.DECIMAL -> decimal(column.size(), column.scale());
            case Types.CHAR, Types.NCHAR, Types.VARCHAR, Types.NVARCHAR -> bounded(column.size())
                    ? DataTypes.STRING(column.size())
                    : DataTypes.STRING();
            case Types.LONGVARCHAR, Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB -> DataTypes.STRING();
            case Types.BINARY, Types.VARBINARY -> bounded(column.size())
                    ? DataTypes.BYTES(column.size())
                    : DataTypes.BYTES();
            case Types.LONGVARBINARY, Types.BLOB -> DataTypes.BYTES();
            case Types.DATE -> DataTypes.DATE();
            case Types.TIME, Types.TIME_WITH_TIMEZONE -> DataTypes.TIME(Math.min(9, column.scale()));
            case Types.TIMESTAMP -> DataTypes.TIMESTAMP(Math.min(9, column.scale()));
            case Types.TIMESTAMP_WITH_TIMEZONE -> DataTypes.TIMESTAMP_LTZ(Math.min(9, column.scale()));
            default -> null;
        };
    }

    protected static boolean bounded(int size) {
        return size > 0 && size < UNBOUNDED_LENGTH;
    }

    /** A {@code DECIMAL}; one without a precision, or wider than 38 digits, holds as much as fits. */
    protected static DataType decimal(int precision, int scale) {
        int max = DataTypes.MAX_DECIMAL_PRECISION;
        if (precision <= 0 || precision > max) {
            return DataTypes.DECIMAL(max, Math.max(0, Math.min(scale, max)));
        }
        return DataTypes.DECIMAL(precision, Math.max(0, Math.min(scale, precision)));
    }

    /** Converts what {@link #fetch} returns into the logical value; identity unless a type needs more. */
    @Override
    public ValueConverter reader(Column logical, JdbcColumn nativeColumn) {
        return readConverter(logical.type());
    }

    /** The conversion of fetched values of a logical type. */
    protected ValueConverter readConverter(DataType type) {
        return switch (type.root()) {
            case DECIMAL -> value ->
                    value == null ? null : ((BigDecimal) value).setScale(type.scale(), RoundingMode.UNNECESSARY);
            case TIMESTAMP_LTZ -> value -> switch (value) {
                case null -> null;
                case OffsetDateTime time -> time.toInstant();
                    // a column without a time zone read as an instant: in the job's zone
                case LocalDateTime local -> local.atZone(settings.zone()).toInstant();
                default -> value;
            };
            default -> ValueConverter.identity();
        };
    }

    /** The reader of a column: fetches its value with the getter of its type, then converts it. */
    public JdbcValueReader valueReader(Column logical) {
        DataType type = logical.type();
        ValueConverter convert = readConverter(type);
        return (rs, index) -> {
            Object value = fetch(rs, index, type, logical.name());
            if (value == null || rs.wasNull()) {
                return null;
            }
            try {
                return convert.convert(value);
            } catch (SQLException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new SQLException(e);
            }
        };
    }

    /** The value of a column with the JDBC getter of its logical type. */
    protected @Nullable Object fetch(ResultSet rs, int index, DataType type, String column) throws SQLException {
        return switch (type.root()) {
            case BOOLEAN -> rs.getBoolean(index);
            case INT8 -> rs.getByte(index);
            case INT16 -> rs.getShort(index);
            case INT32 -> rs.getInt(index);
            case INT64 -> rs.getLong(index);
            case FLOAT32 -> rs.getFloat(index);
            case FLOAT64 -> rs.getDouble(index);
            case DECIMAL -> rs.getBigDecimal(index);
            case STRING, JSON -> rs.getString(index);
            case BYTES -> rs.getBytes(index);
            case DATE -> rs.getObject(index, LocalDate.class);
            case TIME -> rs.getObject(index, LocalTime.class);
            case TIMESTAMP -> rs.getObject(index, LocalDateTime.class);
            case TIMESTAMP_LTZ -> rs.getObject(index, OffsetDateTime.class);
            default -> rs.getObject(index);
        };
    }

    // ------------------------------------------------------------------ writing

    /**
     * The native column a logical one is written as: its type hint, else {@link #nativeOf}; a type
     * that does not fit follows {@code type.lossy}, and one the dialect has no type for is written
     * as a string under {@code allow}.
     *
     * @throws PipeForgeException {@code PF-TYPE-0001} or {@code PF-TYPE-0002} under {@code fail}
     */
    @Override
    public JdbcColumn toNative(Column logical, TypeHints hints) {
        return toNative(null, logical, hints);
    }

    /** {@link #toNative(Column, TypeHints)} for a column of {@code table}, which column hints name. */
    public JdbcColumn toNative(@Nullable TableId table, Column logical, TypeHints hints) {
        return toNative(table, logical, hints, new java.util.ArrayList<>());
    }

    /**
     * {@link #toNative(TableId, Column, TypeHints)}, adding to {@code warnings} what happens to the
     * values of a column that does not fit under {@code type.lossy: warn} or {@code allow}.
     */
    public JdbcColumn toNative(
            @Nullable TableId table, Column logical, TypeHints hints, java.util.List<String> warnings) {
        return map(table, logical, hints, warnings).column();
    }

    /**
     * A native column and what chose it: {@code mapping table}, the type hint that matched, as
     * {@code type-hints.columns: <pattern>} or {@code type-hints.rules[i]: <logical>}, or {@code
     * type.lossy: allow} for a column written as a string.
     */
    public record Mapped(JdbcColumn column, String rule) {}

    /** {@link #toNative(TableId, Column, TypeHints, java.util.List)} with what chose the type. */
    public Mapped map(@Nullable TableId table, Column logical, TypeHints hints, java.util.List<String> warnings) {
        DataType type = logical.type();
        TypeHints.Hit hit = null;
        if (table != null) {
            hit = hints.resolve(table, logical).orElse(null);
        } else {
            // without a table only the rules apply
            for (int i = 0; i < hints.rules().size() && hit == null; i++) {
                TypeHints.Rule rule = hints.rules().get(i);
                if (rule.logical().matches(type)) {
                    hit = new TypeHints.Hit(rule.nativeType(), "rules[" + i + "]: " + rule.logical());
                }
            }
        }
        String rule = hit != null ? "type-hints." + hit.source() : "mapping table";
        JdbcColumn chosen =
                hit != null ? parseNative(logical.name(), hit.nativeType(), type.isNullable()) : nativeOf(type);
        if (chosen == null) {
            if (settings.lossy() != LossyPolicy.ALLOW) {
                throw PipeForgeException.of(ErrorCode.TYPE_UNSUPPORTED)
                        .param("column", logical.name())
                        .param("type", type.toString())
                        .param("target", dialect)
                        .param("reason", "the " + dialect + " dialect has no type for it")
                        .build();
            }
            warnings.add("column '" + logical.name() + "' of type " + type + " has no " + dialect
                    + " type and is written as a string (type.lossy: allow)");
            return new Mapped(
                    named(logical.name(), nativeOf(DataTypes.STRING()), type.isNullable()), "type.lossy: allow");
        }
        DataType back = logical(chosen);
        if (back == null) {
            // a hint the dialect cannot read back: the user's choice
            return new Mapped(named(logical.name(), chosen, type.isNullable()), rule);
        }
        LossyPolicy.Resolution resolution = settings.lossy().resolve(logical.name(), type, back);
        if (resolution.warning() != null) {
            warnings.add(resolution.warning());
        }
        if (resolution.type().root() == TypeRoot.STRING && back.root() != TypeRoot.STRING) {
            chosen = nativeOf(resolution.type());
            rule = "type.lossy: allow";
        }
        return new Mapped(named(logical.name(), chosen, type.isNullable()), rule);
    }

    private static JdbcColumn named(String name, @Nullable JdbcColumn column, boolean nullable) {
        if (column == null) {
            throw new IllegalStateException("the dialect has no type for strings");
        }
        return new JdbcColumn(name, column.sqlType(), column.typeName(), column.size(), column.scale(), nullable);
    }

    /**
     * The default native type of a logical one, named {@code c}; {@code null} when the dialect has
     * none. ANSI: the standard names, {@code CLOB} and {@code BLOB} for unbounded strings and bytes.
     */
    protected @Nullable JdbcColumn nativeOf(DataType type) {
        return switch (type.root()) {
            case BOOLEAN -> column(Types.BOOLEAN, "BOOLEAN", 0, 0);
            case INT8 -> column(Types.TINYINT, "TINYINT", 0, 0);
            case INT16 -> column(Types.SMALLINT, "SMALLINT", 0, 0);
            case INT32 -> column(Types.INTEGER, "INTEGER", 0, 0);
            case INT64 -> column(Types.BIGINT, "BIGINT", 0, 0);
            case FLOAT32 -> column(Types.REAL, "REAL", 0, 0);
            case FLOAT64 -> column(Types.DOUBLE, "DOUBLE PRECISION", 0, 0);
            case DECIMAL -> column(Types.DECIMAL, "DECIMAL", type.precision(), type.scale());
            case STRING -> type.length() == null
                    ? column(Types.CLOB, "CLOB", 0, 0)
                    : column(Types.VARCHAR, "VARCHAR", length(type.length()), 0);
            case JSON -> column(Types.CLOB, "CLOB", 0, 0);
            case BYTES -> type.length() == null
                    ? column(Types.BLOB, "BLOB", 0, 0)
                    : column(Types.VARBINARY, "VARBINARY", type.length(), 0);
            case DATE -> column(Types.DATE, "DATE", 0, 0);
            case TIME -> column(Types.TIME, "TIME", 0, type.precision());
            case TIMESTAMP -> column(Types.TIMESTAMP, "TIMESTAMP", 0, type.precision());
            case TIMESTAMP_LTZ -> column(
                    Types.TIMESTAMP_WITH_TIMEZONE, "TIMESTAMP WITH TIME ZONE", 0, type.precision());
            default -> null;
        };
    }

    /** A native column named {@code c}, to be renamed by {@link #toNative}. */
    protected static JdbcColumn column(int sqlType, String typeName, int size, int scale) {
        return new JdbcColumn("c", sqlType, typeName, size, scale, true);
    }

    /** The native length of a string of {@code characters}: bytes for a target that counts bytes. */
    protected int length(int characters) {
        return (int)
                Math.min(Integer.MAX_VALUE, settings.lengthUnit().nativeLength(characters, maxBytesPerCharacter()));
    }

    /** The widest character of the target's character set, in bytes: 4 for UTF-8. */
    protected int maxBytesPerCharacter() {
        return 4;
    }

    /**
     * A native type as a type hint writes it, e.g. {@code VARCHAR(255)} or {@code DECIMAL(38,10)},
     * as a column; the {@link Types} code is that of the name, or {@code OTHER}.
     */
    protected JdbcColumn parseNative(String name, String text, boolean nullable) {
        Matcher matcher = NATIVE.matcher(text);
        if (!matcher.matches()) {
            throw PipeForgeException.of(ErrorCode.TYPE_HINT_INVALID)
                    .param("hint", text)
                    .param("reason", "write a native type, e.g. VARCHAR(255) or DECIMAL(38,10)")
                    .build();
        }
        String base = (matcher.group(1)
                        + (matcher.group(4).isBlank()
                                ? ""
                                : " " + matcher.group(4).strip()))
                .toUpperCase(Locale.ROOT)
                .replaceAll("\\s+", " ");
        int first = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
        int second = matcher.group(3) == null ? 0 : Integer.parseInt(matcher.group(3));
        int sqlType = SQL_TYPES.getOrDefault(base, Types.OTHER);
        boolean temporal =
                sqlType == Types.TIME || sqlType == Types.TIMESTAMP || sqlType == Types.TIMESTAMP_WITH_TIMEZONE;
        return new JdbcColumn(name, sqlType, base, temporal ? 0 : first, temporal ? first : second, nullable);
    }

    /**
     * The native type of a column as DDL writes it: {@code VARCHAR(255)}, {@code DECIMAL(10, 2)},
     * {@code TIMESTAMP(3)}, {@code TIMESTAMP(3) WITH TIME ZONE}.
     */
    public String ddl(JdbcColumn column) {
        String name = column.typeName();
        return switch (column.sqlType()) {
            case Types.DECIMAL, Types.NUMERIC -> column.size() > 0
                    ? name + "(" + column.size() + ", " + column.scale() + ")"
                    : name;
            case Types.CHAR, Types.NCHAR, Types.VARCHAR, Types.NVARCHAR, Types.BINARY, Types.VARBINARY -> column.size()
                            > 0
                    ? name + "(" + column.size() + ")"
                    : name;
            case Types.TIME, Types.TIMESTAMP -> name + "(" + column.scale() + ")";
            case Types.TIMESTAMP_WITH_TIMEZONE -> name.endsWith(" WITH TIME ZONE")
                    ? name.substring(0, name.length() - " WITH TIME ZONE".length()) + "(" + column.scale()
                            + ") WITH TIME ZONE"
                    : name + "(" + column.scale() + ")";
            default -> name;
        };
    }

    /** Converts a logical value into what {@link #bind} sets for the native column. */
    @Override
    public ValueConverter writer(Column logical, JdbcColumn nativeColumn) {
        DataType type = logical.type();
        boolean zoned = zoned(nativeColumn);
        if (type.root() == TypeRoot.TIMESTAMP_LTZ) {
            return zoned
                    ? value -> value == null ? null : ((Instant) value).atOffset(ZoneOffset.UTC)
                    // a column without a time zone takes the local time of the job's zone
                    : value -> value == null ? null : LocalDateTime.ofInstant((Instant) value, settings.zone());
        }
        if (type.root() == TypeRoot.TIMESTAMP && zoned) {
            return value -> value == null
                    ? null
                    : ((LocalDateTime) value).atZone(settings.zone()).toOffsetDateTime();
        }
        return ValueConverter.identity();
    }

    /**
     * Whether a native column holds instants rather than local times: the driver converts an
     * instant bound to it into the session's time zone. ANSI: {@code TIMESTAMP WITH TIME ZONE}.
     */
    protected boolean zoned(JdbcColumn column) {
        return column.sqlType() == Types.TIMESTAMP_WITH_TIMEZONE
                || column.typeName().toUpperCase(Locale.ROOT).contains("WITH TIME ZONE");
    }

    /** The writer of a column into its native type. */
    public JdbcValueWriter valueWriter(Column logical, JdbcColumn nativeColumn) {
        DataType type = logical.type();
        ValueConverter convert = writer(logical, nativeColumn);
        int nullType = sqlType(type);
        return (statement, index, value) -> {
            if (value == null) {
                statement.setNull(index, nullType);
                return;
            }
            Object converted;
            try {
                converted = convert.convert(value);
            } catch (SQLException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new SQLException(e);
            }
            bind(statement, index, converted, type);
        };
    }

    /** Binds a converted value with the JDBC setter of its logical type. */
    protected void bind(PreparedStatement statement, int index, Object value, DataType type) throws SQLException {
        if (value instanceof org.devlive.pipeforge.api.row.LobRef lob) {
            bindLarge(statement, index, lob, type);
            return;
        }
        switch (type.root()) {
            case BOOLEAN -> statement.setBoolean(index, (Boolean) value);
            case INT8 -> statement.setByte(index, (Byte) value);
            case INT16 -> statement.setShort(index, (Short) value);
            case INT32 -> statement.setInt(index, (Integer) value);
            case INT64 -> statement.setLong(index, (Long) value);
            case FLOAT32 -> statement.setFloat(index, (Float) value);
            case FLOAT64 -> statement.setDouble(index, (Double) value);
            case DECIMAL -> statement.setBigDecimal(index, (BigDecimal) value);
            case STRING, JSON -> statement.setString(index, (String) value);
            case BYTES -> statement.setBytes(index, (byte[]) value);
            default -> statement.setObject(index, value);
        }
    }

    /**
     * Binds a large value as a stream the driver reads when the batch runs: the characters of text,
     * the bytes of binary values. ANSI uses the setters without a length.
     */
    protected void bindLarge(
            PreparedStatement statement, int index, org.devlive.pipeforge.api.row.LobRef lob, DataType type)
            throws SQLException {
        try {
            if (lob.text()) {
                statement.setCharacterStream(index, JdbcStreams.track(lob.openReader()));
            } else {
                statement.setBinaryStream(index, JdbcStreams.track(lob.open()), lob.length());
            }
        } catch (java.io.IOException e) {
            throw new SQLException("cannot open a large value of " + lob.length() + " bytes: " + e.getMessage(), e);
        }
    }

    /** The {@link Types} code of a logical type, for NULLs. */
    protected int sqlType(DataType type) {
        return switch (type.root()) {
            case BOOLEAN -> Types.BOOLEAN;
            case INT8 -> Types.TINYINT;
            case INT16 -> Types.SMALLINT;
            case INT32 -> Types.INTEGER;
            case INT64 -> Types.BIGINT;
            case FLOAT32 -> Types.REAL;
            case FLOAT64 -> Types.DOUBLE;
            case DECIMAL -> Types.DECIMAL;
            case STRING, JSON -> Types.VARCHAR;
            case BYTES -> Types.VARBINARY;
            case DATE -> Types.DATE;
            case TIME -> Types.TIME;
            case TIMESTAMP -> Types.TIMESTAMP;
            case TIMESTAMP_LTZ -> Types.TIMESTAMP_WITH_TIMEZONE;
            default -> Types.OTHER;
        };
    }

    /**
     * One value of a column of type {@code type}, for tools and tests; readers of rows make a {@link
     * #valueReader} per column instead.
     */
    public @Nullable Object readValue(ResultSet rs, int index, DataType type) throws SQLException {
        return valueReader(Column.of("c", type)).read(rs, index);
    }

    /**
     * Binds one value of type {@code type} as the default native type takes it, for tools and tests;
     * writers of rows make a {@link #valueWriter} per column instead.
     */
    public void writeValue(PreparedStatement statement, int index, @Nullable Object value, DataType type)
            throws SQLException {
        Column column = Column.of("c", type);
        JdbcColumn target = nativeOf(type);
        valueWriter(column, target != null ? target : column(Types.OTHER, "OTHER", 0, 0))
                .write(statement, index, value);
    }

    /** The name of the dialect, for errors. */
    public String dialect() {
        return dialect;
    }
}
