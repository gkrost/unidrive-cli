import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]


def read(rel):
    return (ROOT / rel).read_text(encoding='utf-8')


def row(text, prefix):
    return next(line for line in text.splitlines() if line.startswith(prefix))


class DocsClaimsTest(unittest.TestCase):
    def test_upload_session_url_is_documented_as_a_temporary_credential(self):
        line = row(read('docs/user/local-data.md'), '| `upload_sessions.json`')
        self.assertNotIn('No token', line)
        self.assertIn('temporary credential', line)
        self.assertIn('not the account', line)
        self.assertRegex(line, r'(?i)leave .*out of')

    def test_vault_unlock_order_has_no_vault_copy_step(self):
        for rel in ('README.md', 'SECURITY.md'):
            with self.subTest(rel=rel):
                text = read(rel)
                self.assertNotRegex(text, r"vault's own copy")

    def test_gc_logs_are_documented_apart_from_crash_logs_and_heap_dumps(self):
        line = row(read('docs/user/local-data.md'), '| Diagnostics')
        self.assertNotRegex(line, r'Only when a daemon crashes or runs out of memory: a JVM crash log, a heap dump')
        self.assertRegex(line, r'gc-<profile>\.log')
        self.assertRegex(line, r'hs_err_pid')
        self.assertRegex(line, r'heap-<profile>\.hprof')
        self.assertRegex(line, r'every daemon run')

    def test_site_names_xtra_as_in_development_and_keeps_the_readme_fact(self):
        text = read('site/index.html')
        self.assertIn('id="xtra"', text)
        start = text.index('id="xtra"')
        block = text[start:text.index('</section>', start)]
        self.assertRegex(block, r'(?i)preview')
        self.assertRegex(block, r'(?i)in development')
        self.assertRegex(block, r'(?i)names and the folder tree stay in clear')
        self.assertRegex(read('README.md'), r'names, sizes and the folder tree are not')


if __name__ == '__main__':
    unittest.main()
