/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.capability;

import java.util.List;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.Options;

/** The options of a sink that {@link SupportsSaveMode prepares its target tables}. */
@Evolving
public final class SaveModeOptions {

    public static final Option<SupportsSaveMode.SchemaSaveMode> SAVE_MODE = Options.key("save-mode")
            .enumType(SupportsSaveMode.SchemaSaveMode.class)
            .defaultValue(SupportsSaveMode.SchemaSaveMode.CREATE_IF_NOT_EXISTS)
            .withDescription("What to do with the target table before the first write: CREATE_IF_NOT_EXISTS,"
                    + " RECREATE (drop and create it), ERROR_IF_EXISTS or IGNORE (it must exist); only when a run"
                    + " starts for the first time, not from a checkpoint or savepoint");

    public static final Option<SupportsSaveMode.DataSaveMode> DATA_SAVE_MODE = Options.key("data-save-mode")
            .enumType(SupportsSaveMode.DataSaveMode.class)
            .defaultValue(SupportsSaveMode.DataSaveMode.APPEND)
            .withDescription("What to do with the rows already in the target table: APPEND, TRUNCATE (remove them"
                    + " before the first write) or ERROR_IF_NOT_EMPTY; only when a run starts for the first time");

    /** The options of a sink with save modes. */
    public static final List<Option<?>> ALL = List.of(SAVE_MODE, DATA_SAVE_MODE);

    private SaveModeOptions() {}
}
