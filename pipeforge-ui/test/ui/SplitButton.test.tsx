/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { SplitButton } from "@/ui";

function split(props: Partial<Parameters<typeof SplitButton>[0]> = {}) {
  const calls: string[] = [];
  render(
    <SplitButton
      icon="play"
      onClick={() => calls.push("run")}
      menuLabel="More ways to run"
      items={[
        { id: "dry-run", label: "Dry run" },
        { id: "later", label: "Later" },
      ]}
      onSelect={(id) => calls.push(id)}
      {...props}
    >
      Run
    </SplitButton>,
  );
  return calls;
}

describe("SplitButton", () => {
  it("does its default with the button and the others from the menu", async () => {
    const calls = split();
    expect(screen.getByRole("group")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    const arrow = screen.getByRole("button", { name: "More ways to run" });
    expect(arrow).toHaveAttribute("aria-haspopup", "menu");
    await userEvent.click(arrow);
    expect(screen.getByRole("menu", { name: "More ways to run" })).toBeInTheDocument();
    await userEvent.click(screen.getByRole("menuitem", { name: "Dry run" }));
    expect(calls).toEqual(["run", "dry-run"]);
    expect(screen.queryByRole("menu")).not.toBeInTheDocument();
  });

  it("opens the menu from the keyboard", async () => {
    const calls = split();
    screen.getByRole("button", { name: "More ways to run" }).focus();
    await userEvent.keyboard("{ArrowDown}");
    expect(screen.getByRole("menuitem", { name: "Dry run" })).toHaveFocus();
    await userEvent.keyboard("{ArrowDown}{Enter}");
    expect(calls).toEqual(["later"]);
  });

  it("disables both halves together, and the menu while it is busy", () => {
    split({ disabled: true });
    expect(screen.getByRole("button", { name: "Run" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "More ways to run" })).toBeDisabled();
  });

  it("shows that its default action runs", () => {
    split({ loading: true });
    expect(screen.getByRole("button", { name: "Run" })).toHaveAttribute("aria-busy", "true");
    expect(screen.getByRole("button", { name: "More ways to run" })).toBeDisabled();
  });
});
