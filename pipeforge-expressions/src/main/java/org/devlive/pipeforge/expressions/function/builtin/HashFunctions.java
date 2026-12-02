/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.expressions.function.builtin;

import com.google.common.hash.Hashing;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.CRC32;
import org.devlive.pipeforge.api.function.ScalarFunction;

/** Hash functions of text (its UTF-8 bytes) and bytes; digests are lowercase hexadecimal. */
public final class HashFunctions {

    private HashFunctions() {}

    private static String digest(String algorithm, byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " is part of every Java runtime", e);
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @ScalarFunction(name = "MD5")
    public static String md5(String value) {
        return digest("MD5", utf8(value));
    }

    @ScalarFunction(name = "MD5")
    public static String md5(byte[] value) {
        return digest("MD5", value);
    }

    @ScalarFunction(name = "SHA256")
    public static String sha256(String value) {
        return digest("SHA-256", utf8(value));
    }

    @ScalarFunction(name = "SHA256")
    public static String sha256(byte[] value) {
        return digest("SHA-256", value);
    }

    /** MurmurHash3, 32 bits (x86), seed 0: the same value on every machine and in every version. */
    @ScalarFunction(name = "MURMUR3")
    public static int murmur3(String value) {
        return Hashing.murmur3_32_fixed().hashBytes(utf8(value)).asInt();
    }

    @ScalarFunction(name = "MURMUR3")
    public static int murmur3(byte[] value) {
        return Hashing.murmur3_32_fixed().hashBytes(value).asInt();
    }

    /** CRC-32 as an unsigned number. */
    @ScalarFunction(name = "CRC32")
    public static long crc32(String value) {
        return crc32(utf8(value));
    }

    @ScalarFunction(name = "CRC32")
    public static long crc32(byte[] value) {
        CRC32 crc = new CRC32();
        crc.update(value);
        return crc.getValue();
    }
}
