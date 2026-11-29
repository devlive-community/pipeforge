/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc.generic;

import static org.assertj.core.api.Assertions.assertThat;

import org.devlive.pipeforge.api.type.TypeMappingTable;
import org.devlive.pipeforge.connector.jdbc.GenericDialect;
import org.devlive.pipeforge.connector.jdbc.JdbcTypeMappings;
import org.junit.jupiter.api.Test;

/** The generic dialect does what the mapping table of the plugin says. */
class JdbcGenericTypesTest {

    @Test
    void doesWhatItsTypeMappingTableSays() {
        GenericDialect dialect = new GenericDialect();
        TypeMappingTable table = JdbcTypeMappings.load(JdbcGenericTypesTest.class.getClassLoader());
        assertThat(table.dialect()).isEqualTo(dialect.name());
        assertThat(JdbcTypeMappings.mismatches(dialect, table)).isEmpty();
    }
}
