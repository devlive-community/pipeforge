/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.util.Locale;
import java.util.Map;
import org.devlive.pipeforge.api.metrics.Counter;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * Character set conversions of JDBC sources and sinks (unified schema design, section 12): bytes a
 * source reinterprets ({@code charset.reinterpret}, such as GBK kept in a latin1 column), and text
 * a sink writes into a column whose charset cannot hold every character (such as a 4-byte emoji in
 * a MySQL {@code utf8} column). Problems follow {@code charset.on-error}; replaced and skipped
 * characters count in {@code charsetReplacements}.
 */
public final class JdbcCharsets {

    /** The metric of characters replaced or left out. */
    public static final String REPLACEMENTS = "charsetReplacements";

    private final JdbcCharsetPolicy policy;
    private final Counter replacements;
    private final String node;

    public JdbcCharsets(JdbcCharsetPolicy policy, Counter replacements, String node) {
        this.policy = policy;
        this.replacements = replacements;
        this.node = node;
    }

    /** The bytes of {@code column} decoded with {@code charset}, following the policy for malformed bytes. */
    public String decode(byte[] bytes, Charset charset, String column) {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer in = ByteBuffer.wrap(bytes);
        CharBuffer out = CharBuffer.allocate((int) (bytes.length * (double) decoder.maxCharsPerByte()) + 4);
        while (true) {
            CoderResult result = decoder.decode(in, out, true);
            if (result.isUnderflow()) {
                decoder.flush(out);
                break;
            }
            if (result.isOverflow()) {
                CharBuffer bigger = CharBuffer.allocate(out.capacity() * 2 + 16);
                out.flip();
                bigger.put(out);
                out = bigger;
                continue;
            }
            // malformed or unmappable: as the policy says
            if (policy == JdbcCharsetPolicy.FAIL) {
                throw error(
                        column, charset.name(), "the bytes at " + in.position() + " are not valid " + charset.name());
            }
            replacements.inc();
            if (policy == JdbcCharsetPolicy.REPLACE) {
                if (!out.hasRemaining()) {
                    CharBuffer bigger = CharBuffer.allocate(out.capacity() * 2 + 16);
                    out.flip();
                    bigger.put(out);
                    out = bigger;
                }
                out.put('�');
            }
            in.position(in.position() + result.length());
        }
        out.flip();
        return out.toString();
    }

    /**
     * {@code value} as a column of {@code charset} can hold it: characters it cannot encode are
     * replaced by {@code ?}, left out, or fail the row, as the policy says. {@code value} itself when
     * it fits, which is the usual case and costs one pass.
     */
    public String fit(String value, CharsetEncoder charset, String column) {
        if (charset.canEncode(value)) {
            return value;
        }
        StringBuilder fitted = new StringBuilder(value.length());
        int count = 0;
        for (int i = 0; i < value.length(); ) {
            int code = value.codePointAt(i);
            String character = new String(Character.toChars(code));
            if (charset.canEncode(character)) {
                fitted.append(character);
            } else {
                if (policy == JdbcCharsetPolicy.FAIL) {
                    throw error(
                            column,
                            charset.charset().name(),
                            String.format(
                                    Locale.ROOT,
                                    "U+%04X cannot be stored in %s",
                                    code,
                                    charset.charset().name()));
                }
                count++;
                if (policy == JdbcCharsetPolicy.REPLACE) {
                    fitted.append('?');
                }
            }
            i += Character.charCount(code);
        }
        replacements.inc(count);
        return fitted.toString();
    }

    private PipeForgeException error(String column, String charset, String reason) {
        return PipeForgeException.of(ErrorCode.CHARSET_ERROR)
                .param("node", node)
                .param("column", column)
                .param("charset", charset)
                .param("reason", reason)
                .scope(ErrorScope.node(node))
                .build();
    }

    /** Java's name of a MySQL charset, for those narrower than UTF-8. */
    private static final Map<String, String> MYSQL = Map.of(
            "latin1", "windows-1252",
            "ascii", "US-ASCII",
            "gbk", "GBK",
            "gb2312", "GB2312",
            "gb18030", "GB18030",
            "big5", "Big5",
            "sjis", "Shift_JIS",
            "ujis", "EUC-JP",
            "euckr", "EUC-KR",
            "latin2", "ISO-8859-2");

    /**
     * An encoder of the characters a column of {@code charset} (as the database names it) holds, or
     * {@code null} when it holds every character. MySQL's {@code utf8} ({@code utf8mb3}) holds no
     * character beyond the basic multilingual plane.
     */
    public static @Nullable CharsetEncoder narrow(@Nullable String charset) {
        if (charset == null) {
            return null;
        }
        String name = charset.toLowerCase(Locale.ROOT);
        if (name.equals("utf8") || name.equals("utf8mb3")) {
            return new Bmp().newEncoder();
        }
        String java = MYSQL.get(name);
        if (java == null || !Charset.isSupported(java)) {
            return null;
        }
        return Charset.forName(java).newEncoder();
    }

    /** The {@code utf8mb3} of MySQL: UTF-8 of up to three bytes, the basic multilingual plane. */
    static final class Bmp extends Charset {
        Bmp() {
            super("utf8mb3", null);
        }

        @Override
        public boolean contains(Charset cs) {
            return cs instanceof Bmp;
        }

        @Override
        public CharsetDecoder newDecoder() {
            return java.nio.charset.StandardCharsets.UTF_8.newDecoder();
        }

        @Override
        public CharsetEncoder newEncoder() {
            return new CharsetEncoder(this, 1.1f, 3.0f) {
                private final CharsetEncoder utf8 = java.nio.charset.StandardCharsets.UTF_8.newEncoder();

                @Override
                protected CoderResult encodeLoop(CharBuffer in, ByteBuffer out) {
                    while (in.hasRemaining()) {
                        char c = in.get(in.position());
                        if (Character.isSurrogate(c)) {
                            return CoderResult.unmappableForLength(Character.isHighSurrogate(c) ? 2 : 1);
                        }
                        int start = in.position();
                        CharBuffer one = in.duplicate().limit(start + 1);
                        CoderResult result = utf8.encode(one, out, false);
                        if (result.isOverflow()) {
                            return result;
                        }
                        in.position(start + 1);
                    }
                    return CoderResult.UNDERFLOW;
                }

                @Override
                public boolean canEncode(CharSequence cs) {
                    for (int i = 0; i < cs.length(); i++) {
                        if (Character.isSurrogate(cs.charAt(i))) {
                            return false;
                        }
                    }
                    return true;
                }

                @Override
                public boolean canEncode(char c) {
                    return !Character.isSurrogate(c);
                }
            };
        }
    }

    /** {@link Charset#forName}, or {@code PF-CONF-0002} for {@code option} when Java does not know it. */
    static Charset charset(String name, String option, String node) {
        try {
            return Charset.forName(name);
        } catch (IllegalArgumentException e) {
            throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                    .param("option", option)
                    .param("node", node)
                    .param("value", name)
                    .param("reason", "Java knows no charset of that name, such as UTF-8, GBK or GB18030")
                    .build();
        }
    }
}
