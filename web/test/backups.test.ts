// Admin › Security › Back up automatically (src/lib/backups.ts): how the last one went, what went
// wrong in plain words, when the next is due, and how many to keep (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import { backupProblem, keepCount, lastBackupLine, nextBackupLine } from "../src/lib/backups.ts";
import type { BackupStatus } from "../src/lib/types.ts";

const when = (ms: number) => new Date(ms).toISOString().slice(0, 16).replace("T", " ");
const at = Date.UTC(2026, 11, 2, 3, 0);
const status = (s: Partial<BackupStatus>): BackupStatus => ({
  schedule: { every: "DAILY", keep: 7, folder: "" }, folder: "/data/backups", defaultFolder: "/data/backups", kept: 0, ...s,
});

test("the last backup, or that there's none yet, or one under way", () => {
  assert.equal(lastBackupLine(status({}), when), "No automatic backup yet");
  assert.equal(lastBackupLine(status({ lastAt: at, lastBytes: 812_000_000 }), when), "Last backup 2026-12-02 03:00 · 812 MB");
  assert.equal(lastBackupLine(status({ lastAt: at, running: true }), when), "Making a backup now…");
});

test("a failure is said plainly, and goes once one works", () => {
  assert.equal(backupProblem(status({}), when), null);
  assert.equal(
    backupProblem(status({ lastError: "Not enough free space in /data/backups: a backup needs about 900 MB, and 120 MB is free", lastErrorAt: at }), when),
    "The backup on 2026-12-02 03:00 didn't work: Not enough free space in /data/backups: a backup needs about 900 MB, and 120 MB is free. It tries again at the next one.",
  );
});

test("when the next is due, and where they're kept", () => {
  assert.equal(nextBackupLine(status({ schedule: { every: "OFF", keep: 7, folder: "" } }), when), null);
  assert.equal(nextBackupLine(status({ nextAt: at }), when), "Next 2026-12-02 03:00 · keeping the last 7 in /data/backups");
  assert.equal(nextBackupLine(status({ schedule: { every: "WEEKLY", keep: 1, folder: "/mnt/b" }, folder: "/mnt/b" }), when), "keeping the last one in /mnt/b");
});

test("keeping 1 to 365", () => {
  assert.equal(keepCount(7), 7);
  for (const n of [null, 0, -1, 366, 2.5]) assert.equal(keepCount(n), null);
});
