/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.Charset;
import org.devlive.pipeforge.api.metrics.Counter;
import org.devlive.pipeforge.api.metrics.MetricGroup;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.junit.jupiter.api.Test;

class JdbcCharsetsTest {

    static final Charset GBK = Charset.forName("GBK");

    final Counter counter = MetricGroup.unregistered().counter(JdbcCharsets.REPLACEMENTS);

    JdbcCharsets charsets(JdbcCharsetPolicy policy) {
        return new JdbcCharsets(policy, counter, "src");
    }

    @Test
    void decodesStoredBytesAndHandlesMalformedOnesByThePolicy() {
        byte[] hello = "你好".getBytes(GBK);
        assertThat(charsets(JdbcCharsetPolicy.FAIL).decode(hello, GBK, "name")).isEqualTo("你好");
        // a lone lead byte of GBK at the end
        byte[] broken = {(byte) 0xC4, (byte) 0xE3, (byte) 0xBA};
        assertThat(charsets(JdbcCharsetPolicy.REPLACE).decode(broken, GBK, "name"))
                .isEqualTo("你�");
        assertThat(charsets(JdbcCharsetPolicy.SKIP).decode(broken, GBK, "name")).isEqualTo("你");
        assertThat(counter.count()).as("one replaced, one skipped").isEqualTo(2);
        assertThatThrownBy(() -> charsets(JdbcCharsetPolicy.FAIL).decode(broken, GBK, "name"))
                .isInstanceOfSatisfying(PipeForgeException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHARSET_ERROR);
                    assertThat(e.getMessage()).contains("column name").contains("GBK");
                });
    }

    @Test
    void fitsTextIntoNarrowColumnsByThePolicy() {
        var utf8mb3 = JdbcCharsets.narrow("utf8mb3");
        assertThat(JdbcCharsets.narrow("utf8")).isNotNull();
        assertThat(JdbcCharsets.narrow("utf8mb4")).as("holds every character").isNull();
        assertThat(JdbcCharsets.narrow(null)).isNull();
        String text = "ok 😀 好";
        assertThat(charsets(JdbcCharsetPolicy.REPLACE).fit(text, utf8mb3, "name"))
                .isEqualTo("ok ? 好");
        assertThat(charsets(JdbcCharsetPolicy.SKIP).fit(text, utf8mb3, "name")).isEqualTo("ok  好");
        assertThat(charsets(JdbcCharsetPolicy.FAIL).fit("ok 好", utf8mb3, "name"))
                .isEqualTo("ok 好");
        assertThatThrownBy(() -> charsets(JdbcCharsetPolicy.FAIL).fit(text, utf8mb3, "name"))
                .isInstanceOfSatisfying(PipeForgeException.class, e -> assertThat(e.getMessage())
                        .contains("U+1F600"));
        var latin1 = JdbcCharsets.narrow("latin1");
        assertThat(charsets(JdbcCharsetPolicy.REPLACE).fit("café 好", latin1, "name"))
                .isEqualTo("café ?");
        assertThat(counter.count()).isEqualTo(3);
    }
}
