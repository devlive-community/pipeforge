/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.row;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LobReaderTest {

    @TempDir
    Path dir;

    LobReader reader(long threshold, long max) {
        return new LobReader(threshold, max, () -> dir.resolve("lobs"));
    }

    @Test
    void keepsSmallValuesInMemoryAndSpillsLargeOnes() throws Exception {
        byte[] small = new byte[100];
        assertThat(reader(100, 1000).read(new ByteArrayInputStream(small))).isEqualTo(small);
        assertThat(dir.resolve("lobs")).doesNotExist();

        byte[] large = new byte[150_000];
        Arrays.fill(large, (byte) 7);
        Object read = reader(100, 1_000_000).read(new ByteArrayInputStream(large));
        assertThat(read).isInstanceOfSatisfying(LobRef.class, lob -> {
            assertThat(lob.length()).isEqualTo(150_000);
            assertThat(lob.text()).isFalse();
            assertThat(lob.file()).exists().hasParent(dir.resolve("lobs"));
            assertThat((byte[]) lob.materialize()).isEqualTo(large);
            assertThat((byte[]) LobRef.plain(lob)).isEqualTo(large);
            lob.release();
            assertThat(lob.file()).doesNotExist();
        });
    }

    @Test
    void keepsTextAsUtf8AndReadsItBack() throws Exception {
        String text = "数据集成 ".repeat(1000);
        Object read = reader(64, 1_000_000).read(new StringReader(text));
        assertThat(read).isInstanceOfSatisfying(LobRef.class, lob -> {
            assertThat(lob.text()).isTrue();
            assertThat(lob.length()).isEqualTo(text.getBytes(StandardCharsets.UTF_8).length);
            assertThat(lob.materialize()).isEqualTo(text);
        });
        assertThat(reader(64, 1000).read(new StringReader("short"))).isEqualTo("short");
        assertThat(LobReader.IN_MEMORY.read(new StringReader(text))).isEqualTo(text);
    }

    @Test
    void refusesAValueOverTheLimitAndDeletesWhatItSpilled() throws Exception {
        assertThatThrownBy(() -> reader(10, 20_000).read(new ByteArrayInputStream(new byte[50_000])))
                .isInstanceOfSatisfying(PipeForgeException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.ROW_TOO_LARGE);
                    assertThat(e.params()).containsEntry("setting", "lob.max-bytes");
                });
        try (var files = Files.list(dir.resolve("lobs"))) {
            assertThat(files).isEmpty();
        }
        assertThatThrownBy(() -> new LobReader(10, 5, () -> dir)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void comparesValuesInMemoryByContent() {
        assertThat(LobRef.of(new byte[] {1, 2}, false)).isEqualTo(LobRef.of(new byte[] {1, 2}, false));
        assertThat(LobRef.of(new byte[] {1, 2}, false)).isNotEqualTo(LobRef.of(new byte[] {1, 2}, true));
        assertThat(LobRef.plain("x")).isEqualTo("x");
    }
}
