import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { existsSync, mkdtempSync, realpathSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { landWorktree, LandError, parseWorktrees } from "./land_worktree.mjs";

function git(cwd, ...args) {
  return execFileSync("git", args, { cwd, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
}

function repoWithWorktree() {
  const root = realpathSync(mkdtempSync(join(tmpdir(), "land-")));
  const main = join(root, "main");
  execFileSync("git", ["init", "-q", "-b", "main", main]);
  git(main, "config", "user.email", "t@example.invalid");
  git(main, "config", "user.name", "t");
  writeFileSync(join(main, "a.txt"), "one\n");
  git(main, "add", "a.txt");
  git(main, "commit", "-qm", "init");
  const feature = join(root, "feature");
  git(main, "worktree", "add", "-q", "-b", "feature/x", feature);
  return { main, feature };
}

test("lands a committed feature branch into main and removes the worktree", () => {
  const { main, feature } = repoWithWorktree();
  writeFileSync(join(feature, "b.txt"), "two\n");
  git(feature, "add", "b.txt");
  const result = landWorktree({ cwd: feature, message: "add b" });
  assert.equal(result.branch, "feature/x");
  assert.equal(git(main, "log", "-1", "--format=%s"), "add b");
  assert.equal(existsSync(feature), false);
  assert.equal(git(main, "branch", "--list", "feature/x"), "");
});

test("refuses to land with unstaged changes", () => {
  const { main, feature } = repoWithWorktree();
  writeFileSync(join(feature, "a.txt"), "changed\n");
  assert.throws(() => landWorktree({ cwd: feature }), LandError);
  assert.equal(git(main, "log", "-1", "--format=%s"), "init");
  assert.equal(existsSync(feature), true);
});

test("refuses staged changes without a commit message", () => {
  const { feature } = repoWithWorktree();
  writeFileSync(join(feature, "b.txt"), "two\n");
  git(feature, "add", "b.txt");
  assert.throws(() => landWorktree({ cwd: feature }), /--message/);
});

test("aborts on rebase conflict and keeps branch and worktree", () => {
  const { main, feature } = repoWithWorktree();
  writeFileSync(join(main, "a.txt"), "main side\n");
  git(main, "commit", "-qam", "main edit");
  writeFileSync(join(feature, "a.txt"), "feature side\n");
  git(feature, "commit", "-qam", "feature edit");
  assert.throws(() => landWorktree({ cwd: feature }), /conflicts/);
  assert.equal(git(main, "log", "-1", "--format=%s"), "main edit");
  assert.equal(existsSync(feature), true);
  assert.equal(git(feature, "rev-parse", "--abbrev-ref", "HEAD"), "feature/x");
});

test("never configures a remote push", () => {
  const { main, feature } = repoWithWorktree();
  writeFileSync(join(feature, "b.txt"), "two\n");
  git(feature, "add", "b.txt");
  landWorktree({ cwd: feature, message: "add b" });
  assert.equal(git(main, "remote"), "");
});

test("parses porcelain worktree listings", () => {
  const parsed = parseWorktrees("worktree /a\nHEAD 1\nbranch refs/heads/main\n\nworktree /b\nHEAD 2\ndetached\n");
  assert.deepEqual(parsed.map((w) => w.worktree), ["/a", "/b"]);
  assert.equal(parsed[0].branch, "refs/heads/main");
  assert.equal(parsed[1].detached, true);
});
