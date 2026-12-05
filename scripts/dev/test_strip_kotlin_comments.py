"""Tests for strip-kotlin-comments.py. Run: python3 -m unittest discover -s scripts/dev -p 'test_*.py'"""
import importlib.util
import pathlib
import unittest

_spec = importlib.util.spec_from_file_location(
    "strip_kotlin_comments", pathlib.Path(__file__).with_name("strip-kotlin-comments.py")
)
skc = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(skc)
strip = skc.strip


class SameCode(unittest.TestCase):
    """Pairs a comment-only change must not tell apart."""

    def same(self, a: str, b: str) -> None:
        self.assertEqual(strip(a), strip(b))

    def test_line_comment_reworded(self):
        self.same("val a = 1 // old words\n", "val a = 1 // new\n")

    def test_kdoc_removed_with_its_lines(self):
        self.same("/**\n * Says what.\n */\nfun f() = 1\n", "fun f() = 1\n")

    def test_nested_block_comment(self):
        self.same("val a = /* x /* y */ z */ 1\n", "val a = 1\n")

    def test_url_in_a_string_is_not_a_comment(self):
        self.same('val u = "https://x.example/a" // c\n', 'val u = "https://x.example/a"\n')

    def test_nested_string_in_a_template_keeps_the_scan_in_step(self):
        src = 'val t = "${enc("""{"exp":$exp}""")}.sig" // %s\nval u = "https://x/?a=b"\n'
        self.same(src % "old", src % "new")

    def test_blank_lines_and_indent_do_not_count(self):
        self.same("fun f() {\n    a()\n\n\n    b()\n}\n", "fun f() {\n  a()\n  b()\n}\n")


class CodeChanged(unittest.TestCase):
    """Pairs that differ in code; each was a false pass of an earlier version."""

    def differ(self, a: str, b: str) -> None:
        self.assertNotEqual(strip(a), strip(b))

    def test_a_token(self):
        self.differ("val a = 1\n", "var a = 1\n")

    def test_whitespace_inside_a_string(self):
        self.differ('val pad = "    "\n', 'val pad = "  "\n')

    def test_whitespace_inside_a_raw_string(self):
        self.differ('val q = """\n    SELECT 1\n"""\n', 'val q = """\n   SELECT 1\n"""\n')

    def test_a_line_break_between_statements(self):
        self.differ('fun main() {\n    return\n    println("ran")\n}\n', 'fun main() {\n    return println("ran")\n}\n')

    def test_code_after_a_template_with_a_nested_string(self):
        src = 'val t = "${enc("""{"exp":$exp}""")}.sig"\nval u = "https://x/" + "?a=%s"\n'
        self.differ(src % "b", src % "c")

    def test_a_quote_char_literal(self):
        self.differ("val q = '\"'\nval a = 1\n", "val q = '\"'\nval a = 2\n")

    def test_a_comment_inside_a_template_counts_as_a_change(self):
        # The whole literal is compared verbatim: a false alarm here is safe, a false pass would not be.
        self.differ('val s = "${f( /* a */ 1)}"\n', 'val s = "${f( /* b */ 1)}"\n')

    def test_a_lambda_in_a_template(self):
        src = 'val s = "${xs.map { it + 1 }}" + "%s"\n'
        self.differ(src % "a", src % "b")


if __name__ == "__main__":
    unittest.main()
