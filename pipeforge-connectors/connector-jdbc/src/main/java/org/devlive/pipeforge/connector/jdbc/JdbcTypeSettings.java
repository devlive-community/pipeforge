/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.io.Serializable;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.type.LossyPolicy;
import org.devlive.pipeforge.api.type.StringLengthUnit;
import org.devlive.pipeforge.api.type.TypeHints;
import org.devlive.pipeforge.api.type.TypeOptions;
import org.devlive.pipeforge.api.type.ZeroDatePolicy;

/**
 * The type settings of a JDBC node: the job's time zone and its type options. Serializable, so the
 * type hints are kept as written and read back when needed.
 *
 * @param zone the time zone of {@code TIMESTAMP_LTZ} values written into, or read from, columns
 *     without a time zone
 */
public record JdbcTypeSettings(
        ZoneId zone,
        ZeroDatePolicy zeroDate,
        LossyPolicy lossy,
        StringLengthUnit lengthUnit,
        Map<String, String> hintColumns,
        List<Map<String, String>> hintRules)
        implements Serializable {

    /** UTC and the defaults of every option: what planning describes tables with. */
    public static final JdbcTypeSettings DEFAULT = new JdbcTypeSettings(
            ZoneId.of("UTC"), ZeroDatePolicy.NULL, LossyPolicy.FAIL, StringLengthUnit.CHAR, Map.of(), List.of());

    public JdbcTypeSettings {
        hintColumns = Map.copyOf(hintColumns);
        hintRules = hintRules.stream().map(Map::copyOf).toList();
    }

    /**
     * The settings of a node's options; the type hints are checked here, so that a bad hint fails
     * while planning ({@code PF-TYPE-0003}).
     */
    public static JdbcTypeSettings of(ReadonlyConfig config, ZoneId zone) {
        JdbcTypeSettings settings = new JdbcTypeSettings(
                zone,
                config.get(TypeOptions.ZERO_DATE),
                config.get(TypeOptions.LOSSY),
                config.get(TypeOptions.STRING_LENGTH_UNIT),
                config.getOptional(TypeOptions.HINT_COLUMNS).orElse(Map.of()),
                config.getOptional(TypeOptions.HINT_RULES).orElse(List.of()));
        settings.hints();
        return settings;
    }

    /** The type hints of the node. */
    public TypeHints hints() {
        if (hintColumns.isEmpty() && hintRules.isEmpty()) {
            return TypeHints.NONE;
        }
        return TypeHints.of(ReadonlyConfig.of(
                Map.of(TypeOptions.HINT_COLUMNS.key(), hintColumns, TypeOptions.HINT_RULES.key(), hintRules)));
    }
}
