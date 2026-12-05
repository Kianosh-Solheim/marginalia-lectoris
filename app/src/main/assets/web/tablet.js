/* Marginalia Lectoris — the notes view on the tablet itself.
 *
 * The tablet app shows the same notes view as the web view, in a WebView with a small bridge
 * (MLTablet, see NotesViewScreen.kt). This file turns it into a touch and pen place for an
 * e-ink screen:
 *  - portrait: the library (left) and the graph, outline and links (right) are drawers that
 *    swipe in from the edges or open from the header;
 *  - landscape: the library stays on the left; the right column is opened with a header button
 *    and remembered;
 *  - opening a book or a passage goes to the tablet's own reader;
 *  - export is one page in four steps, and the file is shared or saved to Documents;
 *  - Back closes what is open first, then goes back through the pages, then leaves.
 * In a browser nothing here runs.
 */

const TABLETAPP = typeof MLTablet !== 'undefined';
window.TABLETAPP = TABLETAPP;

if (TABLETAPP) (function tabletMode() {
  const body = document.body;
  body.classList.add('tabletapp', 'eink');
  localSet('ml.notesView', 'vault');
  // Always black on white, as on paper, whatever the system's dark mode says.
  localSet('ml.theme', 'light'); applyTheme();
  // Landscape or portrait, from the page's own size (it is made ahead of time, before it has a size).
  const land = { matches: false };
  let lastLand = null;
  // The page is laid out 800 wide in portrait and 1067 in landscape (as drawn in the mock-ups), and the app
  // scales that to the screen: the same proportions whatever the tablet's display size setting.
  const vp = document.querySelector('meta[name=viewport]');
  const setLand = () => {
    if (!innerWidth || !innerHeight) return;
    document.documentElement.style.setProperty('--tlvh', innerHeight + 'px');
    land.matches = innerWidth > innerHeight;
    const want = `width=${land.matches ? 1067 : 800}, user-scalable=no`;
    if (vp && vp.content !== want) vp.content = want;
    if (land.matches === lastLand) return;
    lastLand = land.matches;
    body.classList.toggle('tl-land', land.matches);
    body.classList.toggle('tl-rightpin', land.matches && localGet('ml.tabRight', '0') === '1');
    body.classList.remove('tl-left', 'tl-right', 'tl-lefthide');
  };
  setLand();
  window.addEventListener('resize', setLand);

  // Tell the app when the notes are drawn, so it can take away its "Opening…" cover.
  let told = false;
  const tell = () => { if (told) return; told = true; try { MLTablet.ready(); } catch (_) {} };
  const draw0 = drawVault;
  drawVault = function () { const r = draw0.apply(this, arguments); if (vault && vault.idx) tell(); return r; };
  setTimeout(tell, 8000);   // even if the notes did not load: the page shows what went wrong
  // Opened again: fresh notes (written in the reader meanwhile), at the page asked for.
  let loadedAt = Date.now();
  window.tabletResume = async function (hash) {
    setLand();
    body.classList.remove('tl-left', 'tl-right');
    if (Date.now() - loadedAt > 3000 && vault && vault.idx) { loadedAt = Date.now(); try { await loadVault(); } catch (e) { console.warn(e); } }
    if (!hash) { route(); return; }   // back from a note opened here: stay on this page
    stack.length = 0;
    if (location.hash === hash) route(); else location.hash = hash;
  };

  // ---- where pages go
  const stack = [];
  let popping = false;
  const orig = route;
  const notesHash = h => /^#\/notes(\/|$|\?)/.test(h || '');
  route = function () {
    const hash = location.hash || '#/notes';
    const m = hash.match(/^#\/(read|book)\/(\d+)(?:\?(.*))?/);
    if (m) {
      // A book or a passage opens in the tablet's reader, and the notes view stays where it was.
      const p = new URLSearchParams(m[3] || '');
      const back = stack.length ? stack[stack.length - 1] : '#/notes';
      history.replaceState(null, '', back);
      try { MLTablet.openDoc(+m[2], +(p.get('hl') || 0), +(p.get('page') || p.get('pos') || -1)); } catch (e) { console.warn(e); }
      return;
    }
    // A note on a passage opens the app's own note page, where the pen writes; "?web=1" keeps this page
    // (links, mentions and graph, opened from there).
    const nm = hash.match(/^#\/notes\/n\/(\d+)(\?(.*))?$/);
    if (nm && !/(^|&)web=1/.test(nm[3] || '') && typeof MLTablet.openNote === 'function') {
      history.replaceState(null, '', stack.length ? stack[stack.length - 1] : '#/notes');
      try { MLTablet.openNote(+nm[1]); } catch (e) { console.warn(e); }
      if (!vault || !vault.idx) return orig();
      return;
    }
    if (!notesHash(hash)) { history.replaceState(null, '', '#/notes'); }
    const now = location.hash;
    if (!popping && stack[stack.length - 1] !== now) stack.push(now);
    if (stack.length > 80) stack.splice(0, stack.length - 80);
    popping = false;
    if (!land.matches) body.classList.remove('tl-left', 'tl-right');
    return orig();
  };
  window.removeEventListener('hashchange', orig);
  window.addEventListener('hashchange', () => route());

  // ---- the header
  header = function tabletHeader() {
    const btn = (label, title, onclick, cls) => h('button', { class: 'tlbtn' + (cls ? ' ' + cls : ''), title, 'aria-label': title, onclick }, label);
    return h('header', { class: 'top tltop' },
      btn('☰', 'Library: books, people, concepts, tags', () => tabletDrawer('left')),
      h('div', { class: 'tltitle', onclick: () => { location.hash = '#/notes'; } }, 'Notes'),
      btn('Search', 'Search the notes', () => tabletDrawer('left', true), 'word'),
      btn('Graph', 'The graph of everything', () => { location.hash = '#/notes/graph'; }, 'word'),
      btn('Links', 'Graph, outline and links of this page', () => tabletDrawer('right'), 'word'),
      btn('×', 'Close the notes view', () => MLTablet.close()));
  };

  // ---- drawers
  const scrim = h('div', { class: 'tlscrim', onclick: () => body.classList.remove('tl-left', 'tl-right') });
  body.append(scrim);
  window.tabletDrawer = function (side, focusSearch) {
    if (land.matches) {
      if (side === 'left') {
        if (focusSearch) body.classList.remove('tl-lefthide'); else body.classList.toggle('tl-lefthide');
      } else {
        const on = !body.classList.contains('tl-rightpin');
        body.classList.toggle('tl-rightpin', on); localSet('ml.tabRight', on ? '1' : '0');
      }
    } else {
      const cls = side === 'left' ? 'tl-left' : 'tl-right', other = side === 'left' ? 'tl-right' : 'tl-left';
      body.classList.remove(other);
      if (focusSearch) body.classList.add(cls); else body.classList.toggle(cls);
    }
    if (focusSearch && vault && vault.searchEl) setTimeout(() => { vault.searchEl.focus(); vault.searchEl.select(); }, 30);
  };
  // A finger swiped in from an edge opens that drawer; swiped back, it closes. The pen never does.
  // Touch events, not pointer ones: once the web view takes a sideways move as a scroll it cancels the
  // pointer and the swipe's end is never seen. A sideways move that starts at an edge (or on an open
  // drawer) is kept from scrolling, so it always arrives.
  let sw = null;
  let lastKind = 'touch';
  document.addEventListener('pointerdown', e => { lastKind = e.pointerType; }, true);   // comes before touchstart
  const isPen = t => lastKind === 'pen' || (t && t.touchType === 'stylus');
  document.addEventListener('touchstart', e => {
    if (land.matches || e.touches.length !== 1 || isPen(e.touches[0])) { sw = null; return; }
    const t = e.touches[0], w = innerWidth, edge = 56;
    const from = t.clientX < edge ? 'left' : t.clientX > w - edge ? 'right' : null;
    const open = body.classList.contains('tl-left') || body.classList.contains('tl-right');
    if (!from && !open) { sw = null; return; }
    if (t.target && t.target.closest && t.target.closest('.inkcanvas, .kgraph, canvas')) { sw = null; return; }
    sw = { x: t.clientX, y: t.clientY, from, side: null };
  }, { capture: true, passive: true });
  document.addEventListener('touchmove', e => {
    if (!sw || e.touches.length !== 1) return;
    const t = e.touches[0], dx = t.clientX - sw.x, dy = t.clientY - sw.y;
    if (sw.side === null && Math.abs(dx) > 12) sw.side = Math.abs(dx) > Math.abs(dy) * 1.2 ? 'x' : 'y';
    if (sw.side === 'y') { sw = null; return; }
    if (sw.side === 'x' && e.cancelable) e.preventDefault();
  }, { capture: true, passive: false });
  const swEnd = e => {
    if (!sw) return;
    const t = e.changedTouches && e.changedTouches[0], s = sw; sw = null;
    if (!t || s.side !== 'x') return;
    const dx = t.clientX - s.x;
    if (Math.abs(dx) < 50) return;
    if (s.from === 'left' && dx > 0) { body.classList.remove('tl-right'); body.classList.add('tl-left'); }
    else if (s.from === 'right' && dx < 0) { body.classList.remove('tl-left'); body.classList.add('tl-right'); }
    else if (body.classList.contains('tl-left') && dx < 0) body.classList.remove('tl-left');
    else if (body.classList.contains('tl-right') && dx > 0) body.classList.remove('tl-right');
  };
  document.addEventListener('touchend', swEnd, true);
  document.addEventListener('touchcancel', swEnd, true);

  // ---- Back
  window.tabletBack = function () {
    const m = document.querySelector('#modal-root .scrim');
    if (m) { document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })); if (document.querySelector('#modal-root .scrim') === m) m.remove(); return; }
    if (body.classList.contains('tl-left') || body.classList.contains('tl-right')) { body.classList.remove('tl-left', 'tl-right'); return; }
    const panel = document.querySelector('.kgpanel .btn.quiet'); if (panel) { panel.click(); return; }
    if (stack.length > 1) { stack.pop(); popping = true; location.hash = stack[stack.length - 1]; return; }
    MLTablet.close();
  };

  // ---- files out: share or save, instead of a browser download
  const realClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (this.hasAttribute('download') && /^(blob|data):/.test(this.href)) { tabletSend(this.href, this.getAttribute('download') || 'export'); return; }
    return realClick.call(this);
  };
  // Exports and the reader start an export with "open the share sheet" unless the export page said otherwise.
  exportNotesDialog = scope => tabletExport({ scope });
  knowExportDialog = start => tabletExport({ start });
})();

/** Sends a finished file to the app: [mode] 'share' opens Android's share sheet, 'save' puts it in Documents/Marginalia. */
async function tabletSend(href, name) {
  let mode = window.tabletSendTo; window.tabletSendTo = null;
  try {
    const blob = await (await fetch(href)).blob();
    if (!mode) mode = await new Promise(res => modal((box, close) => {
      box.append(h('h2', null, 'Send “' + name + '” to…'),
        h('div', { class: 'tlsend' },
          h('button', { class: 'btn fill', onclick: () => { close(); res('share'); } }, 'Share…'),
          h('button', { class: 'btn', onclick: () => { close(); res('save'); } }, 'Save to Documents'),
          h('button', { class: 'btn quiet', onclick: () => { close(); res(null); } }, 'Cancel')));
    }, () => res(null)));
    if (!mode) return;
    toast('Sending the file…', 0);
    const id = MLTablet.fileBegin(name, blob.type || 'application/octet-stream');
    const CH = 384 * 1024;
    for (let at = 0; at < blob.size; at += CH) {
      const b64 = await new Promise((res, rej) => { const r = new FileReader(); r.onload = () => res(String(r.result).replace(/^data:[^,]*,/, '')); r.onerror = rej; r.readAsDataURL(blob.slice(at, at + CH)); });
      MLTablet.fileChunk(id, b64);
    }
    const msg = MLTablet.fileEnd(id, mode);
    toast(msg || (mode === 'save' ? 'Saved to Documents/Marginalia' : 'Ready to share'), 3000);
  } catch (e) { fail(e); }
}

// ------------------------------------------------------------------ export page

/**
 * Export as one page in four steps: 1 As (Obsidian / Website / PDF), 2 What goes in,
 * 3 In each note, 4 Send to. [scope] is a notes scope ({kind: 'all'|'b'|'c'|'n', …}) when it was
 * opened from notes; [start] is a list of items when it was opened from a person, concept or list.
 */
async function tabletExport({ scope, start }) {
  try {
    await ensureKnow();
    if (!notesCache) { const [lib, all] = await Promise.all([loadLibrary(), api('highlights')]); notesCache = { docs: Object.fromEntries(lib.map(d => [d.id, d])), list: all.highlights || [] }; }
  } catch (e) { fail(e); return; }
  const saved = (() => { try { return JSON.parse(localGet('ml.nxOpt', '{}')); } catch (_) { return {}; } })();
  const o = Object.assign({ format: 'html', quotes: true, text: true, tags: true, mentions: true, skipEmpty: false, covers: true, front: true, links: true, source: 'none' }, saved);
  let as = localGet('ml.tlExportAs', 'md');
  if (as === 'pdf' && !scope) as = 'md';
  let withLinks = localGet('ml.kxLinks', '1') === '1', withFiles = false, sendTo = localGet('ml.tlSendTo', 'share');
  // What a notes scope means as items, for the checklist.
  const scopeItems = () => {
    const list = notesCache.list.filter(n => !scope || scope.kind === 'all' || (scope.kind === 'n' ? n.id === scope.noteId : n.documentId === scope.bookId && (scope.kind === 'b' || chapterOf(n) === scope.chap)));
    const out = list.map(n => ({ t: 'hl', k: n.id }));
    if (!scope || scope.kind === 'all') return knowData.entries.map(e => ({ t: e.kind, k: e.name })).concat(Object.values(notesCache.docs).filter(d => d.highlights > 0).map(d => ({ t: 'doc', k: d.id }))).concat(out);
    if (scope.kind !== 'n') out.unshift({ t: 'doc', k: scope.bookId });
    return out;
  };
  const first = start || scopeItems();
  const off = new Set();
  modal((box, close) => {
    box.classList.add('tlexport'); if (box.parentNode) box.parentNode.classList.add('tlfull');
    const steps = h('div', { class: 'tlsteps' }), go = h('button', { class: 'btn fill tlgo' });
    const items = () => {
      const seen = new Map(); first.forEach(it => seen.set(kxKey(it), it));
      if (withLinks) first.forEach(it => kxChildren(it).forEach(c => { if (!seen.has(kxKey(c))) seen.set(kxKey(c), Object.assign({ child: true }, c)); }));
      return [...seen.values()];
    };
    const step = (n, title, ...kids) => h('section', { class: 'tlstep' }, h('div', { class: 'tlstepn' }, String(n)), h('div', { class: 'tlstepb' }, h('h3', null, title), kids));
    const choice = (on, title, sub, onclick, disabled) => h('button', { class: 'tlchoice' + (on ? ' on' : ''), disabled: !!disabled, onclick }, h('b', null, title), h('span', null, sub));
    const tick = (checked, label, onchange, hint) => h('label', { class: 'tltick' }, h('input', { type: 'checkbox', checked, onchange: e => onchange(e.target.checked) }), h('span', null, label, hint ? h('small', null, hint) : null));
    const draw = () => {
      clear(steps);
      const what = scope ? (scope.kind === 'n' ? 'This note' : scope.kind === 'c' ? `The chapter “${scope.chap || 'No chapter'}”` : scope.kind === 'b' ? `The book “${vaultBookTitle(scope.bookId)}”` : 'All your notes') : null;
      put(steps, step(1, 'As',
        h('div', { class: 'tlchoices' },
          choice(as === 'md', 'Obsidian (.zip)', 'Markdown with [[links]] and front matter. Unpack into a vault.', () => { as = 'md'; draw(); }),
          choice(as === 'html', 'Website (.html)', 'One file. Click from note to person to concept to book.', () => { as = 'html'; draw(); }),
          choice(as === 'pdf', 'PDF', scope ? 'Front page, contents, then the notes, set for paper.' : 'Open Export from a book, chapter or note for a PDF.', () => { as = 'pdf'; draw(); }, !scope))));
      if (as === 'pdf') {
        put(steps, step(2, 'What goes in', h('p', { class: 'tlwhat' }, what + '.')));
      } else {
        const all = items(), list = h('div', { class: 'tllist' });
        KX_TYPES.forEach(([t, title]) => {
          const group = all.filter(it => it.t === t); if (!group.length) return;
          const onCount = group.filter(it => !off.has(kxKey(it))).length;
          const allBox = h('input', { type: 'checkbox', checked: onCount === group.length, onchange: e => { group.forEach(it => e.target.checked ? off.delete(kxKey(it)) : off.add(kxKey(it))); draw(); } });
          if (onCount > 0 && onCount < group.length) allBox.indeterminate = true;
          put(list, h('details', { open: group.length <= 8 },
            h('summary', { class: 'tlgroup' }, h('label', { onclick: e => e.stopPropagation() }, allBox, h('b', null, title)), h('span', { class: 'muted' }, `${onCount} of ${group.length}`)),
            group.sort((a, b) => kxLabel(a).localeCompare(kxLabel(b))).map(it => h('label', { class: 'tltick row' },
              h('input', { type: 'checkbox', checked: !off.has(kxKey(it)), onchange: e => { if (e.target.checked) off.delete(kxKey(it)); else off.add(kxKey(it)); draw(); } }),
              h('span', null, kxLabel(it), it.child ? h('small', null, 'linked') : null)))));
        });
        put(steps, step(2, 'What goes in', what ? h('p', { class: 'tlwhat' }, what + ', and what it links to if you like.') : null,
          tick(withLinks, 'Include linked items', v => { withLinks = v; localSet('ml.kxLinks', v ? '1' : '0'); draw(); }, 'The people, concepts and books these link to, so the links still work'),
          list));
      }
      put(steps, step(3, 'In each note', as === 'pdf'
        ? h('div', { class: 'tlticks' },
          tick(o.quotes, 'Quotes', v => { o.quotes = v; }), tick(o.text, 'Your own text', v => { o.text = v; }), tick(o.tags, 'Tags', v => { o.tags = v; }),
          tick(o.covers, 'Covers', v => { o.covers = v; }), tick(o.mentions, 'Linked mentions', v => { o.mentions = v; }), tick(o.front, 'Front page', v => { o.front = v; }),
          tick(o.source !== 'none', 'Book files (PDF) beside it in a zip', v => { o.source = v ? 'zip' : 'none'; }))
        : h('div', { class: 'tlticks' },
          h('p', { class: 'muted' }, 'Quotes, your own text, tags, covers and linked mentions all go along.'),
          as === 'md' ? tick(withFiles, 'Book files (PDF / EPUB)', v => { withFiles = v; }, 'Can be large') : null)));
      put(steps, step(4, 'Send to', h('div', { class: 'tlchoices two' },
        choice(sendTo === 'share', 'Share…', 'Email, Drive, another app, or someone else’s vault.', () => { sendTo = 'share'; draw(); }),
        choice(sendTo === 'save', 'Save to Documents', 'Into Documents/Marginalia on this tablet.', () => { sendTo = 'save'; draw(); }))));
      const n = as === 'pdf' ? 1 : items().filter(it => !off.has(kxKey(it))).length;
      go.textContent = !n ? 'Nothing ticked' : as === 'pdf' ? 'Export PDF' : `Export ${n} item${n === 1 ? '' : 's'}`;
      go.disabled = !n;
    };
    go.addEventListener('click', async () => {
      localSet('ml.tlExportAs', as); localSet('ml.tlSendTo', sendTo);
      const chosen = as === 'pdf' ? null : items().filter(it => !off.has(kxKey(it)));
      close();
      window.tabletSendTo = sendTo;
      try {
        if (as === 'pdf') { localSet('ml.nxOpt', JSON.stringify(Object.assign({}, o, { format: 'pdf' }))); await runNotesExport(scope, Object.assign({}, o, { format: 'pdf' }), false); }
        else if (as === 'md') await kxMarkdown(chosen, withFiles);
        else await kxHtml(chosen);
      } catch (e) { window.tabletSendTo = null; fail(e); }
    });
    put(box, h('div', { class: 'tlexhead' }, h('button', { class: 'btn quiet', onclick: close }, 'Cancel'), h('h2', null, 'Export'), go), steps);
    draw();
  });
}

// ------------------------------------------------------------------ the first page

/** The notes view's first page on the tablet: the latest notes with their covers, and people and concepts. */
function tabletHome(mid, go) {
  const tab = localGet('ml.tlHome', 'all');
  const tabs = [['all', 'Everything'], ['books', 'Books'], ['people', 'People'], ['concepts', 'Concepts'], ['free', 'Freehand'], ['tags', 'Tags']];
  const pick = k => { localSet('ml.tlHome', k); drawVault(); };
  const K = knowData || { entries: [], passages: () => [] };
  const ents = kind => K.entries.filter(e => e.kind === kind);
  const entRow = e => h('a', { class: 'tlent', href: kHref(e), onclick: ev => { ev.preventDefault(); go(kHref(e)); } },
    e.kind === 'person' ? h('span', { class: 'tlface' }, kPhotoUrl(e) ? h('img', { src: kPhotoUrl(e), alt: '', loading: 'lazy' }) : e.name.split(/\s+/).map(w => w[0]).filter(Boolean).slice(0, 2).join('').toUpperCase()) : null,
    h('span', { class: 'tlentname' + (e.kind === 'note' ? ' free' : '') }, e.name),
    e.kind !== 'note' ? h('span', { class: 'muted' }, String(K.passages(e).length)) : null);
  const noteRow = n => h('a', { class: 'tlnote', href: `#/notes/n/${n.id}`, onclick: ev => { ev.preventDefault(); go(`#/notes/n/${n.id}`); } },
    noteThumb(notesCache.docs[n.documentId]),
    h('span', { class: 'tlnotebody' }, h('b', null, n.title || 'Untitled'),
      h('span', { class: 'muted' }, [n.documentTitle, n.printedPageLabel ? 'p. ' + n.printedPageLabel : ''].filter(Boolean).join(' · ')),
      n.userNotes ? h('span', { class: 'tlnotetext' }, String(n.userNotes).slice(0, 160)) : null),
    h('span', { class: 'nvdot', style: { background: n.colorHex || '#E4E4E7' } }));
  put(mid, h('div', { class: 'tltabs', role: 'tablist' }, tabs.map(([k, l]) => h('button', { class: tab === k ? 'on' : '', role: 'tab', 'aria-selected': String(tab === k), onclick: () => pick(k) }, l))));
  if (tab === 'all') {
    const latest = notesCache.list.slice().sort((a, b) => b.created - a.created).slice(0, 12);
    put(mid, h('div', { class: 'label tllabel' }, 'Latest notes'), latest.length ? latest.map(noteRow) : h('p', { class: 'muted' }, 'No notes yet. Highlight a passage in a book, or write a note of your own.'),
      h('div', { class: 'tlcols' },
        h('div', null, h('div', { class: 'label tllabel' }, 'People'), ents('person').slice(0, 8).map(entRow), h('a', { class: 'tlmore', href: '#/notes/people' }, 'All people ›')),
        h('div', null, h('div', { class: 'label tllabel' }, 'Concepts'), ents('concept').slice(0, 8).map(entRow), h('a', { class: 'tlmore', href: '#/notes/concepts' }, 'All concepts ›'))));
  } else if (tab === 'books') {
    const docs = Object.values(notesCache.docs).filter(d => d.highlights > 0).sort((a, b) => a.title.localeCompare(b.title));
    put(mid, h('div', { class: 'tlbooks' }, docs.map(d => h('a', { class: 'tlbook', href: `#/notes/b/${d.id}`, onclick: ev => { ev.preventDefault(); go(`#/notes/b/${d.id}`); } },
      noteThumb(d), h('b', null, d.title), h('span', { class: 'muted' }, `${d.highlights} note${d.highlights === 1 ? '' : 's'}`)))));
    if (!docs.length) put(mid, h('p', { class: 'muted' }, 'No books with notes yet.'));
  } else if (tab === 'tags') {
    const tags = new Map(); notesCache.list.forEach(n => splitTags(n.tags).forEach(t => tags.set(t, (tags.get(t) || 0) + 1)));
    put(mid, h('div', { class: 'tltags' }, [...tags.entries()].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).map(([t, c]) =>
      h('button', { class: 'tag', onclick: () => { vault.tag = t; vault.q = ''; tabletDrawer('left'); drawVault(); } }, '#' + t, h('span', { class: 'muted' }, ' ' + c)))));
    if (!tags.size) put(mid, h('p', { class: 'muted' }, 'No tags yet.'));
  } else {
    const kind = { people: 'person', concepts: 'concept', free: 'note' }[tab], list = ents(kind).sort((a, b) => a.name.localeCompare(b.name));
    put(mid, list.length ? list.map(entRow) : h('p', { class: 'muted' }, 'None yet.'));
  }
  put(mid, h('div', { class: 'tlfoot' },
    h('button', { class: 'btn fill', onclick: () => newEntryDialog('note') }, '+ New note'),
    h('button', { class: 'btn', onclick: () => newEntryDialog('concept') }, '+ Concept'),
    h('button', { class: 'btn', onclick: () => newEntryDialog('person') }, '+ Person'),
    h('span', { style: { flex: 1 } }),
    h('button', { class: 'btn', onclick: () => tabletExport({ scope: { kind: 'all' } }) }, 'Export…')));
}
