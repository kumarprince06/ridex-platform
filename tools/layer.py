#!/usr/bin/env python3
"""
Splits one RideX feature package into controller/service/repository/entity/enums/... packages.

Usage (run from ridex-backend/):
    python3 ../tools/layer.py places --dry-run   # show the plan, change nothing
    python3 ../tools/layer.py places             # do it

What it does, for com.ridex.<feature>:
  1. Sorts every class in the feature root and in domain/ into a sub-package by what it is.
     Classes already inside a sub-package (dto/, razorpay/, google/ ...) stay where they are,
     but a wrong `package` line in a folder this script owns is repaired.
  2. Moves each file with `git mv` and rewrites its `package` line.
  3. Rewrites every reference to the old fully-qualified name in src/main and src/test.
  4. Adds the imports that same-package access used to make unnecessary.
  5. Splits wildcard imports such as `import com.ridex.x.domain.*;`.
It prints package-private members it sees, because those break once classes are in
different packages: make them public, then compile.

Always finish with:  ./mvnw -q clean test-compile  and the feature's tests.
"""
import re
import subprocess
import sys
from pathlib import Path

BASE = "com.ridex"
MAIN = Path("src/main/java")
TEST = Path("src/test/java")
OWNED = {"controller", "service", "repository", "entity", "enums", "scheduler", "config", "model", "domain"}

PKG_RE = re.compile(r"^package\s+([\w.]+)\s*;", re.M)
IMPORT_RE = re.compile(r"^import\s+(static\s+)?([\w.]+)(\.\*)?\s*;", re.M)


def classify(path: Path, text: str, in_domain: bool) -> str:
    name = path.stem
    if re.search(r"@(RestController|Controller)\b", text):
        return "controller"
    if re.search(r"@Scheduled\b", text) and not re.search(r"@Service\b", text):
        return "scheduler"
    if re.search(r"@(Entity|Embeddable|MappedSuperclass)\b", text):
        return "entity"
    if re.search(r"^(public\s+)?enum\s+" + name + r"\b", text, re.M):
        return "enums"
    if name.endswith("Repository") or name.endswith("Queries") or \
            re.search(r"interface\s+\w+\s+extends\s+\w*(Jpa|Crud|PagingAndSorting)?Repository<", text):
        return "repository"
    if re.search(r"@(ConfigurationProperties|Configuration)\b", text):
        return "config"
    if in_domain and re.search(r"^public\s+record\s+" + name + r"\b", text, re.M):
        return "model"
    return "service"


def java_files():
    for root in (MAIN, TEST):
        yield from root.rglob("*.java")


def pkg_of(text: str) -> str:
    m = PKG_RE.search(text)
    return m.group(1) if m else ""


def add_import(text: str, fqn: str) -> str:
    line = f"import {fqn};\n"
    imports = list(re.finditer(r"^import\s+[^;]+;\n", text, re.M))
    if imports:
        at = imports[-1].end()
        return text[:at] + line + text[at:]
    m = PKG_RE.search(text)
    at = m.end() + 1
    return text[:at] + "\n" + line + text[at:]


def main():
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    feature = sys.argv[1]
    dry = "--dry-run" in sys.argv
    if not MAIN.exists():
        sys.exit("Run this from the ridex-backend folder.")
    froot = MAIN / "com/ridex" / feature
    if not froot.is_dir():
        sys.exit(f"No feature folder {froot}")
    fpkg = f"{BASE}.{feature}"

    # 1. Plan: (path, class name, old package as declared, new sub-package)
    plan = []
    for p in sorted(froot.rglob("*.java")):
        rel = p.relative_to(froot).parts
        text = p.read_text()
        declared = pkg_of(text)
        if len(rel) == 1:
            sub = classify(p, text, in_domain=False)
        elif len(rel) == 2 and rel[0] == "domain":
            sub = classify(p, text, in_domain=True)
        elif len(rel) == 2 and rel[0] in OWNED:
            sub = rel[0]                       # already moved; maybe only the package line is wrong
        else:
            continue                           # dto/, razorpay/, google/ ... stay as they are
        new_pkg = f"{fpkg}.{sub}"
        if declared == new_pkg and p.parent == froot / sub:
            continue
        plan.append((p, p.stem, declared, sub))

    if not plan:
        print(f"{feature}: nothing to move, already layered.")
        return

    print(f"Plan for {feature}:")
    for p, name, old, sub in plan:
        print(f"  {name:<34} {old:<32} -> {fpkg}.{sub}")

    # Package-private members in the moved classes break once they sit in different packages.
    warn = []
    LIFECYCLE = re.compile(r"@(PrePersist|PreUpdate|PostLoad|PostConstruct|PreDestroy|Scheduled|EventListener|Bean|Transactional.*)")
    for p, name, _, _ in plan:
        lines = p.read_text().splitlines()
        if re.search(r"^(public\s+)?(sealed\s+)?interface\b", "\n".join(lines), re.M):
            continue
        for i, line in enumerate(lines, 1):
            s = line.strip()
            if re.match(r"^(final\s+|abstract\s+)?(class|record|enum)\s+\w+", line):
                warn.append(f"{p}:{i}: class is package-private: {s[:70]}")
                continue
            m = re.match(r"^    (static\s+)?(final\s+)?([\w<>\[\], ?]+?)\s+(\w+)\s*\(.*\)\s*(throws [\w., ]+)?\{\s*$", line)
            if not m or re.search(r"\b(public|private|protected|return|new|else|if|for|while|switch|catch|try)\b|[=;\"]|->", s):
                continue
            prev = next((l.strip() for l in reversed(lines[:i - 1]) if l.strip()), "")
            if LIFECYCLE.match(prev) and not prev.startswith("@Transactional"):
                continue
            warn.append(f"{p}:{i}: method is package-private: {s[:70]}")
    if warn:
        print("\nPackage-private, check these after the move (make public if another package uses them):")
        for w in warn:
            print("  " + w)

    if dry:
        print("\nDry run: nothing changed.")
        return

    # Remember every file's package before anything moves: same-package access is what needs imports.
    old_pkg_of_file = {f.resolve(): pkg_of(f.read_text()) for f in java_files()}

    moved = {}          # simple name -> (old fqn, new fqn, old pkg, new pkg)
    new_paths = {}
    for p, name, old, sub in plan:
        dest_dir = froot / sub
        dest = dest_dir / p.name
        new_pkg = f"{fpkg}.{sub}"
        if p != dest:
            dest_dir.mkdir(exist_ok=True)
            subprocess.run(["git", "mv", str(p), str(dest)], check=True)
        text = dest.read_text()
        text = PKG_RE.sub(f"package {new_pkg};", text, count=1)
        dest.write_text(text)
        old_pkg_of_file[dest.resolve()] = old_pkg_of_file.pop(p.resolve(), old)
        moved[name] = (f"{old}.{name}", f"{new_pkg}.{name}", old, new_pkg)
        new_paths[dest.resolve()] = True

    old_pkgs = {v[2] for v in moved.values()}
    # wildcard split: old package -> new packages that received its classes
    wildcard_targets = {}
    for _, (_, _, old, new) in moved.items():
        wildcard_targets.setdefault(old, set()).add(new)

    changed = 0
    for f in java_files():
        text = f.read_text()
        orig = text
        fpk = pkg_of(text)
        was = old_pkg_of_file.get(f.resolve(), fpk)

        # 3. fully-qualified references (imports and inline uses)
        for name, (ofqn, nfqn, _, _) in moved.items():
            if ofqn != nfqn:
                text = re.sub(r"(?<![\w.])" + re.escape(ofqn) + r"(?![\w])", nfqn, text)

        # 5. wildcard imports of a package that was split
        for old, news in wildcard_targets.items():
            pat = re.compile(r"^import\s+" + re.escape(old) + r"\.\*;\n", re.M)
            if pat.search(text):
                still_there = any(pkg_of(x.read_text()) == old for x in (MAIN / old.replace(".", "/")).glob("*.java")) \
                    if (MAIN / old.replace(".", "/")).is_dir() else False
                repl = "".join(f"import {n}.*;\n" for n in sorted(news) if n != fpk)
                if still_there:
                    repl = f"import {old}.*;\n" + repl
                text = pat.sub(repl, text, count=1)

        # 4. imports that same-package access used to cover
        body = re.sub(r"^(package|import)\s[^;]+;", "", text, flags=re.M)
        body = re.sub(r"//.*|/\*.*?\*/", "", body, flags=re.S)
        imported_simple = {m.group(2).rsplit(".", 1)[-1] for m in IMPORT_RE.finditer(text) if not m.group(3)}
        wildcard_pkgs = {m.group(2) for m in IMPORT_RE.finditer(text) if m.group(3)}
        for name, (_, nfqn, old, new) in moved.items():
            if new == fpk or f.stem == name:
                continue
            if was != old and fpk != old:
                continue                       # never had same-package access; step 3 fixed its imports
            if name in imported_simple or new in wildcard_pkgs:
                continue
            if re.search(r"(?<![\w.])" + name + r"\b", body):
                text = add_import(text, nfqn)
                imported_simple.add(name)

        if text != orig:
            f.write_text(text)
            changed += 1

    # A moved class may still use classes that stayed behind in its old package.
    for dest in new_paths:
        dest = Path(dest)
        text = dest.read_text()
        was = old_pkg_of_file.get(dest.resolve())
        old_dir = MAIN / was.replace(".", "/")
        if not old_dir.is_dir():
            continue
        body = re.sub(r"^(package|import)\s[^;]+;", "", text, flags=re.M)
        body = re.sub(r"//.*|/\*.*?\*/", "", body, flags=re.S)
        have = {m.group(2).rsplit(".", 1)[-1] for m in IMPORT_RE.finditer(text) if not m.group(3)}
        for sib in old_dir.glob("*.java"):
            if pkg_of(sib.read_text()) != was or sib.stem in have or sib.stem == dest.stem:
                continue
            if re.search(r"(?<![\w.])" + sib.stem + r"\b", body):
                text = add_import(text, f"{was}.{sib.stem}")
                have.add(sib.stem)
        dest.write_text(text)

    # Tidy empty folders (domain/ after it is split).
    for d in sorted(froot.rglob("*"), reverse=True):
        if d.is_dir() and not any(d.iterdir()):
            d.rmdir()

    print(f"\nMoved {len(plan)} classes, updated {changed} files.")
    print("Now run:  ./mvnw -q clean test-compile   then the feature's tests, then review `git diff`.")


if __name__ == "__main__":
    main()
