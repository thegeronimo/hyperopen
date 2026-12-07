import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";

const realRepoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../..");
const skillsDir = path.join(realRepoRoot, ".agents", "skills");

async function listSkillDirs() {
  if (!(await fileExists(skillsDir))) {
    return [];
  }
  const entries = await fs.readdir(skillsDir, { withFileTypes: true });
  return entries.filter((entry) => entry.isDirectory()).map((entry) => entry.name).sort();
}

async function fileExists(filePath) {
  try {
    await fs.access(filePath);
    return true;
  } catch {
    return false;
  }
}

function implicitInvocationPolicies(text) {
  const values = [];
  let inPolicy = false;
  let childIndent = null;
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.replace(/\s+#.*$/, "").replace(/^#.*$/, "");
    if (line.trim() === "") {
      continue;
    }
    if (/^\S/.test(line)) {
      inPolicy = /^policy:\s*$/.test(line);
      childIndent = null;
      continue;
    }
    if (!inPolicy) {
      continue;
    }
    const indent = line.match(/^ */)[0].length;
    childIndent ??= indent;
    const setting = indent === childIndent && line.match(/^ +allow_implicit_invocation:\s*(\S+)\s*$/);
    if (setting) {
      values.push(setting[1]);
    }
  }
  return values;
}

test("every skill with agents/openai.yaml disables implicit invocation", async () => {
  const withPolicy = [];
  for (const dir of await listSkillDirs()) {
    const yamlPath = path.join(skillsDir, dir, "agents", "openai.yaml");
    if (await fileExists(yamlPath)) {
      withPolicy.push(dir);
      const policies = implicitInvocationPolicies(await fs.readFile(yamlPath, "utf8"));
      assert.deepEqual(policies, ["false"], `.agents/skills/${dir}/agents/openai.yaml policy.allow_implicit_invocation`);
    }
  }
  assert.ok(withPolicy.length > 0, "expected at least one skill with agents/openai.yaml");
});

test("workflow skills ship an agents/openai.yaml", async () => {
  const dirs = await listSkillDirs();
  for (const dir of ["feature-flow", "bug-flow", "ui-flow"].filter((name) => dirs.includes(name))) {
    const yamlPath = path.join(skillsDir, dir, "agents", "openai.yaml");
    assert.ok(await fileExists(yamlPath), `.agents/skills/${dir}/agents/openai.yaml must exist`);
  }
});

test("implicit invocation parser handles comments, CRLF, nesting and duplicates", () => {
  assert.deepEqual(implicitInvocationPolicies("policy:\r\n  allow_implicit_invocation: false # why\r\n"), ["false"]);
  assert.deepEqual(implicitInvocationPolicies("other:\n  allow_implicit_invocation: false\n"), []);
  assert.deepEqual(implicitInvocationPolicies("policy:\n  nested:\n    allow_implicit_invocation: false\n"), []);
  assert.deepEqual(
    implicitInvocationPolicies("policy:\n  allow_implicit_invocation: false\n  allow_implicit_invocation: true\n"),
    ["false", "true"]
  );
});
