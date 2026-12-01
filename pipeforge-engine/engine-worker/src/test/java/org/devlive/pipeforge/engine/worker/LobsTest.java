/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.LobRef;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LobsTest {

    static final TableId DOCS = TableId.of("shop", "docs");

    @TempDir
    Path dir;

    @Test
    void readsLargeValuesWholeForAPluginThatNeedsThemInMemoryAndDeletesTheirFiles() throws Exception {
        Path file = dir.resolve("body.lob");
        Files.writeString(file, "x".repeat(5000));
        Row row = GenericRow.of(DOCS, 1L, LobRef.ofFile(file, 5000, true), LobRef.of(new byte[] {1, 2}, false));

        Row inline = Lobs.inline(row, 64L << 20, "out");
        assertThat(inline.get(1)).isEqualTo("x".repeat(5000));
        assertThat((byte[]) inline.get(2)).containsExactly(1, 2);
        assertThat(file).as("the value is in memory now").doesNotExist();

        Row plain = GenericRow.of(DOCS, 2L, "small", null);
        assertThat(Lobs.inline(plain, 64L << 20, "out")).isSameAs(plain);
    }

    @Test
    void aValueTooLargeForMemoryIsABadRowBeforeItIsRead() throws Exception {
        Path file = dir.resolve("big.lob");
        Files.writeString(file, "x".repeat(10_000));
        Row row = GenericRow.of(DOCS, 1L, LobRef.ofFile(file, 10_000, true));
        assertThatThrownBy(() -> Lobs.inline(row, 4096, "out")).isInstanceOfSatisfying(PipeForgeException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.ROW_TOO_LARGE);
            assertThat(e.getMessage()).contains("more than task.max-row-bytes (4096)");
            assertThat(e.scope().node()).isEqualTo("out");
        });
        assertThat(file).exists();
        assertThat(RowSize.estimate(row)).as("a reference is small on the heap").isLessThan(200);
    }
}
