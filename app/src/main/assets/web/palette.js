/* Marginalia Lectoris — the command palette (Ctrl+K) and the list of keyboard shortcuts (?).
 *
 * One box to get anywhere: type a few letters of a book, an article, a note or a writing document
 * to open it, or of an action ("dark", "tabs", "settings", "new document") to do it.
 */

let paletteData = null;   // { books, notes, docs } fetched when the palette first opens
async function paletteLoad(force) {
  if (paletteData && !force) return paletteData;
  const [books, notes, docs] = await Promise.all([
    loadLibrary().catch(() => []),
    (notesCache && notesCache.list ? Promise.resolve({ highlights: notesCache.list }) : api('highlights')).catch(() => ({ highlights: [] })),
    api('writing').catch(() => [])]);
  paletteData = { books: books || [], notes: notes.highlights || [], docs: Array.isArray(docs) ? docs : [] };
  return paletteData;
}
/** What can be done from anywhere. [words] are extra words that find it. */
function paletteActions() {
  const go = hash => () => { location.hash = hash; };
  const theme = t => () => { try { localStorage.setItem('ml.theme', t); } catch (_) {} applyTheme(); if (typeof route === 'function' && !workspace && document.querySelector('header.top')) route(); };
  const list = [
    ['Library', 'Go to', go('#/'), 'home all books articles'], ['Books', 'Go to', go('#/books'), ''], ['Articles', 'Go to', go('#/articles'), ''],
    ['Take notes here (from the tablet)', 'Switch', () => relaySet(!relay.on), 'relay companion tablet highlight note dialog computer'],
    ['Tablet screen', 'Go to', go('#/screen'), 'remote control mirror see tablet display'],
    ['LaTeX: compile a test document', 'LaTeX', () => latexTest(), 'tex pdf compiler biblatex test'],
    ['Search in the texts', 'Search', () => { if (window.paletteTextMode) window.paletteTextMode('texts'); }, 'find full text words inside books articles pdf ctrl+f', true],
    ['Notes', 'Go to', go('#/notes'), 'vault highlights'], ['Writing', 'Go to', go('#/writing'), 'documents editor'], ['Courses', 'Go to', go('#/courses'), 'programme semester course outline syllabus readings teachers'], ['Calendar', 'Go to', go('#/calendar'), 'google calendar week month events timetable schedule'], ['Lexicon', 'Go to', go('#/lexicon'), 'words vocabulary definitions dictionary glossary'], ['Literature matrices', 'Go to', go('#/matrix'), 'matrix table compare sources synthesis'], ['Search in the texts', 'Go to', go('#/search'), 'full text find'],
    ['Zotero', 'Go to', go('#/zotero'), ''], ['Presentations', 'Go to', go('#/presentations'), 'slides'], ['Settings', 'Go to', go('#/settings'), 'preferences backup ai'], ['Deleted files', 'Go to', go('#/trash'), 'bin trash recycle restore removed to_delete'],
    ['New writing document', 'Do', async () => { try { const d = await api('writing', { method: 'POST', json: { title: 'Untitled' } }); location.hash = '#/write/' + encodeURIComponent(d.id) + '?new=1'; } catch (e) { fail(e); } }, 'create write'],
    ['Colours: dark', 'Do', theme('dark'), 'theme night mode'], ['Colours: light', 'Do', theme('light'), 'theme day mode'], ['Colours: follow the computer', 'Do', theme('auto'), 'theme auto'],
    ['Convert books: web pages to EPUB or PDF', 'Do', () => convertDialog(), 'convert web pages html singlefile sage oxford cambridge idunn tibi chapter ebook epub pdf page numbers'],
    ['Book workshop: a PDF into an EPUB', 'Do', () => { location.hash = '#/workshop'; }, 'convert pdf epub reflow reflowable edition text layer formatting workshop edit page numbers running heads'],
    ['Convert books: page numbers from a PDF into an EPUB', 'Do', () => paginateDialog(), 'convert paginate printed pages page numbers epub pdf align page list'],
    ['Keyboard shortcuts', 'Help', () => shortcutsDialog(), 'keys help'],
    ['Sign out', 'Do', async () => { try { await api('logout', { method: 'POST' }); } catch (_) {} showLogin(); }, 'log out'],
  ];
  if (!EMBEDDED && !workspace) list.push(['Tabs: open several things side by side', 'Do', () => { localSet('ml.tabs', '1'); showWorkspace(location.hash || '#/'); }, 'split panes workspace']);
  if (EMBEDDED) list.push(['Open the library in a new tab', 'Do', () => parent.postMessage({ ml: 'open', hash: '#/' }, location.origin), 'tab'],
    ['Open the notes to the side', 'Do', () => parent.postMessage({ ml: 'open', hash: '#/notes', side: true }, location.origin), 'split tab'],
    ['Open writing to the side', 'Do', () => parent.postMessage({ ml: 'open', hash: '#/writing', side: true }, location.origin), 'split tab']);
  // Things that belong to what is open (the reader and the writer add theirs here).
  (window.paletteContext || []).forEach(a => list.unshift(a));
  return list.map(([title, kind, run, words, keepOpen]) => ({ title, kind, run, keepOpen: !!keepOpen, hay: norm(title + ' ' + (words || '')) }));
}
/** Opens [hash] in a new tab, or in the other pane; switches the tabs on when they are off. */
function paletteOpenTab(hash, side) {
  if (EMBEDDED) { parent.postMessage({ ml: 'open', hash, side: !!side }, location.origin); return; }
  let st = {}; try { st = JSON.parse(localGet('ml.tabsState', '{}')) || {}; } catch (_) {}
  const tabs = Array.isArray(st.tabs) ? st.tabs : [];
  if (!tabs.length) tabs.push({ hash: location.hash || '#/', pane: 0 });
  tabs.push({ hash, pane: side ? 1 : 0 });
  const active = Array.isArray(st.active) ? st.active.slice(0, 2) : [0, -1];
  active[side ? 1 : 0] = tabs.length - 1; if (!(active[0] >= 0)) active[0] = 0;
  localSet('ml.tabsState', JSON.stringify({ split: !!side || !!st.split, ratio: st.ratio || 0.5, tabs, active }));
  localSet('ml.tabs', '1'); showWorkspace(location.hash || '#/');
}
const paletteBib = new Map();   // doc id → its details (for citations), fetched when it is highlighted
function paletteCite(d, what) {
  const det = paletteBib.get(d.id), bib = (det && det.bib) || null;
  const st = bib && ((bib.styles || []).find(x => x.id === bib.defaultStyle) || (bib.styles || [])[0]);
  return st ? plainRef(what === 'ref' ? st.reference : st.inText) : null;
}
function openPalette(opts) {
  opts = opts || {};
  if (document.querySelector('.palette')) { if (opts.book && window.paletteTextMode) window.paletteTextMode(); return; }
  const back = h('div', { class: 'palette' }), box = h('div', { class: 'palbox' });
  // In a text: the palette searches it first (and Ctrl+F searches only it).
  const bk = window.paletteBook || null;
  const PLACE = bk ? 'Search in this text — or open a book, a note, a document, or type what you want to do…' : 'Open a book, a note, a document — or type what you want to do…';
  const input = h('input', { type: 'search', placeholder: PLACE, spellcheck: 'false' });
  const tabs = h('div', { class: 'paltabs', role: 'tablist' }), list = h('div', { class: 'pallist' }), side = h('div', { class: 'palside' }), foot = h('div', { class: 'palfoot muted' });
  let items = [], sel = 0, data = { books: [], notes: [], docs: [] };
  let preview = localGet('ml.palPreview', '') === '1', sub = null, bibTimer = 0;   // sub: { of, query, sel } while the actions of one item are listed
  const close = () => { back.remove(); document.removeEventListener('keydown', onKey, true); clearTimeout(bibTimer); clearTimeout(bookTimer); };
  const actions = paletteActions();
  const score = (hay, title, terms) => { if (!terms.every(t => hay.includes(t))) return -1; const tl = norm(title); return (tl.startsWith(terms[0]) ? 6 : 0) + (terms.every(t => tl.includes(t)) ? 3 : 0) + Math.max(0, 2 - tl.length / 60); };
  const abstractOf = d => String(d.summary || (d.bib && d.bib.fields && (d.bib.fields.ABSTRACT || d.bib.fields.abstract)) || '').replace(/\s+/g, ' ').trim();
  const whoOf = d => d.displayAuthor || d.author || '';
  const copy = (text, what, none) => { if (text) copyText(text, what); else toast(none); };
  const ready = async (d, then) => { if (!paletteBib.has(d.id)) { try { paletteBib.set(d.id, await api('doc/' + d.id)); } catch (e) { return fail(e); } } then(); };
  /** What can be done with a book or an article: [label, key, what happens, hint]. */
  const bookActs = d => [
    canRead(d) ? ['Open in the reader', 'Enter', () => { location.hash = `#/read/${d.id}`; }] : null,
    ['Open its book page', canRead(d) ? 'Ctrl+Enter' : 'Enter', () => { location.hash = `#/book/${d.id}`; }, 'Details, files, citation'],
    ['Go to its notes', 'Ctrl+G', () => { location.hash = `#/notes/b/${d.id}`; }, d.highlights ? `${d.highlights} note${d.highlights === 1 ? '' : 's'}` : 'No notes yet'],
    ['Copy the in-text citation', 'Ctrl+D', () => ready(d, () => copy(paletteCite(d, 'intext'), 'Citation copied', 'This source has no citation yet')), paletteCite(d, 'intext') || ''],
    ['Copy the full reference', 'Ctrl+B', () => ready(d, () => copy(paletteCite(d, 'ref'), 'Reference copied', 'This source has no reference yet')), (paletteCite(d, 'ref') || '').slice(0, 70)],
    ['Copy the citekey', 'Ctrl+Y', () => copy(d.citekey, 'Citekey copied', 'This source has no citekey'), d.citekey || ''],
    ['Open in a new tab', 'Ctrl+Shift+Enter', () => paletteOpenTab(canRead(d) ? `#/read/${d.id}` : `#/book/${d.id}`, false)],
    ['Open in the other pane', 'Alt+Enter', () => paletteOpenTab(canRead(d) ? `#/read/${d.id}` : `#/book/${d.id}`, true), 'Side by side'],
  ].filter(Boolean);
  const noteActs = n => { const d = data.books.find(x => x.id === n.documentId); const at = d && canRead(d) ? `#/read/${d.id}` + (isPdf(d) ? `?page=${String(n.pdfPages || n.pageNumber).split(/[–-]/)[0]}&hl=${n.id}` : '') : (d ? `#/book/${d.id}` : null); return [
    ['Open the note', 'Enter', () => { location.hash = '#/notes/n/' + n.id; }],
    at ? ['Open the source at this place', 'Ctrl+Enter', () => { location.hash = at; }, n.documentTitle || ''] : null,
    ['Go to the notes of its source', 'Ctrl+G', () => { location.hash = `#/notes/b/${n.documentId}`; }],
    ['Open in a new tab', 'Ctrl+Shift+Enter', () => paletteOpenTab('#/notes/n/' + n.id, false)],
    ['Open in the other pane', 'Alt+Enter', () => paletteOpenTab('#/notes/n/' + n.id, true), 'Side by side'],
  ].filter(Boolean); };
  const actsOf = it => !it ? [] : it.doc ? bookActs(it.doc) : it.note ? noteActs(it.note) : [];
  const bookItem = (d, s) => ({ title: d.title, kind: catLabel(d), s, doc: d, more: abstractOf(d) });
  const noteItem = (n, s) => ({ title: n.title || 'Untitled', kind: 'Note', sub: n.documentTitle || '', note: n, s });
  const docHay = d => norm([d.title, d.author, d.displayAuthor, d.year, d.citekey, d.tags, abstractOf(d)].join(' '));
  // ---- what is searched: one tab each, ← → moves between them
  const SCOPES = (bk ? [['this', 'This text']] : []).concat([['all', 'Everything'], ['sources', 'Sources'], ['books', 'Books'], ['articles', 'Articles'], ['notes', 'Notes'], ['texts', 'Texts']]);
  const PLACES = { this: 'Search in this text…', all: PLACE, sources: 'Search your books and articles…', books: 'Search your books…', articles: 'Search your articles…',
    notes: 'Search your notes: titles, tags, quotes and what you wrote…', texts: 'Search in the texts of your books and articles…' };
  let scope = 'all';
  // ---- the texts of the books: searched on the tablet a moment after typing stops
  let texts = null, textSeq = 0, textTimer = 0, textBusy = false;
  // This text only on its own tab; a leading / searches the texts of all the books from any tab.
  const bookOnly = () => scope === 'this' && !input.value.trim().startsWith('/');
  const textQuery = () => { const v = input.value.trim(); return v.startsWith('/') ? v.slice(1).trim() : v; };
  const textOn = () => scope === 'texts' || input.value.trim().startsWith('/');
  /** The tab that is lit: a leading / counts as the Texts tab. */
  const tabOf = () => textOn() ? 'texts' : scope;
  // ---- this text: searched a moment after typing stops
  let inBook = null, bookSeq = 0, bookTimer = 0, bookBusy = false;
  const searchBook = () => {
    clearTimeout(bookTimer);
    const q = input.value.trim();
    if (!bk || sub || q.length < 2 || q.startsWith('/') || !(scope === 'all' || scope === 'this')) { inBook = null; bookBusy = false; return; }
    if (inBook && inBook.q === q) return;
    bookBusy = true;
    bookTimer = setTimeout(async () => {
      const my = ++bookSeq;
      let r = null; try { r = await bk.search(q); } catch (_) {}
      if (my !== bookSeq || !back.isConnected) return;
      bookBusy = false; inBook = { q, hits: (r && r.hits) || [], notes: (r && r.notes) || [], failed: !r, status: r && r.status };
      const keep = sel; find(true); sel = Math.min(keep, Math.max(0, items.length - 1)); draw();
    }, 220);
  };
  const bookItems = max => {
    if (!inBook) return [];
    const q = inBook.q, d = bk.d;
    const out = inBook.hits.slice(0, max).map(hit => ({ title: isPdf(d) ? 'p. ' + (hit.label || hit.loc) : (hit.label || 'pos. ' + hit.loc), kind: 'This text', inBook: true,
      textHit: hit, hitDoc: d, more: hit.snippet, s: 0, run: () => bk.open(q, hit) }));
    if (bookOnly()) inBook.notes.slice(0, 8).forEach(n => out.push({ title: n.title || 'Note', kind: 'Your note', inBook: true,
      textHit: { snippet: n.snippet, start: n.start, end: n.end }, noteHit: n, more: n.snippet, s: 0, run: () => bk.goToNote(n.id) }));
    return out;
  };
  const textLink = (d, hit, q) => isPdf(d) ? `#/read/${d.id}?page=${hit.loc}&find=${encodeURIComponent(q)}`
    : `#/read/${d.id}?href=${encodeURIComponent(hit.href)}&pos=${hit.loc}&find=${encodeURIComponent(q)}&occ=${hit.occurrence || 0}`;
  const textWhere = (d, hit) => isPdf(d) ? 'p. ' + (hit.label || hit.loc) : (hit.label || 'pos. ' + hit.loc);
  const searchTexts = () => {
    clearTimeout(textTimer);
    const q = textQuery();
    if (sub || q.length < 3 || bookOnly() || !(scope === 'all' || textOn())) { texts = null; textBusy = false; return; }
    if (texts && texts.q === q) return;
    textBusy = true;
    textTimer = setTimeout(async () => {
      const my = ++textSeq;
      let r = null; try { r = await api(`search?q=${encodeURIComponent(q)}${textOn() ? '&per=12' : '&per=3'}`); } catch (_) {}
      if (my !== textSeq || !back.isConnected) return;
      textBusy = false; texts = r ? Object.assign(r, { q }) : { q, books: [], notes: [], failed: true };
      const keep = sel; find(true); sel = Math.min(keep, Math.max(0, items.length - 1)); draw();
    }, 320);
  };
  /** The places in the texts, as palette rows: at most [max]. */
  const textItems = max => {
    const out = []; if (!texts) return out;
    const q = texts.q;
    texts.books.forEach(b => b.hits.forEach(hit => out.push({ title: b.doc.title, kind: textWhere(b.doc, hit), textHit: hit, hitDoc: b.doc, more: hit.snippet, s: 0,
      run: e => { location.hash = e && e.ctrlKey ? '#/search?q=' + encodeURIComponent(q) : textLink(b.doc, hit, q); } })));
    // Evenly from each book first, so one book does not fill the list.
    out.sort((a, c) => texts.books.findIndex(b => b.doc === a.hitDoc) - texts.books.findIndex(b => b.doc === c.hitDoc));
    const per = new Map(), firstRound = [], rest = [];
    out.forEach(it => { const k = it.hitDoc.id, n = per.get(k) || 0; per.set(k, n + 1); (n < 2 ? firstRound : rest).push(it); });
    const notes = (texts.notes || []).slice(0, 4).map(n => ({ title: n.title || 'Note', kind: 'In a note', textHit: { snippet: n.snippet, start: n.start, end: n.end }, noteHit: n, more: n.snippet, s: 0,
      run: () => { location.hash = `#/read/${n.docId}?hl=${n.id}`; } }));
    return firstRound.concat(rest).slice(0, max).concat(textOn() ? notes : []);
  };
  const textTotal = () => texts ? texts.books.reduce((a, b) => a + b.count, 0) : 0;

  const find = fromTexts => {
    if (fromTexts !== true) { searchTexts(); searchBook(); }
    const terms = norm(input.value.trim().replace(/^\//, '')).split(/\s+/).filter(Boolean);
    const out = [];
    if (!sub && bookOnly()) {
      // Ctrl+F in a text: only its matches (and the notes that have the words).
      bookItems(200).forEach(x => out.push(x));
      const q = input.value.trim();
      if (q.length >= 2) {
        out.push({ title: `Show “${q}” in the search panel`, kind: 'This text', sub: 'All matches, ↑ ↓, Fuzzy/Exact, this chapter only, Ask AI', run: () => bk.open(q, null) });
        out.push({ title: `Search all books for “${q}”`, kind: 'Search', sub: 'The texts of your library', keepOpen: true, run: () => { input.value = q; setScope('texts'); } });
      }
      items = out; if (fromTexts !== true) sel = 0; draw(); return;
    }
    if (!sub && textOn()) {
      // Only the texts: Ctrl+F, or a query that starts with /
      textItems(60).forEach(x => out.push(x));
      if (textQuery().length >= 3) out.push({ title: `Open the full search for “${textQuery()}”`, kind: 'Search', sub: 'Filters, keywords in context, AI search', run: () => { location.hash = '#/search?q=' + encodeURIComponent(textQuery()); } });
      items = out; if (fromTexts !== true) sel = 0; draw(); return;
    }
    if (sub) {
      // The actions of one item; what is typed narrows them.
      actsOf(sub.of).filter(a => terms.every(t => norm(a[0]).includes(t))).forEach(a => out.push({ title: a[0], kind: a[1], sub: a[3] || '', run: a[2] }));
      items = out; sel = Math.min(sel, Math.max(0, out.length - 1)); draw(); return;
    }
    const push = (arr, max) => arr.filter(x => x.s >= 0).sort((a, b) => b.s - a.s).slice(0, max).forEach(x => out.push(x));
    if (scope === 'notes') {
      // Notes: what they say counts too, not only their titles.
      if (!terms.length) data.notes.slice().sort((a, b) => (b.created || 0) - (a.created || 0)).slice(0, 100).forEach(n => out.push(noteItem(n, 0)));
      else push(data.notes.map(n => noteItem(n, score(norm([n.title, n.tags, n.documentTitle, n.documentAuthor, n.highlightedText, n.userNotes].join(' ')), n.title || '', terms))), 100);
      items = out; if (fromTexts !== true) sel = 0; draw(); return;
    }
    if (scope === 'sources' || scope === 'books' || scope === 'articles') {
      const docs = scope === 'sources' ? data.books : data.books.filter(d => scope === 'articles' ? d.category === 'ARTICLE' : d.category !== 'ARTICLE' && d.category !== 'DISPATCH');
      if (!terms.length) docs.slice().sort((a, b) => (b.lastRead || 0) - (a.lastRead || 0)).slice(0, 100).forEach(d => out.push(bookItem(d, 0)));
      else push(docs.map(d => bookItem(d, score(docHay(d), d.title, terms))), 100);
      items = out; if (fromTexts !== true) sel = 0; draw(); return;
    }
    if (!terms.length) {
      // Nothing typed: what was open last, then the places.
      data.books.slice().sort((a, b) => (b.lastRead || 0) - (a.lastRead || 0)).slice(0, 5).forEach(d => out.push(bookItem(d, 0)));
      actions.slice(0, 12).forEach(a => out.push(Object.assign({ s: 0 }, a)));
    } else {
      // In a text: its matches come first.
      bookItems(5).forEach(x => out.push(x));
      push(actions.map(a => Object.assign({ s: score(a.hay, a.title, terms) + 1 }, a)).map(a => { if (a.s < 1) a.s = -1; return a; }), 5);
      push(data.books.map(d => bookItem(d, score(docHay(d), d.title, terms))), 8);
      push(data.docs.map(d => ({ title: d.title, kind: 'Document', sub: `${d.words || 0} words`, s: score(norm(d.title), d.title, terms), run: () => { location.hash = '#/write/' + encodeURIComponent(d.id); } })), 4);
      push(data.notes.map(n => noteItem(n, score(norm([n.title, n.tags, n.documentTitle].join(' ')), n.title || '', terms))), 8);
      // A taste of what the texts say; the Texts tab shows more.
      textItems(5).forEach(x => out.push(x));
    }
    items = out; if (fromTexts !== true) sel = 0; draw();
  };
  /** Runs what [key] means for [it]; false when it means nothing. */
  const act = (it, key) => {
    if (!it) return false;
    const acts = actsOf(it);
    if (!acts.length) { if (key !== 'Enter' && key !== 'Ctrl+Enter') return false; if (!it.keepOpen) close(); it.run({ ctrlKey: key !== 'Enter' }); return true; }
    const a = acts.find(x => x[1] === key); if (!a) return false;
    close(); a[2](); return true;
  };
  const meta = d => [whoOf(d), d.year].filter(Boolean).join(' · ');
  const drawSide = () => {
    clear(side); side.hidden = !preview;
    if (!preview) return;
    const it = sub ? sub.of : items[sel];
    if (it && it.doc) {
      const d = it.doc, tags = splitTags(d.tags), cover = h('span', { class: 'palbig' });
      if (!d.placeholder) { const img = h('img', { src: coverUrl(d), alt: '' }); img.addEventListener('error', () => cover.remove()); cover.append(img); }
      side.append(h('div', { class: 'palhead' }, cover, h('div', { style: { minWidth: 0 } },
          h('div', { class: 'serif palstitle' }, d.title), h('div', { class: 'palswho' }, whoOf(d) || 'No author recorded'),
          h('div', { class: 'muted mono palsmeta' }, [d.year || 'no year', it.kind, `${d.highlights || 0} note${d.highlights === 1 ? '' : 's'}`, d.citekey ? '@' + d.citekey : ''].filter(Boolean).join(' · ')))),
        tags.length ? h('div', { class: 'palstags' }, tags.map(t => h('span', null, '#' + t))) : null,
        h('div', { class: 'label', style: { marginTop: '12px' } }, 'Abstract'),
        h('div', { class: 'palabs' }, it.more || h('span', { class: 'muted' }, 'No abstract or summary.')));
    } else if (it && it.note) {
      const n = it.note;
      side.append(h('div', { class: 'serif palstitle' }, n.title || 'Untitled'), h('div', { class: 'palswho' }, n.documentTitle || ''),
        h('div', { class: 'muted mono palsmeta' }, [n.printedPageLabel ? 'p. ' + n.printedPageLabel : '', splitTags(n.tags).map(t => '#' + t).join(' ')].filter(Boolean).join(' · ')),
        n.highlightedText ? h('blockquote', { class: 'palquote' }, n.highlightedText) : null, n.userNotes ? h('div', { class: 'palabs' }, n.userNotes) : null);
    } else if (it && it.textHit) {
      const d = it.inBook && it.noteHit ? null : it.hitDoc, n = it.noteHit;
      side.append(h('div', { class: 'serif palstitle' }, d ? d.title : (n.title || 'Note')),
        h('div', { class: 'palswho' }, d ? (whoOf(d) || '') : (n.docTitle || '')),
        h('div', { class: 'muted mono palsmeta' }, [d && d.year, it.kind].filter(Boolean).join(' · ')),
        h('blockquote', { class: 'palquote' }, snippetEl(it.textHit.snippet || '', it.textHit.start || 0, it.textHit.end || 0)),
        h('div', { class: 'muted', style: { fontSize: '12px' } }, it.inBook ? (n ? 'Enter goes to the note in this text.' : 'Enter goes to this place; the search panel opens with all the matches.') : d ? 'Enter opens the book here, with the words marked. Ctrl+Enter opens the full search.' : 'Enter opens the note in its book.'));
    } else side.append(h('div', { class: 'muted', style: { fontSize: '13px' } }, 'Highlight a book, an article or a note to see it here.'));
  };
  const drawFoot = () => {
    const it = items[sel], k = (key, what) => [h('kbd', null, key), ' ' + what];
    const home = bk ? 'this' : 'texts', fLabel = scope === home ? 'search everything' : bk ? 'only this text' : 'search the texts';
    const parts = sub ? [k('↑ ↓', 'move'), k('Enter', 'do it'), k('Esc', 'back')]
      : it && it.doc ? [k('Enter', 'open'), k('Tab', 'all actions'), k('Ctrl+G', 'its notes'), k('Ctrl+D', 'copy citation'), k('Ctrl+I', preview ? 'hide preview' : 'preview')]
      : it && it.note ? [k('Enter', 'open'), k('Tab', 'all actions'), k('Ctrl+Enter', 'open the source there'), k('Ctrl+I', preview ? 'hide preview' : 'preview')]
      : it && it.inBook ? [k('Enter', 'go there'), k('↑ ↓', 'move'), k('Ctrl+F', fLabel), k('Ctrl+I', preview ? 'hide preview' : 'preview')]
      : it && it.textHit ? [k('Enter', 'open at the place'), k('Ctrl+Enter', 'full search'), k('Ctrl+F', fLabel), k('Ctrl+I', preview ? 'hide preview' : 'preview')]
      : [k('↑ ↓', 'move'), k('Enter', 'open'), k('Ctrl+F', fLabel), k('Ctrl+I', preview ? 'hide preview' : 'preview'), k('Esc', 'close')];
    if (!sub) parts.unshift(k('← →', 'change type'));
    clear(foot); parts.forEach((p, i) => { if (i) foot.append(' · '); foot.append(...p); });
  };
  /** Citations need the item's details; they are fetched from the tablet a moment after it is highlighted. */
  const warm = () => {
    clearTimeout(bibTimer);
    const it = sub ? sub.of : items[sel]; if (!it || !it.doc || paletteBib.has(it.doc.id)) return;
    const id = it.doc.id;
    bibTimer = setTimeout(() => { api('doc/' + id).then(det => { paletteBib.set(id, det); if (sub && sub.of.doc && sub.of.doc.id === id) find(); }).catch(() => {}); }, 180);
  };
  const mark = () => { list.querySelectorAll('.palrow').forEach((r, k) => r.classList.toggle('on', k === sel)); drawSide(); drawFoot(); warm(); };
  const drawTabs = () => {
    clear(tabs); tabs.hidden = !!sub;
    const on = tabOf();
    SCOPES.forEach(([id, label]) => tabs.append(h('button', { type: 'button', role: 'tab', class: id === on ? 'on' : '', 'aria-selected': id === on ? 'true' : 'false',
      onmousedown: e => e.preventDefault(), onclick: () => setScope(id) }, label)));
  };
  const draw = () => {
    clear(list); drawTabs();
    box.classList.toggle('wide', preview);
    if (sub) list.append(h('div', { class: 'palsub' }, h('span', { class: 'muted' }, 'Actions for '), h('b', null, sub.of.title)));
    if (!items.length && bookOnly()) list.append(h('div', { class: 'palnone muted' }, input.value.trim().length < 2 ? 'Write what to look for in this text.' : bookBusy ? 'Searching this text…' : 'Nothing found in this text.'));
    else if (!items.length) {
      const blank = !input.value.trim(), none = { sources: 'No books or articles yet.', books: 'No books yet.', articles: 'No articles yet.', notes: 'No notes yet.' };
      list.append(h('div', { class: 'palnone muted' }, textOn() ? (textQuery().length < 3 ? 'Write at least three letters to search in the texts.' : textBusy ? 'Searching the texts…' : 'Nothing found in the texts.')
        : blank && none[scope] ? none[scope] : 'Nothing found.'));
    }
    if (bookOnly() && bookBusy && items.length) list.prepend(h('div', { class: 'palsec' }, h('span', { class: 'muted' }, 'Searching this text…')));
    if (textOn() && textBusy && items.length) list.prepend(h('div', { class: 'palsec' }, h('span', { class: 'muted' }, 'Searching the texts…')));
    if (texts && texts.indexing && texts.indexing.running && textOn()) list.append(h('div', { class: 'palnone muted', style: { fontSize: '12px' } }, 'Some books are still being read for search; more may turn up later.'));
    items.forEach((it, i) => {
      // A book or article shows its cover, who wrote it and when, and the start of its abstract.
      let cover = null;
      if (it.doc) {
        cover = h('span', { class: 'palcover' });
        if (!it.doc.placeholder) { const img = h('img', { src: coverUrl(it.doc), alt: '', loading: 'lazy' }); img.addEventListener('error', () => img.remove()); cover.append(img); }
      }
      if (it.inBook && (i === 0 || !items[i - 1].inBook)) {
        const n = inBook ? inBook.hits.length : 0;
        list.append(h('div', { class: 'palsec' }, h('span', null, 'In this text'), h('span', { class: 'muted' }, `${n} match${n === 1 ? '' : 'es'}${inBook && inBook.status && inBook.status.state && inBook.status.state !== 'done' ? ' so far' : ''}${bookOnly() ? '' : ' · Ctrl+F shows all'}`)));
      }
      if (it.textHit && !it.inBook && (i === 0 || !items[i - 1].textHit || items[i - 1].inBook)) list.append(h('div', { class: 'palsec' }, h('span', null, 'In the texts'), h('span', { class: 'muted' }, texts && texts.q ? `${textTotal()} page${textTotal() === 1 ? '' : 's'} in ${texts.books.length} book${texts.books.length === 1 ? '' : 's'}${textOn() ? '' : ' · the Texts tab (→) shows more'}` : '')));
      const row = h('div', { class: 'palrow' + (i === sel ? ' on' : '') + (it.doc ? ' book' : '') + (it.textHit ? ' hit' : ''), onclick: e => { sel = i; if (sub) { close(); it.run(e); } else act(it, e.ctrlKey && e.shiftKey ? 'Ctrl+Shift+Enter' : e.altKey ? 'Alt+Enter' : e.ctrlKey ? 'Ctrl+Enter' : 'Enter') || act(it, 'Enter'); } }, ...[
        cover,
        it.textHit ? h('span', { class: 'palmain' }, h('span', { class: 'palt' }, it.title, it.inBook ? null : it.hitDoc ? h('span', { class: 'muted', style: { fontWeight: 400 } }, '  ' + meta(it.hitDoc)) : (it.noteHit ? h('span', { class: 'muted', style: { fontWeight: 400 } }, '  ' + (it.noteHit.docTitle || '')) : null)),
            h('span', { class: 'palmore palsnip' }, snippetEl(it.textHit.snippet || '', it.textHit.start || 0, it.textHit.end || 0)))
        : it.doc ? h('span', { class: 'palmain' }, h('span', { class: 'palt' }, it.title),
            h('span', { class: 'palwho' }, meta(it.doc) || h('span', { class: 'muted' }, 'No author recorded')),
            it.more ? h('span', { class: 'palmore muted' }, it.more.slice(0, 260)) : null)
          : h('span', { class: 'palline' }, h('span', { class: 'palt' }, it.title), it.sub ? h('span', { class: 'pals muted' }, it.sub) : null),
        h('span', { class: 'palk' }, it.kind)].filter(Boolean));
      row.addEventListener('mousemove', () => { if (sel !== i) { sel = i; mark(); } });
      list.append(row);
    });
    const on = list.querySelector('.palrow.on'); if (on) on.scrollIntoView({ block: 'nearest' });
    drawSide(); drawFoot(); warm();
  };
  /** Switches what is searched; what is typed stays. */
  const setScope = s => {
    if (!SCOPES.some(x => x[0] === s)) s = 'all';
    scope = s; texts = null; inBook = null; textBusy = false; bookBusy = false;
    if (s !== 'all' && input.value.trim().startsWith('/')) input.value = input.value.trim().slice(1).trim();
    input.placeholder = PLACES[s]; box.classList.toggle('textmode', s === 'texts' || s === 'this');
    find(); input.focus();
  };
  window.paletteTextMode = which => setScope(which || (bk ? 'this' : 'texts'));
  const enter = it => { sub = { of: it, query: input.value, sel }; input.value = ''; input.placeholder = 'Choose an action…'; sel = 0; find(); };
  const leave = () => { const s = sub; sub = null; input.value = s.query; input.placeholder = PLACES[scope]; find(); sel = Math.min(s.sel, Math.max(0, items.length - 1)); draw(); };
  const onKey = e => {
    const ctrl = e.ctrlKey || e.metaKey, letter = e.key.length === 1 ? e.key.toUpperCase() : e.key;
    const key = (ctrl ? 'Ctrl+' : '') + (e.altKey ? 'Alt+' : '') + (e.shiftKey && e.key === 'Enter' ? 'Shift+' : '') + letter;
    const stop = () => { e.preventDefault(); e.stopPropagation(); };
    if (e.key === 'Escape') { stop(); if (sub) leave(); else close(); }
    else if (e.key === 'ArrowDown') { e.preventDefault(); sel = Math.min(items.length - 1, sel + 1); mark(); const on = list.querySelector('.palrow.on'); if (on) on.scrollIntoView({ block: 'nearest' }); }
    else if (e.key === 'ArrowUp') { e.preventDefault(); sel = Math.max(0, sel - 1); mark(); const on = list.querySelector('.palrow.on'); if (on) on.scrollIntoView({ block: 'nearest' }); }
    else if (key === 'Ctrl+I') { stop(); preview = !preview; localSet('ml.palPreview', preview ? '1' : ''); draw(); }
    else if (key === 'Ctrl+F' && !sub) { stop(); const home = bk ? 'this' : 'texts'; setScope(scope === home ? 'all' : home); }
    else if ((e.key === 'ArrowLeft' || e.key === 'ArrowRight') && !sub && !ctrl && !e.altKey && !e.shiftKey) {
      // ← → change what is searched (Home and End still move in the text; Shift and Ctrl+arrows still select and jump words).
      stop();
      const i = SCOPES.findIndex(x => x[0] === tabOf()), j = Math.max(0, Math.min(SCOPES.length - 1, i + (e.key === 'ArrowRight' ? 1 : -1)));
      if (j !== i) setScope(SCOPES[j][0]);
    }
    else if (e.key === 'Tab') { stop(); if (sub) leave(); else if (actsOf(items[sel]).length) enter(items[sel]); }
    else if (e.key === 'Backspace' && sub && !input.value) { stop(); leave(); }
    else if (sub) { if (e.key === 'Enter') { stop(); const it = items[sel]; if (it) { close(); it.run(e); } } }
    else if (e.key === 'Enter') { stop(); act(items[sel], key) || act(items[sel], 'Enter'); }
    else if (['Ctrl+G', 'Ctrl+D', 'Ctrl+B', 'Ctrl+Y'].includes(key)) { stop(); act(items[sel], key); }   // taken from the browser while the palette is open
  };
  document.addEventListener('keydown', onKey, true);
  input.addEventListener('input', find);
  back.addEventListener('mousedown', e => { if (e.target === back) close(); });
  box.append(input, tabs, h('div', { class: 'palbody' }, list, side), foot);
  back.append(box); document.body.append(back);
  input.focus();
  if (opts.book && bk) { input.value = bk.q(); setScope('this'); input.select(); }
  find();
  paletteLoad(false).then(d => { data = d; find(); });
}
function shortcutsDialog() {
  const rows = [
    ['Everywhere', [['Ctrl+K', 'Open anything, or do anything (the command palette)'], ['?', 'This list']]],
    ['In the command palette', [['← →', 'Change what is searched: This text (in a book), Everything, Sources (books and articles), Books, Articles, Notes, Texts'], ['Ctrl+F', 'Straight to This text in a book, otherwise to Texts; again goes back to Everything'], ['/ at the start', 'Search the texts of all the books, from any tab']]],
    ['In the command palette, on a book or article', [['Enter', 'Open in the reader'], ['Ctrl+Enter', 'Open its book page'], ['Tab', 'List everything that can be done with it'], ['Ctrl+G', 'Go to its notes'], ['Ctrl+I', 'Show or hide the preview with the whole abstract'], ['Ctrl+D', 'Copy the in-text citation'], ['Ctrl+B', 'Copy the full reference'], ['Ctrl+Y', 'Copy the citekey'], ['Ctrl+Shift+Enter', 'Open in a new tab'], ['Alt+Enter', 'Open in the other pane']]],
    ['Notes', [['/', 'Search the notes'], ['[[', 'In a note: link to another note']]],
    ['Reader', [['← →', 'Previous and next page'], ['Ctrl+F', 'Search in this text (the palette; Enter goes to the match)'], ['Ctrl+K', 'The palette: matches in this text first, then everything else']]],
    ['Writing', [['Ctrl+Shift+C', 'Insert a citation'], ['Ctrl+Alt+N', 'Notes panel'], ['Ctrl+Alt+M', 'Comment on the selection'], ['Ctrl+Alt+E', 'Formula'], ['Ctrl+Alt+D', 'Dictate at the cursor (again to stop)'], ['Ctrl+Alt+L', 'Lexicon panel'], ['Ctrl+Alt+S', 'Style panel (British style corrections)'], ['Ctrl+S', 'Save now']]],
    ['Tabs', [['Ctrl+click', 'Open in a new tab'], ['Ctrl+Alt+click', 'Open in the other pane'], ['Middle click on a tab', 'Close it']]],
  ];
  modal((box, close) => {
    box.append(h('h2', null, 'Keyboard shortcuts'), h('div', { class: 'keys' }, rows.map(([group, keys]) => [h('div', { class: 'label keysg' }, group),
      keys.map(([k, what]) => h('div', { class: 'keyrow' }, h('kbd', null, k), h('span', null, what)))])),
      h('div', { class: 'foot' }, h('button', { class: 'btn fill', onclick: close }, 'Close')));
  });
}
document.addEventListener('keydown', e => {
  if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && (e.key === 'k' || e.key === 'K')) {
    if (workspace || document.querySelector('.login')) return;
    e.preventDefault(); openPalette(); return;
  }
  if (e.key === '?' && !e.ctrlKey && !e.metaKey && !e.altKey) {
    const t = document.activeElement, tag = (t && t.tagName) || '';
    if (/^(INPUT|TEXTAREA|SELECT)$/.test(tag) || (t && t.isContentEditable) || document.querySelector('.modal, .palette, .login') || workspace) return;
    e.preventDefault(); shortcutsDialog();
  }
});
