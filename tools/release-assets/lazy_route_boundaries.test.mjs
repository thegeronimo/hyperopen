import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";

const sourceRoot = "src";

const optimizerModule = "portfolio_optimizer_route";

const optimizerOnlyNamespace =
  /^hyperopen\.(views\.portfolio\.optimize\.|portfolio\.route-runtime-module$|portfolio\.optimizer\.runtime-catalog$)/;

function namespaceFile(namespace) {
  const base = path.join(sourceRoot, namespace.replaceAll("-", "_").replaceAll(".", "/"));
  return [`${base}.cljs`, `${base}.cljc`].find((candidate) => fs.existsSync(candidate)) || null;
}

function balancedForm(source, opening, [open, close]) {
  const start = source.indexOf(opening);
  if (start < 0) {
    return "";
  }

  let depth = 0;
  let inString = false;
  for (let index = start; index < source.length; index += 1) {
    const character = source[index];
    if (character === '"' && source[index - 1] !== "\\") {
      inString = !inString;
    } else if (!inString && character === open) {
      depth += 1;
    } else if (!inString && character === close) {
      depth -= 1;
      if (depth === 0) {
        return source.slice(start, index + 1);
      }
    }
  }
  return source.slice(start);
}

function appModuleEntries() {
  const appBuild = balancedForm(fs.readFileSync("shadow-cljs.edn", "utf8"), ":app {", "{}");
  const entries = [...appBuild.matchAll(/:(\w+)\s+\{:entries\s+\[([^\]]*)\]/g)].map(
    ([, module, namespaces]) => [module, namespaces.split(/\s+/).filter(Boolean)]
  );
  return new Map([["main", ["hyperopen.core"]], ...entries]);
}

const requiredNamespacesCache = new Map();

function requiredNamespaces(namespace) {
  if (!requiredNamespacesCache.has(namespace)) {
    const file = namespaceFile(namespace);
    const form = file ? balancedForm(fs.readFileSync(file, "utf8"), "(:require", "()") : "";
    requiredNamespacesCache.set(
      namespace,
      [...form.matchAll(/\bhyperopen\.[a-zA-Z0-9.\-_]+/g)]
        .map(([required]) => required)
        .filter(namespaceFile)
    );
  }
  return requiredNamespacesCache.get(namespace);
}

function requireChains(entry) {
  const requiredBy = new Map([[entry, null]]);
  const queue = [entry];
  while (queue.length > 0) {
    const namespace = queue.shift();
    for (const required of requiredNamespaces(namespace)) {
      if (!requiredBy.has(required)) {
        requiredBy.set(required, namespace);
        queue.push(required);
      }
    }
  }
  return requiredBy;
}

function chainTo(requiredBy, namespace) {
  const chain = [];
  for (let current = namespace; current; current = requiredBy.get(current)) {
    chain.unshift(current);
  }
  return chain.join(" > ");
}

function optimizerChains(entry) {
  const requiredBy = requireChains(entry);
  return [...requiredBy.keys()]
    .filter((namespace) => optimizerOnlyNamespace.test(namespace))
    .map((namespace) => chainTo(requiredBy, namespace));
}

const moduleEntries = appModuleEntries();

test("the optimizer has a file of its own, which reaches its screens and runtime", () => {
  const optimizerEntries = moduleEntries.get(optimizerModule);
  assert.ok(optimizerEntries?.length > 0);
  for (const entry of optimizerEntries) {
    assert.notDeepEqual(optimizerChains(entry).filter((chain) => chain !== entry), [], entry);
  }
});

test("every other file loads without the optimizer screens and runtime", () => {
  const otherEntries = [...moduleEntries].filter(([module]) => module !== optimizerModule);
  assert.ok(otherEntries.some(([module]) => module === "portfolio_route"));
  assert.deepEqual(
    otherEntries.flatMap(([module, entries]) =>
      entries.flatMap((entry) => optimizerChains(entry).map((chain) => `${module}: ${chain}`))
    ),
    [],
    `these files must not require optimizer-only code: it would no longer ship in ${optimizerModule}`
  );
});
