#!/usr/bin/env python3
"""Print a Kotlin file with its comments removed, to check that a comment-only change leaves the code untouched.

The stripped form of a file must be identical before and after such a change. String and char literals (regular,
raw, with templates) stay verbatim, whitespace inside them included; // and nested /* */ comments are dropped; a
`${...}` template is scanned as code. Between code tokens a run of whitespace becomes one space, or one newline when
it holds a line break: a line break can end a Kotlin statement (`return` / `f()` on two lines is not `return f()`).

Usage: strip-kotlin-comments.py FILE                    print the stripped form
       strip-kotlin-comments.py --ref REV PATH [PATH...]  compare each PATH against its version at REV; prints
                                                          "ok" or "CODE CHANGED" per path, exits 1 if any changed
"""
import subprocess
import sys


def block_end(src: str, i: int) -> int:
    n, depth = len(src), 1
    j = i + 2
    while j < n and depth:
        if src.startswith("/*", j):
            depth, j = depth + 1, j + 2
        elif src.startswith("*/", j):
            depth, j = depth - 1, j + 2
        else:
            j += 1
    return j


def char_end(src: str, i: int) -> int:
    n, j = len(src), i + 1
    while j < n and src[j] != "'":
        j += 2 if src[j] == "\\" else 1
    return j + 1


def template_end(src: str, j: int) -> int:
    n, depth = len(src), 1
    while j < n and depth:
        if src[j] == '"':
            j = string_end(src, j)
        elif src[j] == "'":
            j = char_end(src, j)
        elif src.startswith("//", j):
            j = src.find("\n", j)
            j = n if j < 0 else j
        elif src.startswith("/*", j):
            j = block_end(src, j)
        else:
            depth += (src[j] == "{") - (src[j] == "}")
            j += 1
    return j


def string_end(src: str, i: int) -> int:
    n = len(src)
    raw = src.startswith('"""', i)
    j = i + 3 if raw else i + 1
    while j < n:
        if raw and src.startswith('"""', j):
            j += 3
            while j < n and src[j] == '"':  # a raw string may end in extra quotes
                j += 1
            return j
        if not raw and src[j] == "\\":
            j += 2
        elif not raw and src[j] == '"':
            return j + 1
        elif src.startswith("${", j):
            j = template_end(src, j + 2)
        else:
            j += 1
    return n


def strip(src: str) -> str:
    parts, i, n = [], 0, len(src)  # (is_literal, text)
    while i < n:
        c = src[i]
        if c == '"':
            j = string_end(src, i)
            parts.append((True, src[i:j]))
        elif c == "'":
            j = char_end(src, i)
            parts.append((True, src[i:j]))
        elif src.startswith("//", i):
            j = src.find("\n", i)
            j = n if j < 0 else j
            parts.append((False, " "))
        elif src.startswith("/*", i):
            j = block_end(src, i)
            parts.append((False, " "))
        else:
            j = i + 1
            parts.append((False, c))
        i = j
    out, code = [], []

    def flush():
        tokens, gap = [], None
        for ch in "".join(code):
            if ch.isspace():
                gap = "\n" if ch == "\n" or gap == "\n" else " "
            else:
                if gap is not None:
                    tokens.append(gap)
                    gap = None
                tokens.append(ch)
        if gap is not None:
            tokens.append(gap)
        out.append("".join(tokens))
        code.clear()

    for is_literal, text in parts:
        if is_literal:
            flush()
            out.append(text)
        else:
            code.append(text)
    flush()
    return "".join(out).strip()


def show(rev: str, path: str) -> str:
    return subprocess.run(["git", "show", f"{rev}:{path}"], capture_output=True, check=True).stdout.decode("utf-8")


def main() -> int:
    if len(sys.argv) >= 4 and sys.argv[1] == "--ref":
        rev, changed = sys.argv[2], 0
        for path in sys.argv[3:]:
            with open(path, encoding="utf-8") as f:
                same = strip(show(rev, path)) == strip(f.read())
            print(f"{'ok' if same else 'CODE CHANGED'}: {path}")
            changed += not same
        return 1 if changed else 0
    if len(sys.argv) != 2:
        print(__doc__.strip(), file=sys.stderr)
        return 2
    with open(sys.argv[1], encoding="utf-8") as f:
        sys.stdout.write(strip(f.read()) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
