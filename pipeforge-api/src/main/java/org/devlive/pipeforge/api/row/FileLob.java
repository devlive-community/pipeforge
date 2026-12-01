/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.row;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** A large value spilled to a file, which it owns. */
final class FileLob implements LobRef {

    private final Path file;
    private final long length;
    private final boolean text;

    FileLob(Path file, long length, boolean text) {
        if (length < 0) {
            throw new IllegalArgumentException("a negative length: " + length);
        }
        this.file = file;
        this.length = length;
        this.text = text;
    }

    @Override
    public long length() {
        return length;
    }

    @Override
    public boolean text() {
        return text;
    }

    @Override
    public InputStream open() throws IOException {
        return Files.newInputStream(file);
    }

    @Override
    public Path file() {
        return file;
    }

    @Override
    public void release() {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            // the task's work directory goes when the task ends
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof FileLob lob && lob.file.equals(file) && lob.length == length && lob.text == text;
    }

    @Override
    public int hashCode() {
        return file.hashCode();
    }

    @Override
    public String toString() {
        return "LobRef[" + length + " bytes in " + file.getFileName() + (text ? ", text]" : "]");
    }
}
