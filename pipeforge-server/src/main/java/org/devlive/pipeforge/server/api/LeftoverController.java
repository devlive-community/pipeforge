/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.extensions.Extension;
import io.swagger.v3.oas.annotations.extensions.ExtensionProperty;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.devlive.pipeforge.server.run.LeftoverSweeper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What runs left on the targets of their sinks, and the sweeps that clean it up. */
@RestController
@RequestMapping("/api/v1/leftovers")
@Tag(name = "runs", description = "Runs of jobs on the cluster")
public class LeftoverController {

    private final LeftoverSweeper sweeper;

    public LeftoverController(LeftoverSweeper sweeper) {
        this.sweeper = sweeper;
    }

    @GetMapping
    @Operation(
            operationId = "getLeftovers",
            summary = "Get what runs left",
            description = "The last sweep of the targets of sinks with on-failure: rollback: the staging tables and"
                    + " rows that runs left, and orphanStagingObjects, how many wait to be cleaned up. Sweeps once"
                    + " when none ran yet.",
            extensions =
                    @Extension(
                            name = Docs.ZH,
                            properties = {
                                @ExtensionProperty(name = "summary", value = "查看运行的残留"),
                                @ExtensionProperty(
                                        name = "description",
                                        value = "最近一次对配置了 on-failure: rollback 的 Sink 目标端的扫描：运行留下的暂存表和数据，"
                                                + "以及 orphanStagingObjects（等待清理的数量）。尚未扫描过时先扫描一次。")
                            }))
    public LeftoverSweeper.Sweep get() {
        return sweeper.last().orElseGet(sweeper::sweep);
    }

    @PostMapping("/sweep")
    @Operation(
            operationId = "sweepLeftovers",
            summary = "Sweep what runs left",
            description = "Sweeps now, as the server does every pipeforge.rollback.sweep-interval: cleans up what"
                    + " runs that ended longer than rollback.keep-staging ago left, and returns the sweep.",
            extensions =
                    @Extension(
                            name = Docs.ZH,
                            properties = {
                                @ExtensionProperty(name = "summary", value = "扫描运行的残留"),
                                @ExtensionProperty(
                                        name = "description",
                                        value = "立即扫描一次（服务端每隔 pipeforge.rollback.sweep-interval 扫描一次）：清理结束时间超过"
                                                + " rollback.keep-staging 的运行留下的内容，并返回本次扫描的结果。")
                            }))
    public LeftoverSweeper.Sweep sweep() {
        return sweeper.sweep();
    }
}
