#!/usr/bin/env python3
"""Print a Kotlin file with its comments removed and whitespace collapsed to single spaces.

Used to check that a comment-only change leaves the code untouched: the stripped form of a
file must be identical before and after. Strings ("...", raw \"\"\"...\"\"\" with templates)
and char literals are kept as they are; // and nested /* */ comments are dropped.

Usage: strip-kotlin-comments.py FILE           print the stripped form
       strip-kotlin-comments.py --ref REV PATH  compare PATH against its version at REV (exit 1 if code changed)
"""
import subprocess
import sys


def strip(src: str) -> str:
    out = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        if src.startswith('"""', i):
            j = src.find('"""', i + 3)
            j = n if j < 0 else j + 3
            while j < n and src[j] == '"':  # a raw string may end in extra quotes
                j += 1
            out.append(src[i:j])
            i = j
        elif c == '"':
            j = i + 1
            depth = 0
            while j < n:
                if src[j] == "\\":
                    j += 2
                    continue
                if src.startswith("${", j):
                    depth += 1
                    j += 2
                    continue
                if depth and src[j] == "}":
                    depth -= 1
                elif not depth and src[j] == '"':
                    break
                j += 1
            out.append(src[i : j + 1])
            i = j + 1
        elif c == "'":
            j = i + 1
            while j < n and src[j] != "'":
                j += 2 if src[j] == "\\" else 1
            out.append(src[i : j + 1])
            i = j + 1
        elif src.startswith("//", i):
            j = src.find("\n", i)
            i = n if j < 0 else j
            out.append(" ")
        elif src.startswith("/*", i):
            depth, j = 1, i + 2
            while j < n and depth:
                if src.startswith("/*", j):
                    depth, j = depth + 1, j + 2
                elif src.startswith("*/", j):
                    depth, j = depth - 1, j + 2
                else:
                    j += 1
            out.append(" ")
            i = j
        else:
            out.append(c)
            i += 1
    return " ".join("".join(out).split())


def main() -> int:
    if len(sys.argv) == 4 and sys.argv[1] == "--ref":
        rev, path = sys.argv[2], sys.argv[3]
        old = subprocess.run(["git", "show", f"{rev}:{path}"], capture_output=True, text=True, check=True).stdout
        with open(path, encoding="utf-8") as f:
            new = f.read()
        if strip(old) != strip(new):
            print(f"CODE CHANGED: {path}")
            return 1
        return 0
    with open(sys.argv[1], encoding="utf-8") as f:
        print(strip(f.read()))
    return 0


if __name__ == "__main__":
    sys.exit(main())
