/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { useEffect, useState } from "react";
import { Input } from "@/ui";

/** An input that commits its value on Enter or when it loses the focus. */
export function CommitInput({
  value,
  onCommit,
  mono = false,
  ...rest
}: {
  label: string;
  value: string;
  onCommit: (value: string) => void;
  mono?: boolean;
  placeholder?: string;
  hideLabel?: boolean;
  className?: string;
}) {
  const [draft, setDraft] = useState(value);
  useEffect(() => setDraft(value), [value]);
  return (
    <Input
      {...rest}
      value={draft}
      className={[mono ? "[&_input]:font-mono" : "", rest.className ?? ""].join(" ").trim() || undefined}
      onChange={(e) => setDraft(e.target.value)}
      onBlur={() => {
        if (draft !== value) onCommit(draft);
      }}
      onKeyDown={(e) => {
        if (e.key === "Enter") (e.target as HTMLInputElement).blur();
        if (e.key === "Escape") setDraft(value);
      }}
    />
  );
}
