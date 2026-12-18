// nbb has no Maven resolver, so the tests load test.check from its source.
// This fetches test.check v1.1.1, the version deps.edn pins, into
// .test.check/ beside this script. Git checks the commit, so a moved tag fails.
import { execFileSync } from "node:child_process";
import { existsSync, rmSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const commit = "50f816191dfa6185d8b72b5c7fd84fc56241d359"; // tag v1.1.1
const dir = join(dirname(fileURLToPath(import.meta.url)), ".test.check");
const git = (...args) => execFileSync("git", ["-C", dir, ...args], { stdio: "inherit" });

const head = () => {
  try {
    return execFileSync("git", ["-C", dir, "rev-parse", "HEAD"]).toString().trim();
  } catch {
    return null;
  }
};

if (!existsSync(dir) || head() !== commit) {
  rmSync(dir, { recursive: true, force: true });
  execFileSync("git", ["init", "-q", dir], { stdio: "inherit" });
  git("fetch", "-q", "--depth", "1", "https://github.com/clojure/test.check.git", commit);
  git("checkout", "-q", "FETCH_HEAD");
}
if (head() !== commit) {
  console.error(`test.check checkout is not at ${commit}`);
  process.exit(1);
}
