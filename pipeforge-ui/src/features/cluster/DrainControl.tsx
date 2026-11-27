/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { api } from "@/api/client";
import { useT } from "@/i18n";
import { Button, ConfirmDialog } from "@/ui";

/**
 * Drains a worker, so that it takes no new tasks while its running tasks finish where they are, or
 * gives a drained one new tasks again; asks first in a dialog that keeps the error when the server
 * refuses.
 */
export function DrainControl({ worker, draining }: { worker: string; draining: boolean }) {
  const t = useT();
  const [open, setOpen] = useState(false);
  const queries = useQueryClient();
  const which = draining ? "uncordon" : "drain";
  const action = useMutation<unknown, Error, "drain" | "uncordon">({
    mutationFn: (kind) => (kind === "drain" ? api.drainWorker(worker) : api.uncordonWorker(worker)),
    onSuccess: () => {
      setOpen(false);
      void queries.invalidateQueries({ queryKey: ["cluster"] });
    },
  });
  return (
    <>
      <Button
        size="sm"
        variant="secondary"
        icon={draining ? "play" : "pause"}
        onClick={() => {
          action.reset();
          setOpen(true);
        }}
      >
        {t(`cluster.drain.${which}.button`)}
      </Button>
      <ConfirmDialog
        open={open}
        title={t(`cluster.drain.${which}.title`, { worker })}
        description={t(`cluster.drain.${which}.description`)}
        confirmLabel={t(`cluster.drain.${which}.confirm`)}
        cancelLabel={t("cluster.drain.keep")}
        busyLabel={t(`cluster.drain.${which}.busy`)}
        busy={action.isPending}
        error={action.isError ? t("cluster.drain.failed", { message: action.error.message }) : null}
        onConfirm={() => action.mutate(which)}
        onClose={() => setOpen(false)}
      />
    </>
  );
}
