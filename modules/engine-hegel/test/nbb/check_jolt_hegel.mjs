// Before the nbb suite runs, check that the jolt-hegel checkout it will load
// is at the commit modules/engine-hegel pins. nbb loads jolt-hegel from source,
// so a checkout at another commit would qualify the engine against code it
// does not depend on.
//
// JOLT_HEGEL names the checkout; without it, the suite uses a jolt-hegel
// checkout beside this repository, as package.json does.
// Set JOLT_HEGEL_ANY_COMMIT=1 to run against another commit on purpose.
import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const moduleDir = resolve(here, "../..");
const checkout = resolve(here, process.env.JOLT_HEGEL || "../../../../../jolt-hegel");

function pinnedSha(file) {
  const text = readFileSync(resolve(moduleDir, file), "utf8");
  const at = text.indexOf("io.github.chucklehead-dev/jolt-hegel");
  const match = at >= 0 && /:git\/sha\s+"([0-9a-f]{40})"/.exec(text.slice(at));
  if (!match) throw new Error(`no jolt-hegel :git/sha in modules/engine-hegel/${file}`);
  return match[1];
}

function fail(lines) {
  console.error(["jolt-hegel checkout check failed:", ...lines.map((l) => "  " + l)].join("\n"));
  process.exit(1);
}

const pin = pinnedSha("deps.edn");
const bbPin = pinnedSha("bb.edn");
if (bbPin !== pin) {
  fail([`deps.edn pins ${pin} but bb.edn pins ${bbPin}; pin both to the same commit.`]);
}

if (!existsSync(resolve(checkout, "src/hegel/core.cljc"))) {
  fail([
    `no jolt-hegel source at ${checkout}.`,
    "Set JOLT_HEGEL to a jolt-hegel checkout, for example:",
    `git clone https://github.com/chucklehead-dev/jolt-hegel.git && git -C jolt-hegel checkout ${pin}`,
  ]);
}

const anyCommit = process.env.JOLT_HEGEL_ANY_COMMIT === "1";

let head;
try {
  head = execFileSync("git", ["-C", checkout, "rev-parse", "HEAD"],
                      { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim();
} catch {
  if (!anyCommit) {
    fail([`${checkout} is not a git checkout, so its commit can't be checked.`,
          "Set JOLT_HEGEL_ANY_COMMIT=1 to run anyway."]);
  }
  console.log(`jolt-hegel: ${checkout}, not a git checkout; commit unchecked (JOLT_HEGEL_ANY_COMMIT=1)`);
  process.exit(0);
}

if (head !== pin && !anyCommit) {
  fail([
    `${checkout} is at ${head},`,
    `but modules/engine-hegel pins jolt-hegel ${pin}.`,
    `Check out the pinned commit (git -C ${checkout} fetch origin ${pin} && git -C ${checkout} checkout ${pin}),`,
    "point JOLT_HEGEL at a checkout of it, or set JOLT_HEGEL_ANY_COMMIT=1 to run against this commit on purpose.",
  ]);
}

const dirty = execFileSync("git", ["-C", checkout, "status", "--porcelain", "--untracked-files=no"],
                           { encoding: "utf8" }).trim();
const note = head === pin ? "the pinned commit" : "NOT the pinned commit (JOLT_HEGEL_ANY_COMMIT=1)";
console.log(`jolt-hegel: ${checkout} at ${head.slice(0, 7)}, ${note}`);
if (dirty) console.warn(`warning: ${checkout} has uncommitted changes to tracked files`);
