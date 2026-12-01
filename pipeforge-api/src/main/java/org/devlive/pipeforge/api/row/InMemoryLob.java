/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.row;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Arrays;

/** A large value held in memory. */
final class InMemoryLob implements LobRef {

    private final byte[] content;
    private final boolean text;

    InMemoryLob(byte[] content, boolean text) {
        this.content = content;
        this.text = text;
    }

    @Override
    public long length() {
        return content.length;
    }

    @Override
    public boolean text() {
        return text;
    }

    @Override
    public InputStream open() {
        return new ByteArrayInputStream(content);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof InMemoryLob lob && lob.text == text && Arrays.equals(lob.content, content);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(content) * 31 + Boolean.hashCode(text);
    }

    @Override
    public String toString() {
        return "LobRef[" + content.length + " bytes in memory" + (text ? ", text]" : "]");
    }
}
