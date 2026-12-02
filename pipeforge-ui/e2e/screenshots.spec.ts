/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

// Screenshots for the documentation: every page in light and dark, English and Chinese, written
// to docs/public/screenshots/ui/<page>-<theme>-<language>.png. Run with: pnpm screenshots
// UI changes regenerate them in the same commit.

import { fileURLToPath } from "node:url";
import { expect, test } from "@playwright/test";
import { EXAMPLE_JOB } from "../src/features/job-editor/example";
import { MAPPED_SHOT, RULES_SHOT, RECOVERY_SHOT, ROLLBACK_SHOT, SCHEMA_SHOT } from "./jobs";
import { FAILED_RUN_ID, mockServer, RUN_ID } from "./mocks";

const OUT = fileURLToPath(new URL("../../docs/public/screenshots/ui/", import.meta.url));

interface Shot {
  name: string;
  path: string;
  /** Text that is visible once the page is ready, per language. */
  ready: Record<"en-US" | "zh-CN", string>;
  /** A job draft for the editor. */
  draft?: string;
  /** A tab to open before the screenshot, per language. */
  tab?: Record<"en-US" | "zh-CN", string | RegExp>;
  /** A button to press before the screenshot, per language, and text to wait for afterwards. */
  click?: {
    button: Record<"en-US" | "zh-CN", string>;
    /** An item of the menu the button opens, to choose afterwards. */
    item?: Record<"en-US" | "zh-CN", string>;
    then?: string | Record<"en-US" | "zh-CN", string>;
  };
  /** A choice (radio) to pick before the screenshot, per language. */
  pick?: Record<"en-US" | "zh-CN", string>;
  /** A heading to scroll into view before the screenshot, per language. */
  scroll?: Record<"en-US" | "zh-CN", string>;
  /** A region to scroll to the middle of the page before the screenshot, per language. */
  region?: Record<"en-US" | "zh-CN", string>;
}

const PAGES: Shot[] = [
  { name: "overview", path: "/", ready: { "en-US": "Connected", "zh-CN": "已连接" } },
  {
    name: "job-editor",
    path: "/editor",
    ready: { "en-US": "Valid", "zh-CN": "合法" },
    draft: EXAMPLE_JOB,
    tab: { "en-US": "Plan", "zh-CN": "计划" },
  },
  {
    name: "plugins",
    path: "/plugins?type=source&component=fake&plugin=fake%400.1.0",
    ready: { "en-US": "Rows to generate; the source is bounded.", "zh-CN": "Rows to generate; the source is bounded." },
  },
  {
    name: "functions",
    path: "/functions",
    ready: { "en-US": "88 functions", "zh-CN": "88 个函数" },
    click: { button: { "en-US": "Evaluate", "zh-CN": "求值" }, then: "PIPEFORGE pays 25.00" },
  },
  { name: "runs", path: "/runs", ready: { "en-US": "users-sync", "zh-CN": "users-sync" } },
  {
    name: "run-detail",
    path: `/runs/${RUN_ID}`,
    ready: { "en-US": "The target is the slowest part", "zh-CN": "目标端最慢" },
  },
  {
    name: "run-metrics",
    path: `/runs/${RUN_ID}?tab=metrics`,
    ready: { "en-US": "orders → warehouse", "zh-CN": "orders → warehouse" },
  },
  {
    name: "run-plan",
    path: `/runs/${RUN_ID}?tab=plan&node=warehouse`,
    ready: { "en-US": "Bytes out", "zh-CN": "输出字节" },
  },
  {
    name: "run-splits",
    path: `/runs/${RUN_ID}?tab=splits`,
    ready: { "en-US": "9 of 13 splits read", "zh-CN": "已读完 9 / 13 个分片" },
  },
  {
    name: "run-pause",
    path: `/runs/${RUN_ID}`,
    ready: { "en-US": "The target is the slowest part", "zh-CN": "目标端最慢" },
    click: {
      button: { "en-US": "Pause", "zh-CN": "暂停" },
      then: { "en-US": "Savepoint name", "zh-CN": "Savepoint 名称" },
    },
  },
  {
    name: "run-tables",
    path: `/runs/${RUN_ID}?tab=tables&table=orders%2Fshop.orders`,
    ready: { "en-US": "Schemas registered by the run", "zh-CN": "运行登记的 Schema" },
  },
  {
    name: "run-table-schemas",
    path: `/runs/${RUN_ID}?tab=tables&table=orders%2Fshop.orders`,
    ready: { "en-US": "Schemas registered by the run", "zh-CN": "运行登记的 Schema" },
    scroll: { "en-US": "shop.orders at orders", "zh-CN": "orders 上的 shop.orders" },
  },
  {
    name: "run-checkpoints",
    path: `/runs/${RUN_ID}?tab=checkpoints`,
    ready: { "en-US": "before-index-rebuild", "zh-CN": "before-index-rebuild" },
  },
  {
    name: "run-attempts",
    path: `/runs/${RUN_ID}?tab=attempts`,
    ready: { "en-US": `checkpoints/${RUN_ID}/chk-4/`, "zh-CN": `checkpoints/${RUN_ID}/chk-4/` },
  },
  {
    name: "run-rollbacks",
    path: `/runs/${FAILED_RUN_ID}?tab=attempts`,
    ready: { "en-US": "Asked for by hand", "zh-CN": "手动发起" },
  },
  {
    name: "run-rollback",
    path: `/runs/${FAILED_RUN_ID}?tab=attempts`,
    ready: { "en-US": "Asked for by hand", "zh-CN": "手动发起" },
    click: {
      button: { "en-US": "Roll back again", "zh-CN": "重新回滚" },
      then: { "en-US": "Roll back users-sync again?", "zh-CN": "重新回滚 users-sync？" },
    },
  },
  {
    name: "run-logs",
    path: `/runs/${RUN_ID}?tab=logs`,
    ready: {
      "en-US": "java.sql.SQLTransientConnectionException: Communications link failure",
      "zh-CN": "java.sql.SQLTransientConnectionException: Communications link failure",
    },
  },
  { name: "cluster", path: "/cluster", ready: { "en-US": "worker-3", "zh-CN": "worker-3" } },
  {
    name: "cluster-health",
    path: "/cluster",
    ready: { "en-US": "worker-3", "zh-CN": "worker-3" },
    region: { "en-US": "Health of worker-2", "zh-CN": "worker-2 的健康状况" },
  },
  { name: "error-codes", path: "/errors", ready: { "en-US": "28 codes", "zh-CN": "28 个错误码" } },
  {
    name: "field-mapping",
    path: "/editor",
    ready: { "en-US": "Valid", "zh-CN": "合法" },
    draft: MAPPED_SHOT,
    tab: { "en-US": "Mapping", "zh-CN": "映射" },
    click: { button: { "en-US": "amount_cents, DECIMAL(14, 2)", "zh-CN": "amount_cents，DECIMAL(14, 2)" } },
  },
  {
    name: "field-mapping-rules",
    path: "/editor",
    ready: { "en-US": "Valid", "zh-CN": "合法" },
    draft: RULES_SHOT,
    tab: { "en-US": "Mapping", "zh-CN": "映射" },
    pick: { "en-US": "Rules (3)", "zh-CN": "规则（3）" },
  },
  {
    name: "field-mapping-preview",
    path: "/editor",
    ready: { "en-US": "Valid", "zh-CN": "合法" },
    draft: RULES_SHOT,
    tab: { "en-US": "Mapping", "zh-CN": "映射" },
    click: { button: { "en-US": "customer_name, STRING(20)", "zh-CN": "customer_name，STRING(20)" } },
  },
  {
    name: "job-editor-options",
    path: "/editor",
    ready: { "en-US": "Valid", "zh-CN": "合法" },
    draft: EXAMPLE_JOB,
    click: { button: { "en-US": "Go to YAML", "zh-CN": "定位到 YAML" } },
  },
  {
    name: "job-editor-preview",
    path: "/editor",
    ready: { "en-US": "Valid", "zh-CN": "合法" },
    draft: EXAMPLE_JOB,
    click: {
      button: { "en-US": "More ways to run", "zh-CN": "更多运行方式" },
      item: { "en-US": "Dry run", "zh-CN": "试运行" },
      then: "Margaret",
    },
  },
  {
    name: "job-editor-recovery",
    path: "/editor",
    ready: { "en-US": "Valid", "zh-CN": "合法" },
    draft: RECOVERY_SHOT,
    pick: { "en-US": "Recovery", "zh-CN": "恢复" },
    scroll: { "en-US": "Restart strategy", "zh-CN": "重启策略" },
  },
  {
    name: "job-editor-rollback",
    path: "/editor",
    ready: { "en-US": "Valid", "zh-CN": "合法" },
    draft: ROLLBACK_SHOT,
    pick: { "en-US": "Recovery", "zh-CN": "恢复" },
    scroll: { "en-US": "Sinks", "zh-CN": "Sink" },
  },
  {
    name: "job-editor-schema",
    path: "/editor",
    ready: { "en-US": "Valid", "zh-CN": "合法" },
    draft: SCHEMA_SHOT,
    tab: { "en-US": /^Schema/, "zh-CN": /^Schema/ },
  },
  {
    name: "job-editor-problem",
    path: "/editor",
    ready: { "en-US": "1 problem(s)", "zh-CN": "1 个问题" },
    draft: EXAMPLE_JOB.replace("type: console", "type: kafka"),
  },
];

for (const shot of PAGES) {
  for (const theme of ["light", "dark"] as const) {
    for (const language of ["en-US", "zh-CN"] as const) {
      test(`${shot.name} ${theme} ${language}`, async ({ page }) => {
        await mockServer(page);
        await page.addInitScript(
          (preferences) => {
            localStorage.setItem("pipeforge-theme", preferences.theme);
            localStorage.setItem("pipeforge-language", preferences.language);
            if (preferences.draft !== undefined) localStorage.setItem("pipeforge-job-draft", preferences.draft);
          },
          { theme, language, draft: shot.draft },
        );
        await page.goto(shot.path);
        await expect(page.getByText(shot.ready[language], { exact: true })).toBeVisible();
        if (shot.tab) await page.getByRole("tab", { name: shot.tab[language] }).click();
        if (shot.pick) await page.getByRole("radio", { name: shot.pick[language], exact: true }).click();
        if (shot.scroll) {
          await page.getByRole("heading", { name: shot.scroll[language], exact: true }).evaluate((heading) => {
            heading.scrollIntoView({ block: "start" });
          });
        }
        if (shot.region) {
          await page.getByRole("region", { name: shot.region[language], exact: true }).evaluate((region) => {
            region.scrollIntoView({ block: "center" });
          });
        }
        if (shot.click) {
          await page.getByRole("button", { name: shot.click.button[language], exact: true }).click();
          if (shot.click.item) await page.getByRole("menuitem", { name: shot.click.item[language] }).click();
          const then = typeof shot.click.then === "string" ? shot.click.then : shot.click.then?.[language];
          if (then) await expect(page.getByText(then)).toBeVisible();
        }
        await page.mouse.move(0, 0);
        await page.screenshot({ path: `${OUT}${shot.name}-${theme}-${language}.png`, animations: "disabled" });
      });
    }
  }
}
