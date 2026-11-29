/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TypePatternTest {

    @ParameterizedTest(name = "{0} matches {1}: {2}")
    @CsvSource(
            delimiterString = " | ",
            textBlock =
                    """
            STRING              | STRING                 | true
            STRING              | STRING(10) NOT NULL    | true
            STRING(<=255)       | STRING(255)            | true
            STRING(<=255)       | STRING(256)            | false
            STRING(<=255)       | STRING                 | false
            STRING(<255)        | STRING(255)            | false
            STRING(>255)        | STRING                 | true
            STRING(>=256)       | STRING(256)            | true
            STRING(255)         | STRING(255)            | true
            STRING(=255)        | STRING(254)            | false
            STRING(*)           | STRING                 | true
            BYTES(<=16)         | BYTES(16)              | true
            BYTES               | STRING                 | false
            DECIMAL(38,*)       | DECIMAL(38, 10)        | true
            DECIMAL(38,*)       | DECIMAL(37, 10)        | false
            'DECIMAL(<=18, 0)'  | DECIMAL(18, 0)         | true
            'DECIMAL(<=18, 0)'  | DECIMAL(18, 2)         | false
            DECIMAL(<=18)       | DECIMAL(10, 4)         | true
            decimal             | DECIMAL(10, 4)         | true
            TIMESTAMP_LTZ(*)    | TIMESTAMP_LTZ(9)       | true
            TIMESTAMP(<=3)      | TIMESTAMP(6)           | false
            TIMESTAMP           | TIMESTAMP_LTZ(3)       | false
            TIME(0)             | TIME(0)                | true
            INT64               | INT64 NOT NULL         | true
            ARRAY               | ARRAY<INT32>           | true
            JSON                | STRING                 | false
            """)
    void matchesTheTypesItDescribes(String pattern, String type, boolean expected) {
        assertThat(TypePattern.parse(pattern).matches(DataTypes.parse(type))).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
            delimiterString = " | ",
            quoteCharacter = '"',
            textBlock =
                    """
            VARCHAR             | 'VARCHAR' is not a logical type
            STRING(abc)         | 'abc' is not a condition
            STRING(<=)          | an operator needs a number
            STRING(*5)          | * stands alone
            "STRING(1, 2)"      | STRING takes at most 1 condition
            "DECIMAL(1, 2, 3)"  | DECIMAL takes at most 2 conditions
            INT64(8)            | INT64 takes no conditions
            ARRAY<INT32>        | write a logical type
            ""                  | write a logical type
            """)
    void refusesWhatIsNoPattern(String pattern, String reason) {
        assertThatThrownBy(() -> TypePattern.parse(pattern))
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.TYPE_HINT_INVALID))
                .hasMessageContaining(reason);
    }

    @Test
    void keepsItsTextAndComparesByMeaning() {
        assertThat(TypePattern.parse(" STRING(<=255) ")).hasToString("STRING(<=255)");
        assertThat(TypePattern.parse("STRING(255)")).isEqualTo(TypePattern.parse("STRING(=255)"));
        assertThat(TypePattern.parse("STRING(255)")).isNotEqualTo(TypePattern.parse("STRING(<=255)"));
        assertThat(TypePattern.parse("DECIMAL(38,*)").root()).isEqualTo(TypeRoot.DECIMAL);
    }
}
