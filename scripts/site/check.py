"""Static checks of the built (or source) site.

Links: internal links are relative to the page (the Pages preview serves the site under a project subpath), every target
and fragment exists. A link to the site's canonical origin (ORIGIN) must name a file of the site too.

Pages: tags balance, ids are unique, one h1 and no skipped heading level, no script, no inline style, no resource from
another origin, a meta Content-Security-Policy. Content pages (all but 404.html) also carry the build stamp inside the
footer's .foot-base and a canonical link equal to og:url that names the page itself.

Stylesheets: no @import and no url(), so the CSS loads nothing.
"""
import pathlib, re, sys
from html.parser import HTMLParser
from urllib.parse import urlsplit, unquote

ORIGIN = 'https://unidrive.krost.org'
NOT_CONTENT = {'404.html'}
VOID = {'area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input', 'link', 'meta', 'source', 'track', 'wbr'}
RESOURCE_SRC = {'img', 'script', 'iframe', 'source', 'audio', 'video', 'embed', 'track', 'input'}

root = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else 'site').resolve()
errors = []


def own(url):
    return url == ORIGIN or url.startswith(ORIGIN + '/')


class Page(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.ids = []; self.links = []; self.resources = []; self.headings = []; self.problems = []
        self.scripts = 0; self.inline_styles = 0; self.csp = False; self.canonical = None; self.og_url = None
        self.stamps = []; self.stack = []

    def handle_starttag(self, tag, attrs):
        a = {k: (v or '') for k, v in attrs}
        if 'id' in a: self.ids.append(a['id'])
        for key in ('href', 'src'):
            if key in a: self.links.append(a[key])
        if tag == 'script': self.scripts += 1
        if tag == 'style' or 'style' in a: self.inline_styles += 1
        rel = a.get('rel', '').lower().split()
        if tag == 'link' and 'href' in a:
            if 'canonical' in rel: self.canonical = a['href']
            else: self.resources.append(a['href'])
        if tag in RESOURCE_SRC and 'src' in a: self.resources.append(a['src'])
        if tag == 'object' and 'data' in a: self.resources.append(a['data'])
        if (tag == 'meta' and a.get('http-equiv', '').lower() == 'content-security-policy'
                and "default-src 'self'" in a.get('content', '')):
            self.csp = True
        if tag == 'meta' and a.get('property') == 'og:url': self.og_url = a.get('content')
        if re.fullmatch(r'h[1-6]', tag): self.headings.append(int(tag[1]))
        if tag == 'span' and 'data-build' in a:
            self.stamps.append(any('foot-base' in classes for _, classes in self.stack))
        if tag not in VOID:
            self.stack.append((tag, a.get('class', '').split()))

    def handle_endtag(self, tag):
        if tag in VOID: return
        if not self.stack:
            self.problems.append(f'stray </{tag}> at line {self.getpos()[0]}'); return
        opened, _ = self.stack.pop()
        if opened != tag:
            self.problems.append(f'<{opened}> closed by </{tag}> at line {self.getpos()[0]}')


def target_of(base_file, path):
    target = (base_file.parent / path).resolve() if path else base_file
    if target.is_dir(): target = target / 'index.html'
    return target


pages = {}
for f in root.rglob('*.html'):
    p = Page(); p.feed(f.read_text(encoding='utf-8')); p.close(); pages[f] = p
for required in ('index.html', '404.html', 'install/index.html', 'install/unidrive-releases.gpg', '.well-known/security.txt', '.nojekyll'):
    if not (root / required).is_file(): errors.append('Missing: ' + required)

for file, page in pages.items():
    rel = file.relative_to(root).as_posix()
    for link in page.links:
        url = urlsplit(link)
        if own(link):
            # A canonical absolute URL of this site: check it the way the custom domain would serve it.
            target = target_of(root / 'index.html', unquote(url.path).lstrip('/'))
            if not target.is_relative_to(root): errors.append(f'{file}: outside site: {link}'); continue
            if not target.is_file(): errors.append(f'{file}: missing: {link}'); continue
            if url.fragment and target in pages and unquote(url.fragment) not in pages[target].ids:
                errors.append(f'{file}: missing fragment: {link}')
            continue
        if url.scheme or url.netloc or link.startswith('//'): continue
        path = unquote(url.path)
        if path.startswith('/'):
            # The Pages deploy serves the site under a project subpath, where a
            # root-absolute link resolves outside the site. Link relatively.
            errors.append(f'{file}: root-absolute internal link (use a path relative to the page): {link}')
            continue
        target = target_of(file, path)
        if not target.is_relative_to(root): errors.append(f'{file}: outside site: {link}'); continue
        if not target.is_file(): errors.append(f'{file}: missing: {link}'); continue
        if url.fragment and target in pages and unquote(url.fragment) not in pages[target].ids:
            errors.append(f'{file}: missing fragment: {link}')

    for problem in page.problems: errors.append(f'{file}: tag balance: {problem}')
    for tag, _ in page.stack: errors.append(f'{file}: tag balance: <{tag}> never closed')
    duplicates = sorted({i for i in page.ids if page.ids.count(i) > 1})
    if duplicates: errors.append(f'{file}: duplicate id: {", ".join(duplicates)}')
    if page.headings.count(1) != 1: errors.append(f'{file}: {page.headings.count(1)} h1 elements (want exactly one)')
    previous = 0
    for level in page.headings:
        if level > previous + 1: errors.append(f'{file}: heading skips a level: h{previous} to h{level}')
        previous = level
    if page.scripts: errors.append(f'{file}: script element (the site runs no scripts)')
    if page.inline_styles: errors.append(f'{file}: inline style (the CSP blocks it; use style.css)')
    for resource in page.resources:
        url = urlsplit(resource)
        if (url.scheme or url.netloc or resource.startswith('//')) and not own(resource):
            errors.append(f'{file}: external resource: {resource}')
    if not page.csp: errors.append(f"{file}: no meta Content-Security-Policy with default-src 'self'")

    if rel not in NOT_CONTENT:
        if not page.stamps: errors.append(f'{file}: no build stamp (<span data-build>) in .foot-base')
        elif not all(page.stamps): errors.append(f'{file}: build stamp outside .foot-base')
        if not page.canonical:
            errors.append(f'{file}: no canonical link')
        else:
            if page.canonical != page.og_url:
                errors.append(f'{file}: canonical {page.canonical} differs from og:url {page.og_url}')
            names = target_of(root / 'index.html', unquote(urlsplit(page.canonical).path).lstrip('/'))
            if not own(page.canonical) or names != file:
                errors.append(f'{file}: canonical {page.canonical} does not name this page')

for css in root.rglob('*.css'):
    text = css.read_text(encoding='utf-8')
    if re.search(r'@import', text, re.I): errors.append(f'{css}: @import (the stylesheet loads nothing)')
    if re.search(r'url\(', text, re.I): errors.append(f'{css}: url() (the stylesheet loads nothing)')

if errors:
    print('\n'.join(errors)); sys.exit(1)
print(f'Checked {len(pages)} pages and required files')
