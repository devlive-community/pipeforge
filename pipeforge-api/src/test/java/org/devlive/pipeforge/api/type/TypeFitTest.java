/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorKind;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The general rules of the unified schema design, section 3, as a table of fits and policies. */
class TypeFitTest {

    @ParameterizedTest(name = "{0} -> {1}: {2}")
    @CsvSource(
            delimiterString = " | ",
            textBlock =
                    """
            INT64                  | INT64 NOT NULL       | FITS
            INT32                  | INT64                | FITS
            INT64                  | INT32                | LOSSY
            INT64                  | 'DECIMAL(20, 0)'     | FITS
            INT64                  | 'DECIMAL(18, 0)'     | LOSSY
            INT32                  | FLOAT64              | FITS
            INT64                  | FLOAT64              | LOSSY
            FLOAT32                | FLOAT64              | FITS
            FLOAT64                | 'DECIMAL(38, 10)'    | LOSSY
            'DECIMAL(20, 0)'       | 'DECIMAL(38, 10)'    | FITS
            'DECIMAL(10, 4)'       | 'DECIMAL(10, 2)'     | LOSSY
            'DECIMAL(38, 0)'       | 'DECIMAL(20, 0)'     | LOSSY
            STRING(100)            | STRING(255)          | FITS
            STRING                 | STRING(255)          | LOSSY
            STRING(300)            | STRING               | FITS
            BYTES(10)              | BYTES(4)             | LOSSY
            TIMESTAMP(6)           | TIMESTAMP(3)         | LOSSY_PRECISION
            TIMESTAMP(3)           | TIMESTAMP_LTZ(6)     | FITS
            TIMESTAMP_LTZ(9)       | TIMESTAMP(6)         | LOSSY_PRECISION
            DATE                   | TIMESTAMP(0)         | FITS
            TIMESTAMP(3)           | DATE                 | LOSSY
            TIME(6)                | TIME(0)              | LOSSY_PRECISION
            INT64                  | STRING               | FITS
            TIMESTAMP(3)           | STRING(10)           | LOSSY
            JSON                   | STRING               | FITS
            STRING                 | JSON                 | INCOMPATIBLE
            STRING                 | INT64                | INCOMPATIBLE
            BOOLEAN                | INT8                 | INCOMPATIBLE
            BYTES                  | STRING               | INCOMPATIBLE
            ARRAY<INT32>           | ARRAY<INT64>         | FITS
            ARRAY<INT64>           | ARRAY<INT32>         | LOSSY
            'MAP<STRING, INT64>'   | 'MAP<STRING, STRING>' | FITS
            'ROW<a INT32, b TIMESTAMP(6)>' | 'ROW<a INT64, b TIMESTAMP(3)>' | LOSSY_PRECISION
            'ROW<a INT32>'         | 'ROW<a INT32, b INT32>' | INCOMPATIBLE
            ARRAY<INT32>           | STRING               | INCOMPATIBLE
            """)
    void judgesWhetherTheValuesFit(String from, String to, TypeFit.Kind kind) {
        TypeFit fit = TypeFit.of(DataTypes.parse(from), DataTypes.parse(to));
        assertThat(fit.kind()).as(fit.reason()).isEqualTo(kind);
        assertThat(fit.reason().isEmpty()).isEqualTo(kind == TypeFit.Kind.FITS);
    }

    /** What each policy does with a fit: the written type, a warning (w), or the error code. */
    @ParameterizedTest(name = "{0} -> {1} under {2}: {3}")
    @CsvSource(
            delimiterString = " | ",
            textBlock =
                    """
            INT32            | INT64            | FAIL  | INT64
            INT32            | INT64            | ALLOW | INT64
            'DECIMAL(38, 2)' | 'DECIMAL(20, 2)' | FAIL  | PF-TYPE-0002
            'DECIMAL(38, 2)' | 'DECIMAL(20, 2)' | WARN  | 'DECIMAL(20, 2) w'
            'DECIMAL(38, 2)' | 'DECIMAL(20, 2)' | ALLOW | STRING w
            TIMESTAMP(6)     | TIMESTAMP(3)     | FAIL  | TIMESTAMP(3) w
            TIMESTAMP(6)     | TIMESTAMP(3)     | ALLOW | TIMESTAMP(3) w
            STRING           | INT64            | FAIL  | PF-TYPE-0001
            STRING           | INT64            | WARN  | PF-TYPE-0001
            ARRAY<INT32>     | INT64            | ALLOW | STRING w
            """)
    void eachPolicyWritesWarnsOrFails(String from, String to, LossyPolicy policy, String expected) {
        DataType source = DataTypes.parse(from);
        DataType target = DataTypes.parse(to);
        if (expected.startsWith("PF-")) {
            assertThatThrownBy(() -> policy.resolve("amount", source, target))
                    .isInstanceOfSatisfying(
                            PipeForgeException.class,
                            e -> assertThat(e.code().id()).isEqualTo(expected))
                    .hasMessageContaining("'amount'");
            return;
        }
        LossyPolicy.Resolution resolution = policy.resolve("amount", source, target);
        boolean warns = expected.endsWith(" w");
        assertThat(resolution.type()).hasToString(warns ? expected.substring(0, expected.length() - 2) : expected);
        assertThat(resolution.warning() != null).isEqualTo(warns);
        if (warns) {
            assertThat(resolution.warning()).startsWith("column 'amount' (" + from.replace("'", "") + ")");
        }
    }

    @Test
    void aColumnWrittenAsAStringKeepsItsNullability() {
        LossyPolicy.Resolution resolution =
                LossyPolicy.ALLOW.resolve("id", DataTypes.parse("STRING NOT NULL"), DataTypes.parse("INT64"));
        assertThat(resolution.type()).hasToString("STRING NOT NULL");
    }

    @Test
    void zeroDatesReadAsNullFailOrTheEpoch() throws Exception {
        assertThat(ZeroDatePolicy.NULL.value("d", TypeRoot.DATE)).isNull();
        assertThat(ZeroDatePolicy.EPOCH.value("d", TypeRoot.DATE)).isEqualTo(LocalDate.EPOCH);
        assertThat(ZeroDatePolicy.EPOCH.value("d", TypeRoot.TIMESTAMP)).isEqualTo(LocalDateTime.of(1970, 1, 1, 0, 0));
        assertThat(ZeroDatePolicy.EPOCH.value("d", TypeRoot.TIMESTAMP_LTZ)).isEqualTo(Instant.EPOCH);
        assertThatThrownBy(() -> ZeroDatePolicy.EPOCH.value("d", TypeRoot.STRING))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ZeroDatePolicy.FAIL.value("created", TypeRoot.DATE))
                .isInstanceOfSatisfying(PipeForgeException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.ZERO_DATE);
                    assertThat(e.kind()).as("a bad row").isEqualTo(ErrorKind.DATA);
                })
                .hasMessageContaining("'created'");
    }

    @Test
    void lengthsCountBytesForTargetsThatDo() {
        assertThat(StringLengthUnit.CHAR.nativeLength(255, 4)).isEqualTo(255);
        assertThat(StringLengthUnit.BYTE.nativeLength(255, 4)).isEqualTo(1020);
        assertThat(StringLengthUnit.BYTE.nativeLength(Integer.MAX_VALUE, 4)).isEqualTo(4L * Integer.MAX_VALUE);
        assertThatThrownBy(() -> StringLengthUnit.BYTE.nativeLength(1, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theOptionsReadAsAJobWritesThem() {
        ReadonlyConfig config = ReadonlyConfig.of(
                java.util.Map.of("type.lossy", "warn", "type.zero-date", "epoch", "type.string-length-unit", "byte"));
        assertThat(config.get(TypeOptions.LOSSY)).isEqualTo(LossyPolicy.WARN);
        assertThat(config.get(TypeOptions.ZERO_DATE)).isEqualTo(ZeroDatePolicy.EPOCH);
        assertThat(config.get(TypeOptions.STRING_LENGTH_UNIT)).isEqualTo(StringLengthUnit.BYTE);
        ReadonlyConfig defaults = ReadonlyConfig.of(java.util.Map.of());
        assertThat(defaults.get(TypeOptions.LOSSY)).isEqualTo(LossyPolicy.FAIL);
        assertThat(defaults.get(TypeOptions.ZERO_DATE)).isEqualTo(ZeroDatePolicy.NULL);
        assertThat(defaults.get(TypeOptions.STRING_LENGTH_UNIT)).isEqualTo(StringLengthUnit.CHAR);
        assertThat(TypeOptions.SINK).contains(TypeOptions.LOSSY, TypeOptions.HINT_RULES);
        assertThat(TypeOptions.SOURCE).containsExactly(TypeOptions.ZERO_DATE);
    }

    @Test
    void columnsCarryTheirNativeTypeAndTheMarkOfAnUnsupportedOne() {
        Column plain =
                NativeTypes.withNativeType(Column.of("id", DataTypes.parse("DECIMAL(20, 0)")), "BIGINT UNSIGNED");
        assertThat(NativeTypes.nativeType(plain)).hasValue("BIGINT UNSIGNED");
        assertThat(NativeTypes.isUnsupported(plain)).isFalse();
        Column odd = NativeTypes.unsupported("shape", DataTypes.parse("BYTES"), "GEOMETRY");
        assertThat(NativeTypes.isUnsupported(odd)).isTrue();
        assertThat(odd.options()).containsEntry(NativeTypes.UNSUPPORTED_NATIVE_TYPE, "GEOMETRY");
        assertThat(NativeTypes.nativeType(odd)).hasValue("GEOMETRY");
        assertThat(NativeTypes.nativeType(Column.of("x", DataTypes.parse("INT32"))))
                .isEmpty();
        assertThatThrownBy(() -> NativeTypes.unsupported("shape", DataTypes.parse("INT32"), "GEOMETRY"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aValueConverterConvertsOneValue() throws Exception {
        assertThat(ValueConverter.identity().convert("x")).isEqualTo("x");
        ValueConverter upper = value -> value == null ? null : value.toString().toUpperCase(java.util.Locale.ROOT);
        assertThat(upper.convert("ab")).isEqualTo("AB");
        assertThat(upper.convert(null)).isNull();
    }
}
