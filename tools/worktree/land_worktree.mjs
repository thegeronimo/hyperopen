#!/usr/bin/env node
import { execFileSync } from "node:child_process";
import { realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

export class LandError extends Error {}

function git(cwd, args) {
  return execFileSync("git", args, { cwd, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
}

function gitOk(cwd, args) {
  try {
    git(cwd, args);
    return true;
  } catch {
    return false;
  }
}

export function parseWorktrees(porcelain) {
  return porcelain
    .split(/\n\n+/)
    .map((block) => block.trim())
    .filter(Boolean)
    .map((block) => {
      const entry = {};
      for (const line of block.split("\n")) {
        const [key, ...rest] = line.split(" ");
        entry[key] = rest.join(" ") || true;
      }
      return entry;
    });
}

export function landWorktree({ cwd = process.cwd(), mainBranch = "main", message, now = new Date() } = {}) {
  const featurePath = realpathSync(git(cwd, ["rev-parse", "--show-toplevel"]));
  if (!gitOk(featurePath, ["diff", "--quiet"])) {
    throw new LandError("Unstaged changes present: stage or discard them before landing.");
  }

  let branch = git(featurePath, ["rev-parse", "--abbrev-ref", "HEAD"]);
  if (branch === "HEAD") {
    branch = `land/${now.toISOString().replace(/[-:.TZ]/g, "").slice(0, 14)}`;
    git(featurePath, ["switch", "-c", branch]);
  }
  if (branch === mainBranch) {
    throw new LandError(`Already on ${mainBranch}; run this from the feature worktree.`);
  }

  if (!gitOk(featurePath, ["diff", "--cached", "--quiet"])) {
    if (!message) {
      throw new LandError("Staged changes present: pass --message to commit them before landing.");
    }
    git(featurePath, ["commit", "-m", message]);
  }

  if (!gitOk(featurePath, ["rebase", mainBranch])) {
    gitOk(featurePath, ["rebase", "--abort"]);
    throw new LandError(`Rebase of ${branch} onto ${mainBranch} hit conflicts; aborted. Resolve by hand, then rerun.`);
  }

  const worktrees = parseWorktrees(git(featurePath, ["worktree", "list", "--porcelain"]));
  const mainWorktree = worktrees.find((w) => w.branch === `refs/heads/${mainBranch}`);
  if (mainWorktree) {
    git(mainWorktree.worktree, ["merge", "--ff-only", branch]);
  } else {
    git(featurePath, ["fetch", ".", `${branch}:${mainBranch}`]);
  }

  const primary = realpathSync(worktrees[0].worktree);
  if (primary === featurePath) {
    return { branch, mainBranch, removedWorktree: null };
  }
  git(primary, ["worktree", "remove", featurePath]);
  git(primary, ["branch", "-d", branch]);
  return { branch, mainBranch, removedWorktree: featurePath };
}

function main(argv) {
  const messageIndex = argv.indexOf("--message");
  const message = messageIndex >= 0 ? argv[messageIndex + 1] : undefined;
  try {
    const result = landWorktree({ message });
    console.log(`[land:worktree] ${result.branch} fast-forwarded into ${result.mainBranch}` +
      (result.removedWorktree ? `; removed ${result.removedWorktree}` : "") + ". Nothing was pushed.");
    return 0;
  } catch (error) {
    console.error(`[land:worktree] ${error.message}`);
    return 1;
  }
}

if (process.argv[1] && realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  process.exit(main(process.argv.slice(2)));
}
