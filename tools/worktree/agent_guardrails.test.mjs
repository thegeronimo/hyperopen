import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const settings = JSON.parse(readFileSync(".claude/settings.json", "utf8"));
const gated = [...(settings.permissions?.ask ?? []), ...(settings.permissions?.deny ?? [])];

for (const rule of ["Bash(git push:*)", "Bash(git pull --rebase:*)", "Bash(git pull -r:*)", "Bash(bd sync:*)", "Bash(bd dolt push:*)"]) {
  test(`remote sync needs explicit approval: ${rule}`, () => {
    assert.ok(gated.includes(rule), `.claude/settings.json must ask or deny ${rule}`);
  });
}

test("no remote-sync rule is pre-approved", () => {
  const allowed = settings.permissions?.allow ?? [];
  assert.equal(allowed.filter((r) => /git push|git pull|bd (sync|dolt)/.test(r)).length, 0);
});
