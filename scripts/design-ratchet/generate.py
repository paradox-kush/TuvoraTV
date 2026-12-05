#!/usr/bin/env python3
"""Generate the inputs of the design-system ratchet (DesignArchitectureTest).

The ratchet (research/design-system/spec/FORK-FIX-PLAN.md, "The ratchet", DR-29) keeps fork UI on
upstream's components: fork code names none of TextButton( IconButton( AlertDialog( BasicAlertDialog(
CircularProgressIndicator( Switch( Checkbox( RadioButton(  (plus Toast.makeText( on NuvioTV).

"Fork code" is measured against the last upstream (NuvioMedia) commit merged into this repo:
  * a file ABSENT upstream is fork-owned: every occurrence counts;
  * a file PRESENT upstream may keep upstream's own occurrences (its allowance); only the fork's
    extra occurrences count.

This script writes two committed resources next to the test, both derived from git, never by hand:
  fork-owned-files.txt   the repo paths absent at the upstream commit
  upstream-allowance.tsv path <TAB> category <TAB> upstream's own count (non-zero rows only)

RE-RUN IT AT EVERY UPSTREAM SYNC (NuvioMobile/Docs/UPSTREAM_MERGE_PLAYBOOK.md), passing the upstream
commit the merge brought in, and commit the result with the merge. Never re-run with --baseline after
the first time: the baseline only shrinks, by hand, as lanes fix files.

Usage (from the repo root):
  python3 scripts/design-ratchet/generate.py --upstream <merged-upstream-sha> [--ref HEAD]
  python3 scripts/design-ratchet/generate.py --upstream <sha> --check     # print today's fork counts
  python3 scripts/design-ratchet/generate.py --upstream <sha> --baseline [--lanes FORK-FIX-PLAN.md]

Counting MUST stay identical to DesignArchitectureTest.kt: block comments and whole-line // comments
are stripped first, then each category regex is counted.
"""
import argparse
import collections
import os
import re
import subprocess
import sys

# A component call: NAME( optionally qualified by a lowercase package path (androidx.compose.material3.Switch(
# counts), but never a declaration (`data class Switch(`) or a type-qualified case (`PrimaryAction.Switch(x)`):
# sealed-class cases named Switch are not the Material toggle.
_CALL = r"(?<![\w.])(?<!class )(?<!fun )(?:[a-z_]\w*\.)*"

CATEGORIES = collections.OrderedDict([
    ("TextButton", _CALL + r"TextButton\("),
    ("IconButton", _CALL + r"IconButton\("),
    ("AlertDialog", _CALL + r"(?:Basic)?AlertDialog\("),
    ("Spinner", _CALL + r"CircularProgressIndicator\("),
    ("Toggle", _CALL + r"(?:Switch|Checkbox|RadioButton)\("),
    ("Toast", r"\bToast\.makeText\("),  # NuvioTV only
])

# repo kind -> (scanned root, test resources dir, baseline file, baseline package, categories)
KMP_CATS = [c for c in CATEGORIES if c != "Toast"]
KINDS = {
    "tv": ("app/src/main/java/com/nuvio/tv/",
           "app/src/test/resources/design-ratchet",
           "app/src/test/java/com/nuvio/tv/arch/DesignBaseline.kt",
           "com.nuvio.tv.arch", list(CATEGORIES)),
    "mobile": ("composeApp/src/",
               "composeApp/src/androidHostTest/resources/design-ratchet",
               "composeApp/src/androidHostTest/kotlin/com/nuvio/app/arch/DesignBaseline.kt",
               "com.nuvio.app.arch", KMP_CATS),
    "desktop": ("composeApp/src/",
                "composeApp/src/desktopTest/resources/design-ratchet",
                "composeApp/src/desktopTest/kotlin/com/nuvio/app/arch/DesignBaseline.kt",
                "com.nuvio.app.arch", KMP_CATS),
}

BLOCK_COMMENT = re.compile(r"/\*[\s\S]*?\*/")
LINE_COMMENT = re.compile(r"(?m)^\s*//.*$")
TEST_SOURCE_SET = re.compile(r"^composeApp/src/[A-Za-z]*Test/")


def git(*args):
    return subprocess.run(["git", *args], check=True, capture_output=True, text=True).stdout


def detect_kind():
    if os.path.isdir("app/src/main/java/com/nuvio/tv"):
        return "tv"
    if os.path.isdir("composeApp/src/desktopTest/kotlin/com/nuvio/app/arch"):
        return "desktop"
    if os.path.isdir("composeApp/src/androidHostTest/kotlin/com/nuvio/app/arch"):
        return "mobile"
    sys.exit("run from the root of NuvioTV, NuvioMobile or NuvioDesktop")


def in_scope(path, root):
    return path.startswith(root) and path.endswith(".kt") and not TEST_SOURCE_SET.match(path)


def tree(rev, root):
    return {p for p in git("ls-tree", "-r", "--name-only", rev, "--", root).splitlines() if in_scope(p, root)}


def counts(text, cats):
    code = LINE_COMMENT.sub("", BLOCK_COMMENT.sub("", text))
    return {c: len(re.findall(CATEGORIES[c], code)) for c in cats}


def show(rev, path):
    return git("show", f"{rev}:{path}")


def lanes_from_plan(plan_path, repo_tag):
    lanes = {}
    if not plan_path:
        return lanes
    for line in open(plan_path, encoding="utf-8"):
        m = re.match(r"\| (\w+) \| (\w+) \| `([^`]+)` \|", line)
        if m and m.group(2) == repo_tag:
            lanes[m.group(3)] = m.group(1)
    return lanes


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--upstream", required=True, help="the upstream commit merged into this repo")
    ap.add_argument("--ref", default="HEAD", help="the fork revision to measure (default HEAD)")
    ap.add_argument("--check", action="store_true", help="print fork counts; write nothing")
    ap.add_argument("--baseline", action="store_true", help="ALSO write DesignBaseline.kt (first time only)")
    ap.add_argument("--lanes", help="FORK-FIX-PLAN.md, to group baseline lines by lane")
    a = ap.parse_args()

    kind = detect_kind()
    root, res_dir, baseline_file, package, cats = KINDS[kind]
    upstream_sha = git("rev-parse", "--short=9", a.upstream).strip()
    ref_sha = git("rev-parse", "--short=9", a.ref).strip()

    fork_tree = tree(a.ref, root)
    up_tree = tree(a.upstream, root)
    fork_owned = sorted(fork_tree - up_tree)

    allowance = []  # (path, cat, n) for files present on both sides
    excess = []     # (path, cat, n, new?) fork occurrences beyond the allowance
    for path in sorted(fork_tree):
        now = counts(show(a.ref, path), cats)
        up = counts(show(a.upstream, path), cats) if path in up_tree else {c: 0 for c in cats}
        for c in cats:
            if up[c] > 0:
                allowance.append((path, c, up[c]))
            if now[c] > up[c]:
                excess.append((path, c, now[c] - up[c], path not in up_tree))

    if a.check:
        for path, c, n, new in excess:
            print(f"{path}\t{c}\t{n}\t{'new' if new else 'edit'}")
        tot = collections.Counter()
        for _, c, n, _ in excess:
            tot[c] += n
        print(f"# {kind}: {len(fork_owned)} fork-owned files; excess {dict(tot)}", file=sys.stderr)
        return

    os.makedirs(res_dir, exist_ok=True)
    header = (f"# Generated by scripts/design-ratchet/generate.py --upstream {upstream_sha} (fork {ref_sha}).\n"
              "# Do not edit by hand: re-run the script at every upstream sync.\n")
    with open(os.path.join(res_dir, "fork-owned-files.txt"), "w", encoding="utf-8") as f:
        f.write(header + f"# Files under {root} absent at upstream {upstream_sha}.\n")
        f.writelines(p + "\n" for p in fork_owned)
    with open(os.path.join(res_dir, "upstream-allowance.tsv"), "w", encoding="utf-8") as f:
        f.write(header + "# path<TAB>category<TAB>upstream's own count, for files present upstream.\n")
        f.writelines(f"{p}\t{c}\t{n}\n" for p, c, n in allowance)
    print(f"{kind}: wrote {len(fork_owned)} fork-owned files, {len(allowance)} allowance rows to {res_dir}")

    if a.baseline:
        tag = {"tv": "TV", "mobile": "KMP", "desktop": "DSK"}[kind]
        lanes = lanes_from_plan(a.lanes, tag)
        by_lane = collections.OrderedDict()
        for path, c, n, new in sorted(excess, key=lambda e: (lanes.get(e[0], "~unassigned"), e[0], e[1])):
            by_lane.setdefault(lanes.get(path, "unassigned"), []).append((path, c, n, new))
        out = [f"package {package}", "", "/**",
               " * Design-system ratchet baseline (DR-29, FORK-FIX-PLAN.md \"The ratchet\"): the fork's own uses of",
               " * raw Material components, frozen per file and category on " + ref_sha + " against upstream " + upstream_sha + ".",
               " * Key: \"<repo path>|<category>\"; value: the fork's occurrences beyond upstream's own count.",
               " *",
               " * It ONLY SHRINKS. [DesignArchitectureTest] fails when a count goes up AND when a file is below its",
               " * line here, so the lane that fixes a file lowers or deletes its line in the same commit.",
               " * Never add or raise a line to silence the rule: use upstream's component instead.",
               " */",
               "object DesignBaseline {",
               "    val counts: Map<String, Int> = mapOf("]
        for lane, rows in by_lane.items():
            out.append(f"        // {lane}")
            for path, c, n, new in rows:
                out.append(f"        \"{path}|{c}\" to {n},{'' if new else ' // edit inside an upstream file'}")
        out += ["    )", "}", ""]
        with open(baseline_file, "w", encoding="utf-8") as f:
            f.write("\n".join(out))
        print(f"wrote {baseline_file} ({len(excess)} lines)")


if __name__ == "__main__":
    main()
