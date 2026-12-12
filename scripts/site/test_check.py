import contextlib
import io
import pathlib
import runpy
import sys
import tempfile
import unittest
from unittest.mock import patch


CHECK = pathlib.Path(__file__).with_name('check.py')
ORIGIN = 'https://unidrive.krost.org'
CSP = '<meta http-equiv="Content-Security-Policy" content="default-src \'self\'; object-src \'none\'">'


def page(url_path, body='<h1>Title</h1>', head='', foot=None):
    """A page that passes every check; url_path is its path on the canonical origin ('/', '/install/')."""
    canonical = f'<meta property="og:url" content="{ORIGIN}{url_path}"><link rel="canonical" href="{ORIGIN}{url_path}">'
    if foot is None:
        foot = '<footer><div class="foot-base"><span data-build>development</span></div></footer>'
    return f'<!doctype html><html lang="en"><head>{CSP}{canonical}{head}</head><body><main>{body}</main>{foot}</body></html>'


NOT_FOUND = f'<!doctype html><html lang="en"><head>{CSP}</head><body><h1>Not found</h1></body></html>'

REQUIRED = (
    ('index.html', page('/')),
    ('404.html', NOT_FOUND),
    ('install/index.html', page('/install/')),
    ('install/unidrive-releases.gpg', ''),
    ('.well-known/security.txt', ''),
    ('.nojekyll', ''),
)


class CheckTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = pathlib.Path(self.directory.name)
        (self.root / 'style.css').write_text('body{}', encoding='utf-8')
        for name, body in REQUIRED:
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(body, encoding='utf-8')
        self.enterContext(contextlib.chdir(self.root))

    def write(self, name, body):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(body, encoding='utf-8')

    def run_check(self, target='.'):
        stdout = io.StringIO()
        with contextlib.redirect_stdout(stdout):
            with patch.object(sys, 'argv', [str(CHECK), target]):
                with self.assertRaises(SystemExit) as caught:
                    runpy.run_path(str(CHECK), run_name='__main__')
        return caught.exception.code, stdout.getvalue()

    def run_check_ok(self, target='.'):
        stdout = io.StringIO()
        with contextlib.redirect_stdout(stdout):
            with patch.object(sys, 'argv', [str(CHECK), target]):
                runpy.run_path(str(CHECK), run_name='__main__')
        return stdout.getvalue()

    def assert_fails(self, needle):
        code, output = self.run_check()
        self.assertEqual(1, code, output)
        self.assertIn(needle, output)

    def test_the_baseline_passes(self):
        self.assertIn('Checked 3 pages', self.run_check_ok())

    def test_root_absolute_internal_link_fails(self):
        # The Pages deploy serves the site under a project subpath, where /style.css
        # resolves outside it; a link must be relative to the page that carries it.
        self.write('index.html', page('/', head='<link rel="stylesheet" href="/style.css">'))
        code, output = self.run_check()
        self.assertEqual(1, code)
        self.assertIn('root-absolute', output)
        self.assertIn('/style.css', output)

    def test_relative_links_to_existing_files_pass(self):
        self.write('index.html', page('/', head='<link rel="stylesheet" href="style.css">', body='<h1>H</h1><a href="install/index.html">Install</a>'))
        self.write('install/index.html', page('/install/', body='<h1>I</h1><a href="../style.css">s</a>'))
        output = self.run_check_ok()
        self.assertIn('Checked', output)

    def test_missing_relative_link_fails(self):
        self.write('index.html', page('/', body='<h1>H</h1><a href="gone.html">g</a>'))
        self.assert_fails('missing')

    def test_missing_fragment_fails(self):
        self.write('index.html', page('/', body='<h1 id="top">H</h1><a href="install/#nowhere">g</a>'))
        self.assert_fails('missing fragment')

    def test_own_origin_links_must_name_site_files(self):
        # 404.html uses canonical absolute URLs; they are checked like relative links.
        self.write('404.html', NOT_FOUND.replace('<h1>', f'<a href="{ORIGIN}/install/">i</a><h1>'))
        self.run_check_ok()
        self.write('404.html', NOT_FOUND.replace('<h1>', f'<a href="{ORIGIN}/gone/">g</a><h1>'))
        self.assert_fails(f'missing: {ORIGIN}/gone/')

    def test_own_origin_stylesheet_is_not_external(self):
        self.write('404.html', NOT_FOUND.replace('</head>', f'<link rel="stylesheet" href="{ORIGIN}/style.css"></head>'))
        self.run_check_ok()

    def test_unbalanced_tags_fail(self):
        self.write('index.html', page('/', body='<h1>H</h1><div><p>text</div>'))
        self.assert_fails('tag balance')

    def test_duplicate_id_fails(self):
        self.write('index.html', page('/', body='<h1 id="a">H</h1><p id="a">x</p>'))
        self.assert_fails('duplicate id: a')

    def test_two_h1_fail(self):
        self.write('index.html', page('/', body='<h1>A</h1><h1>B</h1>'))
        self.assert_fails('2 h1 elements')

    def test_no_h1_fails(self):
        self.write('index.html', page('/', body='<h2>A</h2>'))
        self.assert_fails('0 h1 elements')

    def test_skipped_heading_level_fails(self):
        self.write('index.html', page('/', body='<h1>A</h1><h3>B</h3>'))
        self.assert_fails('heading skips a level: h1 to h3')

    def test_heading_may_step_back_up(self):
        self.write('index.html', page('/', body='<h1>A</h1><h2>B</h2><h3>C</h3><h2>D</h2>'))
        self.run_check_ok()

    def test_script_fails(self):
        self.write('index.html', page('/', head='<script>1</script>'))
        self.assert_fails('script element')

    def test_inline_style_attribute_fails(self):
        self.write('index.html', page('/', body='<h1 style="color:red">A</h1>'))
        self.assert_fails('inline style')

    def test_style_element_fails(self):
        self.write('index.html', page('/', head='<style>p{}</style>'))
        self.assert_fails('inline style')

    def test_external_stylesheet_fails(self):
        self.write('index.html', page('/', head='<link rel="stylesheet" href="https://fonts.example.com/a.css">'))
        self.assert_fails('external resource: https://fonts.example.com/a.css')

    def test_external_image_fails(self):
        self.write('index.html', page('/', body='<h1>A</h1><img alt="" src="//cdn.example.com/x.png">'))
        self.assert_fails('external resource')

    def test_external_link_is_not_a_resource(self):
        self.write('index.html', page('/', body='<h1>A</h1><a href="https://github.com/">GitHub</a>'))
        self.run_check_ok()

    def test_missing_csp_fails(self):
        self.write('install/index.html', page('/install/').replace(CSP, ''))
        self.assert_fails('no meta Content-Security-Policy')

    def test_css_import_fails(self):
        self.write('style.css', '@import "x.css";')
        self.assert_fails('@import')

    def test_css_url_fails(self):
        self.write('style.css', 'body{background:url(x.png)}')
        self.assert_fails('url()')

    def test_content_page_without_build_stamp_fails(self):
        self.write('install/index.html', page('/install/', foot='<footer><div class="foot-base"></div></footer>'))
        self.assert_fails('no build stamp')

    def test_build_stamp_outside_foot_base_fails(self):
        self.write('install/index.html', page('/install/', body='<h1>I</h1><p><span data-build>development</span></p>'))
        self.assert_fails('build stamp outside .foot-base')

    def test_404_needs_no_stamp_or_canonical(self):
        self.run_check_ok()

    def test_missing_canonical_fails(self):
        self.write('install/index.html', page('/install/').replace(f'<link rel="canonical" href="{ORIGIN}/install/">', ''))
        self.assert_fails('no canonical link')

    def test_canonical_must_equal_og_url(self):
        self.write('install/index.html', page('/install/').replace(f'content="{ORIGIN}/install/"', f'content="{ORIGIN}/"'))
        self.assert_fails('differs from og:url')

    def test_canonical_must_name_the_page(self):
        self.write('install/index.html', page('/'))
        self.assert_fails('does not name this page')


if __name__ == '__main__':
    unittest.main()
