/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.expressions.function.builtin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.function.Param;
import org.devlive.pipeforge.api.function.Returns;
import org.devlive.pipeforge.api.function.ScalarFunction;
import org.devlive.pipeforge.expressions.runtime.ExprError;
import org.jspecify.annotations.Nullable;

/**
 * JSON functions. Documents are JSON text, as a {@code STRING} or a {@code JSON} value; as in SQL
 * (NULL ON ERROR), a text that is not JSON gives NULL, and FALSE for {@code JSON_EXISTS}. Paths are
 * the JSONPath subset {@code $}, {@code .name}, {@code ['name']} and {@code [index]} (from 0),
 * optionally after {@code lax}; a path that finds nothing gives NULL, an invalid path is an error.
 */
public final class JsonFunctions {

    private static final JsonNodeFactory NODES = JsonNodeFactory.withExactBigDecimals(true);

    private static final JsonMapper JSON = JsonMapper.builder()
            .nodeFactory(NODES)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private JsonFunctions() {}

    // ------------------------------------------------------------------ reading

    /** The scalar at {@code path} as text; NULL for a JSON null, an object, an array or nothing. */
    @ScalarFunction(name = "JSON_VALUE")
    public static @Nullable String jsonValue(String json, String path) {
        JsonNode node = find(json, path);
        if (node == null || node.isNull() || node.isContainerNode()) {
            return null;
        }
        return node.isBigDecimal() ? node.decimalValue().toPlainString() : node.asText();
    }

    @ScalarFunction(name = "JSON_VALUE")
    public static @Nullable String jsonValueOf(@Param("JSON") String json, String path) {
        return jsonValue(json, path);
    }

    /** The value at {@code path} as JSON: an object, an array or a scalar; NULL for nothing. */
    @ScalarFunction(name = "JSON_QUERY")
    @Returns("JSON")
    public static @Nullable String jsonQuery(String json, String path) {
        JsonNode node = find(json, path);
        return node == null ? null : text(node);
    }

    @ScalarFunction(name = "JSON_QUERY")
    @Returns("JSON")
    public static @Nullable String jsonQueryOf(@Param("JSON") String json, String path) {
        return jsonQuery(json, path);
    }

    /** Whether {@code path} finds a value, a JSON null included; FALSE for a text that is not JSON. */
    @ScalarFunction(name = "JSON_EXISTS")
    public static boolean jsonExists(String json, String path) {
        return find(json, path) != null;
    }

    @ScalarFunction(name = "JSON_EXISTS")
    public static boolean jsonExistsOf(@Param("JSON") String json, String path) {
        return jsonExists(json, path);
    }

    private static @Nullable JsonNode find(String json, String path) {
        List<Object> steps = steps(path);
        JsonNode node;
        try {
            node = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            return null;
        }
        if (node == null || node.isMissingNode()) {
            return null;
        }
        for (Object step : steps) {
            if (step instanceof String name) {
                node = node.isObject() ? node.get(name) : null;
            } else {
                int index = (Integer) step;
                node = node.isArray() && index < node.size() ? node.get(index) : null;
            }
            if (node == null) {
                return null;
            }
        }
        return node;
    }

    /** The steps of a path: names and indexes. */
    static List<Object> steps(String path) {
        String p = path.strip();
        if (p.regionMatches(true, 0, "lax ", 0, 4)) {
            p = p.substring(4).strip();
        }
        if (!p.startsWith("$")) {
            throw invalid(path, "a path starts with $");
        }
        List<Object> steps = new ArrayList<>();
        int i = 1;
        while (i < p.length()) {
            char c = p.charAt(i);
            if (c == '.') {
                int start = ++i;
                while (i < p.length()
                        && (Character.isLetterOrDigit(p.charAt(i)) || p.charAt(i) == '_' || p.charAt(i) == '$')) {
                    i++;
                }
                if (i == start) {
                    throw invalid(path, "a name follows '.'");
                }
                steps.add(p.substring(start, i));
            } else if (c == '[') {
                int close = p.indexOf(']', i);
                if (close < 0) {
                    throw invalid(path, "'[' is not closed");
                }
                String inside = p.substring(i + 1, close).strip();
                if (inside.length() >= 2
                        && (inside.charAt(0) == '\'' || inside.charAt(0) == '"')
                        && inside.charAt(inside.length() - 1) == inside.charAt(0)) {
                    steps.add(inside.substring(1, inside.length() - 1));
                } else {
                    try {
                        int index = Integer.parseInt(inside);
                        if (index < 0) {
                            throw invalid(path, "indexes count from 0");
                        }
                        steps.add(index);
                    } catch (NumberFormatException e) {
                        throw invalid(path, "'[" + inside + "]' is neither an index nor a quoted name");
                    }
                }
                i = close + 1;
            } else {
                throw invalid(path, "unexpected '" + c + "'");
            }
        }
        return steps;
    }

    private static ExprError invalid(String path, String reason) {
        return new ExprError("invalid JSON path '" + path + "': " + reason
                + "; paths are $ followed by .name, ['name'] and [index]");
    }

    // ------------------------------------------------------------------ building

    /**
     * {@code JSON_OBJECT(key, value, ...)}: the analyzer passes first {@code n} (NULL ON NULL) or
     * {@code a} (ABSENT ON NULL) followed by one mark per argument, {@code j} for a JSON value and
     * {@code -} otherwise, then the arguments.
     */
    public static String jsonObject(Object... args) {
        String kinds = (String) args[0];
        boolean absent = kinds.charAt(0) == 'a';
        ObjectNode object = NODES.objectNode();
        for (int i = 1; i + 1 < args.length; i += 2) {
            Object key = args[i];
            if (key == null) {
                throw new ExprError("a key of JSON_OBJECT is NULL");
            }
            if (args[i + 1] == null && absent) {
                continue;
            }
            object.set(key.toString(), node(args[i + 1], kinds.charAt(i + 1) == 'j'));
        }
        return text(object);
    }

    /** {@code JSON_ARRAY(value, ...)}, with the JSON arguments marked as for {@link #jsonObject}. */
    public static String jsonArray(Object... args) {
        String kinds = (String) args[0];
        boolean absent = kinds.charAt(0) == 'a';
        ArrayNode array = NODES.arrayNode();
        for (int i = 1; i < args.length; i++) {
            if (args[i] == null && absent) {
                continue;
            }
            array.add(node(args[i], kinds.charAt(i) == 'j'));
        }
        return text(array);
    }

    /**
     * A value as a JSON node: JSON text as it is, numbers, booleans and text, bytes in base64, lists
     * and maps nested.
     */
    private static JsonNode node(@Nullable Object value, boolean json) {
        if (value == null) {
            return NODES.nullNode();
        }
        if (json) {
            try {
                return JSON.readTree((String) value);
            } catch (JsonProcessingException e) {
                throw new ExprError("not valid JSON: " + e.getOriginalMessage());
            }
        }
        return switch (value) {
            case String text -> NODES.textNode(text);
            case Boolean b -> NODES.booleanNode(b);
            case Integer n -> NODES.numberNode(n);
            case Long n -> NODES.numberNode(n);
            case Short n -> NODES.numberNode(n);
            case Byte n -> NODES.numberNode(n);
            case Double n -> NODES.numberNode(n);
            case Float n -> NODES.numberNode(n);
            case BigDecimal n -> NODES.numberNode(n);
            case byte[] bytes -> NODES.textNode(java.util.Base64.getEncoder().encodeToString(bytes));
            case List<?> list -> {
                ArrayNode array = NODES.arrayNode();
                list.forEach(item -> array.add(node(item, false)));
                yield array;
            }
            case Map<?, ?> map -> {
                ObjectNode object = NODES.objectNode();
                map.forEach((k, v) -> object.set(String.valueOf(k), node(v, false)));
                yield object;
            }
            default -> NODES.textNode(value.toString());
        };
    }

    private static String text(JsonNode node) {
        try {
            return JSON.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new ExprError("cannot write JSON: " + e.getOriginalMessage());
        }
    }
}
