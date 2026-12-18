#!/usr/bin/env python3
"""Print a Kotlin file with its comments removed, to check that a comment-only change leaves the code untouched.

The stripped form of a file must be identical before and after such a change. String and char literals (regular,
raw, with templates) stay verbatim, whitespace inside them included; // and nested /* */ comments are dropped; a
`${...}` template is scanned as code. Between code tokens a run of whitespace becomes one space, or one newline when
it holds a line break: a line break can end a Kotlin statement (`return` / `f()` on two lines is not `return f()`).

Usage: strip-kotlin-comments.py FILE                    print the stripped form
       strip-kotlin-comments.py --ref REV PATH [PATH...]  compare each PATH against its version at REV; prints
                                                          "ok" or "CODE CHANGED" per path, exits 1 if any changed
       strip-kotlin-comments.py --stats ROOT              print "<module> <comment lines>" per module under ROOT,
                                                          sorted by module (the input of the comment ratchet)

--stats counts the physical lines of main sources (ROOT/<module>/src/main/**/*.kt, a module being the path before
`/src/main/`) that carry comment text: every line a `//` or `/* */` comment touches, a trailing comment and the blank
or `*` lines inside a block comment included. A comment-looking text inside a string or char literal is no comment.
"""
import os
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


def segments(src: str):
    """Yields (kind, start, end) over [src]: kind is "literal", "comment" or "code" (one char per code segment)."""
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        if c == '"':
            j = string_end(src, i)
            yield "literal", i, j
        elif c == "'":
            j = char_end(src, i)
            yield "literal", i, j
        elif src.startswith("//", i):
            j = src.find("\n", i)
            j = n if j < 0 else j
            yield "comment", i, j
        elif src.startswith("/*", i):
            j = block_end(src, i)
            yield "comment", i, j
        else:
            j = i + 1
            yield "code", i, j
        i = j


def comment_lines(src: str) -> int:
    """The number of physical lines of [src] that a comment touches."""
    lines = set()
    for kind, i, j in segments(src):
        if kind == "comment":
            first = src.count("\n", 0, i)
            lines.update(range(first, first + src.count("\n", i, j) + 1))
    return len(lines)


def stats(root: str) -> dict:
    """Comment lines of the main sources under [root], summed per module."""
    result = {}
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d not in ("build", ".gradle")]
        here = dirpath.replace(os.sep, "/") + "/"
        if "/src/main/" not in here:
            continue
        module = os.path.relpath(here[: here.index("/src/main/")], root).replace(os.sep, "/")
        for name in filenames:
            if name.endswith(".kt"):
                with open(os.path.join(dirpath, name), encoding="utf-8") as f:
                    result[module] = result.get(module, 0) + comment_lines(f.read())
    return dict(sorted(result.items()))


def strip(src: str) -> str:
    parts = []  # (is_literal, text)
    for kind, i, j in segments(src):
        if kind == "literal":
            parts.append((True, src[i:j]))
        elif kind == "comment":
            parts.append((False, " "))
        else:
            parts.append((False, src[i:j]))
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
    if len(sys.argv) == 3 and sys.argv[1] == "--stats":
        for module, count in stats(sys.argv[2]).items():
            print(f"{module} {count}")
        return 0
    if len(sys.argv) != 2:
        print(__doc__.strip(), file=sys.stderr)
        return 2
    with open(sys.argv[1], encoding="utf-8") as f:
        sys.stdout.write(strip(f.read()) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
