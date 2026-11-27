/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { ReactNode } from "react";
import { Button, type ButtonSize, type ButtonVariant } from "./Button";
import { cx } from "./cx";
import { DropdownMenu, type MenuItem } from "./DropdownMenu";
import { Icon, type IconName } from "./Icon";

/**
 * A button with a default action and a menu of other ones beside it: the button does the default,
 * the arrow opens the menu. Both halves are disabled together, and while `loading` the button shows
 * the loading logo and the menu cannot be opened.
 */
export function SplitButton({
  children,
  icon,
  variant = "primary",
  size = "md",
  disabled = false,
  loading = false,
  onClick,
  menuLabel,
  items,
  onSelect,
  className,
}: {
  children: ReactNode;
  icon?: IconName;
  variant?: ButtonVariant;
  size?: ButtonSize;
  disabled?: boolean;
  loading?: boolean;
  onClick: () => void;
  /** The name of the menu and of the arrow that opens it, e.g. "More ways to run". */
  menuLabel: string;
  items: MenuItem[];
  onSelect: (id: string) => void;
  className?: string;
}) {
  return (
    <div role="group" className={cx("inline-flex", className)}>
      <Button
        variant={variant}
        size={size}
        icon={icon}
        loading={loading}
        disabled={disabled}
        onClick={onClick}
        className="rounded-r-none"
      >
        {children}
      </Button>
      <DropdownMenu
        label={menuLabel}
        items={items}
        onSelect={onSelect}
        trigger={(props) => (
          <Button
            {...props}
            variant={variant}
            size={size}
            disabled={disabled || loading}
            aria-label={menuLabel}
            className={cx(
              "rounded-l-none px-2",
              variant === "primary" || variant === "danger" ? "border-l border-primary-fg/25" : "-ml-px",
            )}
          >
            <Icon name="chevronDown" size={14} />
          </Button>
        )}
      />
    </div>
  );
}
