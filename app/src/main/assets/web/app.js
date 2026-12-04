/* Marginalia Lectoris — library in the browser.
 * Talks to the web server inside the tablet app. Plain JavaScript, no build step. */
'use strict';

const COLORS = [
  ['Yellow', '#FFEB3B'], ['Amber', '#FFE082'], ['Orange', '#FF9800'], ['Green', '#81C784'],
  ['Blue', '#64B5F6'], ['Purple', '#BA68C8'], ['Coral', '#EF5350'], ['Grey', '#E4E4E7']
];

const state = {
  device: '',
  docs: [],
  view: localGet('ml.view', 'grid'),
  hidePh: localGet('ml.hidePh', '0') === '1',
  sort: localGet('ml.sort', 'recent'),
  tab: 'all',
  query: '',
  tag: '',
  category: localGet('ml.uploadCategory', 'BOOK'),
  uploadFolder: null,   // { id, title } while a folder book's page is open: uploads become its chapters
};

// ------------------------------------------------------------------ small helpers

function localGet(k, d) { try { const v = localStorage.getItem(k); return v === null ? d : v; } catch (_) { return d; } }
function localSet(k, v) { try { localStorage.setItem(k, v); } catch (_) {} }

function h(tag, attrs, ...kids) {
  const el = document.createElement(tag);
  if (attrs) for (const [k, v] of Object.entries(attrs)) {
    if (v === null || v === undefined || v === false) continue;
    if (k === 'class') el.className = v;
    else if (k === 'style' && typeof v === 'object') Object.assign(el.style, v);
    else if (k.startsWith('on') && typeof v === 'function') el.addEventListener(k.slice(2), v);
    else if (k === 'html') el.innerHTML = v;
    else if (v === true) el.setAttribute(k, '');
    else el.setAttribute(k, v);
  }
  for (const kid of kids.flat(Infinity)) {
    if (kid === null || kid === undefined || kid === false) continue;
    el.appendChild(kid instanceof Node ? kid : document.createTextNode(String(kid)));
  }
  return el;
}

function clear(el) { while (el.firstChild) el.removeChild(el.firstChild); return el; }

let toastTimer = 0;
function toast(msg, ms = 2600) {
  const t = document.getElementById('toast');
  t.textContent = msg; t.hidden = false;
  clearTimeout(toastTimer);
  if (ms > 0) toastTimer = setTimeout(() => { t.hidden = true; }, ms);
}

function fmtSize(n) {
  if (!n) return '';
  if (n < 1024 * 1024) return Math.max(1, Math.round(n / 1024)) + ' KB';
  return (n / 1024 / 1024).toFixed(n < 10 * 1024 * 1024 ? 1 : 0) + ' MB';
}
function fmtDate(ms) { try { return new Date(ms).toLocaleDateString(undefined, { year: 'numeric', month: 'short', day: 'numeric' }); } catch (_) { return ''; } }
function pct(p) { return Math.round((p || 0) * 100); }
function splitTags(s) { return (s || '').split(',').map(t => t.trim().replace(/^#/, '')).filter(Boolean); }
function norm(s) { return (s || '').toLowerCase().normalize('NFKD').replace(/[̀-ͯ]/g, ''); }
// The file itself decides (its name), the stored type only when there is no name: a card whose type is out of date
// (a PDF card whose main file is now an EPUB) must not open the EPUB in the PDF reader ("Invalid PDF structure").
function isPdf(d) { const n = d.fileName || ''; if (/\.pdf$/i.test(n)) return true; if (/\.(epub|zip|html?|xhtml|txt|md|markdown)$/i.test(n)) return false; return (d.fileType || '').toUpperCase() === 'PDF'; }
function isEpub(d) { const n = d.fileName || ''; if (/\.epub$/i.test(n)) return true; if (/\.(pdf|html?|xhtml|txt|md|markdown)$/i.test(n)) return false; return (d.fileType || '').toUpperCase() === 'EPUB'; }
function canRead(d) { return isPdf(d) || isEpub(d); }
/** Dispatches: the temporary reading inbox (deleted after a week unless it has notes, then kept as an article). */
function isDispatch(d) { return d && d.category === 'DISPATCH'; }
function catLabel(d) { return d.category === 'ARTICLE' ? 'Article' : isDispatch(d) ? 'Dispatch' : d.physical ? 'Physical book' : 'Book'; }
function dispatchStatus(d) {
  const left = Math.max(0, Math.ceil(((d.expiresAt || (d.dateAdded + 7 * 864e5)) - Date.now()) / 864e5));
  const when = left === 0 ? 'today' : left === 1 ? 'in 1 day' : `in ${left} days`;
  return d.highlights > 0 ? `${d.highlights} note${d.highlights === 1 ? '' : 's'} · moves to Articles ${when}` : `Deleted ${when}`;
}

class ApiError extends Error { constructor(status, msg) { super(msg); this.status = status; } }

async function api(path, opts = {}) {
  const o = { method: opts.method || 'GET', headers: { 'X-Marginalia': '1' }, credentials: 'same-origin' };
  if (opts.json !== undefined) { o.body = JSON.stringify(opts.json); o.headers['Content-Type'] = 'application/json'; }
  let r;
  const ctl = typeof AbortController !== 'undefined' ? new AbortController() : null;
  const timer = ctl ? setTimeout(() => ctl.abort(), opts.timeout || 90000) : 0;
  if (ctl) o.signal = ctl.signal;
  try { r = await fetch('/api/' + path, o); }
  catch (e) { throw new ApiError(0, e && e.name === 'AbortError' ? 'The tablet took too long to answer.' : 'The tablet is not answering. Is the app\'s server still switched on?'); }
  finally { clearTimeout(timer); }
  if (r.status === 401 && path !== 'login') { showLogin(); throw new ApiError(401, 'Please sign in.'); }
  const text = await r.text();
  let data = {};
  try { data = text ? JSON.parse(text) : {}; } catch (_) { data = { error: text }; }
  if (!r.ok) throw new ApiError(r.status, data.error || ('Error ' + r.status));
  return data;
}

function fail(e) { console.error(e); if (e && e.status !== 401) toast(e.message || String(e), 5000); }

/** Downloads an export/file from the tablet, keeping the name the tablet gives it. */
async function download(path, busy = 'Preparing…') {
  toast(busy, 0);
  try {
    const r = await fetch('/api/' + path, { credentials: 'same-origin' });
    if (r.status === 401) { showLogin(); return; }
    if (!r.ok) { let m = 'Error ' + r.status; try { m = (await r.json()).error || m; } catch (_) {} throw new Error(m); }
    const cd = r.headers.get('Content-Disposition') || '';
    let name = 'download';
    const star = /filename\*=UTF-8''([^;]+)/i.exec(cd), plain = /filename="([^"]+)"/i.exec(cd);
    if (star) name = decodeURIComponent(star[1]); else if (plain) name = plain[1];
    const blob = await r.blob();
    const url = URL.createObjectURL(blob);
    const a = h('a', { href: url, download: name });
    document.body.appendChild(a); a.click(); a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 60000);
    toast('Downloaded ' + name);
  } catch (e) { fail(e); }
}

async function copyText(text, what = 'Copied') {
  try { await navigator.clipboard.writeText(text); toast(what); }
  catch (_) {
    const ta = h('textarea', { style: { position: 'fixed', opacity: '0' } }, text);
    document.body.appendChild(ta); ta.select();
    try { document.execCommand('copy'); toast(what); } catch (e) { toast('Could not copy'); }
    ta.remove();
  }
}

/**
 * A dialog can be dragged by its heading, to read what lies under it. Once it has been moved, the
 * dimming goes away, the mouse wheel over the page scrolls the page, and a click beside the dialog
 * no longer closes it (so a slip of the hand does not lose a note).
 */
function modalMovable(box, scrim) {
  const grip = box.querySelector('h2'); if (!grip) return;
  grip.classList.add('grip'); grip.title = 'Drag to move the window';
  let x = 0, y = 0, from = null;
  grip.addEventListener('pointerdown', e => {
    if (e.button || e.target.closest('button, input, a, select')) return;
    from = { px: e.clientX, py: e.clientY, x, y }; grip.setPointerCapture(e.pointerId); e.preventDefault();
  });
  grip.addEventListener('pointermove', e => {
    if (!from) return;
    const r0 = box.getBoundingClientRect();
    let nx = from.x + e.clientX - from.px, ny = from.y + e.clientY - from.py;
    // the heading stays within reach
    nx += Math.max(0, 60 - (r0.right - x + nx)) - Math.max(0, (r0.left - x + nx) - (innerWidth - 60));
    ny += Math.max(0, -(r0.top - y + ny)) - Math.max(0, (r0.top - y + ny) - (innerHeight - 50));
    x = nx; y = ny; box.style.transform = `translate(${x}px, ${y}px)`;
    scrim.classList.add('moved');
  });
  const drop = () => { from = null; };
  grip.addEventListener('pointerup', drop); grip.addEventListener('pointercancel', drop);
  grip.addEventListener('dblclick', () => { x = y = 0; box.style.transform = ''; scrim.classList.remove('moved'); });
  scrim.addEventListener('wheel', e => {
    if (e.target !== scrim || !scrim.classList.contains('moved')) return;
    scrim.style.pointerEvents = 'none';
    let el = document.elementFromPoint(e.clientX, e.clientY);
    scrim.style.pointerEvents = '';
    while (el && el !== document.documentElement) { const cs = getComputedStyle(el); if (/(auto|scroll)/.test(cs.overflowY) && el.scrollHeight > el.clientHeight + 2) break; el = el.parentElement; }
    (el && el !== document.documentElement ? el : window).scrollBy(e.deltaX, e.deltaY);
  }, { passive: true });
}
function modal(build, onClose) {
  const root = document.getElementById('modal-root');
  let closed = false;
  const close = () => { if (closed) return; closed = true; scrim.remove(); document.removeEventListener('keydown', onKey); if (onClose) onClose(); };
  const onKey = e => { if (e.key === 'Escape') close(); };
  const box = h('div', { class: 'modal', role: 'dialog' });
  const scrim = h('div', { class: 'scrim', onmousedown: e => { if (e.target === scrim && !scrim.classList.contains('moved')) close(); } }, box);
  build(box, close);
  root.appendChild(scrim);
  document.addEventListener('keydown', onKey);
  modalMovable(box, scrim);
  const first = box.querySelector('input, textarea');
  if (first) setTimeout(() => first.focus(), 30);
  return close;
}

function confirmBox(title, text, okLabel, onOk) {
  modal((box, close) => {
    box.append(
      h('h2', null, title),
      h('p', null, text),
      h('div', { class: 'foot' },
        h('button', { class: 'btn', onclick: close }, 'Cancel'),
        h('button', { class: 'btn fill', onclick: () => { close(); onOk(); } }, okLabel))
    );
  });
}

function swatches(current, onPick) {
  const wrap = h('div', { class: 'swatches' });
  COLORS.forEach(([name, hex]) => {
    const b = h('button', { title: name, style: { background: hex }, class: hex.toUpperCase() === (current || '').toUpperCase() ? 'on' : '' });
    b.addEventListener('click', e => { e.preventDefault(); wrap.querySelectorAll('button').forEach(x => x.classList.remove('on')); b.classList.add('on'); onPick(hex); });
    wrap.appendChild(b);
  });
  return wrap;
}

// ------------------------------------------------------------------ routing

// Inside a tab of the tabbed view (tabs.js), the app runs in a frame.
const EMBEDDED = (() => { try { return window.top !== window.self && window.parent.location.origin === location.origin; } catch (_) { return false; } })();
let lastRouteHash = null;
function route() {
  if (workspace) return;   // the frame around the tabs has no pages of its own
  // In a tab: something opened with Ctrl+click goes to a new tab, and this one stays where it was.
  if (EMBEDDED && window.tabOpenUntil && Date.now() < window.tabOpenUntil && lastRouteHash != null && location.hash !== lastRouteHash) {
    window.tabOpenUntil = 0;
    parent.postMessage({ ml: 'open', hash: location.hash, side: !!window.tabOpenSide }, location.origin);
    history.replaceState(null, '', lastRouteHash);
    return;
  }
  lastRouteHash = location.hash || '#/';
  window.paletteContext = null;   // the reader and others add what belongs to them
  window.paletteBook = null;      // the open book, for searching it from the palette
  if (EMBEDDED) tabReport();
  const hash = location.hash.replace(/^#\/?/, '');
  const [path, qs] = hash.split('?');
  const params = new URLSearchParams(qs || '');
  const parts = path.split('/').filter(Boolean);
  closeReader();
  if (typeof stopLive === 'function') stopLive();
  // Leaving the writing program: save what is not saved yet.
  if (window.writingLeave) { const f = window.writingLeave; window.writingLeave = null; f(); }
  state.writing = false;
  state.uploadFolder = null;
  state.currentBook = parts[0] === 'book' && parts[1] ? +parts[1] : null;
  state.currentDoc = null;
  if (parts[0] === 'book' && parts[1]) return showBook(+parts[1]);
  if (parts[0] === 'read' && parts[1]) return openReader(+parts[1], params);
  if (parts[0] === 'notes') { state.tab = 'notes'; return showNotes(parts); }
  if (parts[0] === 'settings') { state.tab = 'settings'; return showSettings(); }
  if (parts[0] === 'trash') { state.tab = 'trash'; return showTrash(); }
  if (parts[0] === 'workshop') return showWorkshop(params);
  if (parts[0] === 'presentations') { state.tab = 'presentations'; return showPresentations(); }
  if (parts[0] === 'zotero') { state.tab = 'zotero'; return showZotero(); }
  if (parts[0] === 'search') { state.tab = 'search'; return showTextSearch(params); }
  if (parts[0] === 'screen') { state.tab = 'screen'; return showScreen(); }
  if (parts[0] === 'lexicon') { state.tab = 'lexicon'; return showLexicon(); }
  if (parts[0] === 'courses') { state.tab = 'courses'; return showCourses(parts); }
  if (parts[0] === 'calendar') { state.tab = 'calendar'; return showCalendar(parts); }
  if (parts[0] === 'course' && parts[1] && parts[2] === 'session' && parts[3]) { state.tab = 'courses'; return showSession(decodeURIComponent(parts[1]), decodeURIComponent(parts[3]), params); }
  if (parts[0] === 'course' && parts[1]) { state.tab = 'courses'; return showCourse(decodeURIComponent(parts[1])); }
  if (parts[0] === 'matrix') { state.tab = 'matrix'; return parts[1] ? showMatrix(parts[1]) : showMatrices(); }
  if (parts[0] === 'writing') { state.tab = 'writing'; return showWriting(params); }
  if (parts[0] === 'write' && parts[1]) { state.tab = 'writing'; return showWriter(decodeURIComponent(parts[1]), params); }
  if (parts[0] === 'presenter' && parts[1]) return showPresenter(decodeURIComponent(parts[1]), params);
  if (parts[0] === 'audience') return showAudience();
  state.tab = ['books', 'articles', 'dispatches'].includes(parts[0]) ? parts[0] : 'all';
  return showLibrary();
}
window.addEventListener('hashchange', route);

// ------------------------------------------------------------------ sign-in

function showLogin() {
  closeReader();
  const app = clear(document.getElementById('app'));
  const input = h('input', { inputmode: 'numeric', autocomplete: 'one-time-code', maxlength: '7', placeholder: '••• •••', 'aria-label': 'PIN' });
  const err = h('div', { class: 'err' });
  const go = async () => {
    err.textContent = '';
    try {
      await api('login', { method: 'POST', json: { pin: input.value.replace(/\D/g, '') } });
      route();
    } catch (e) { err.textContent = e.message; input.select(); }
  };
  input.addEventListener('keydown', e => { if (e.key === 'Enter') go(); });
  app.appendChild(h('div', { class: 'login' }, h('div', { class: 'box' },
    h('div', { class: 'label' }, state.device || 'Tablet'),
    h('h1', null, 'Marginalia Lectoris'),
    h('div', { class: 'muted' }, 'Enter the PIN shown in the app under Settings → Library in the browser.'),
    input, err,
    h('button', { class: 'btn fill', style: { width: '100%', justifyContent: 'center' }, onclick: go }, 'Sign in'),
    h('p', { class: 'muted', style: { fontSize: '12px', marginBottom: 0 } }, 'This browser stays signed in for 30 days.')
  )));
  setTimeout(() => input.focus(), 30);
}

// ------------------------------------------------------------------ header

// Light or dark: Auto follows the computer's own setting; the choice is kept in this browser.
const THEMES = [['auto', '◐', 'Auto: follows your computer'], ['light', '☀', 'Light'], ['dark', '☾', 'Dark']];
function applyTheme() {
  let t = 'auto'; try { t = localStorage.getItem('ml.theme') || 'auto'; } catch (_) {}
  const dark = t === 'dark' || (t === 'auto' && window.matchMedia && matchMedia('(prefers-color-scheme: dark)').matches);
  document.documentElement.dataset.theme = dark ? 'dark' : 'light';
  try { pageThemeSync(); } catch (_) {}   // the book page follows, when it is set to
  return t;
}
applyTheme();
if (window.matchMedia) matchMedia('(prefers-color-scheme: dark)').addEventListener('change', applyTheme);
window.addEventListener('storage', e => { if (e.key === 'ml.theme') applyTheme(); });   // the other tabs follow
function themeButton() {
  const cur = applyTheme(), i = Math.max(0, THEMES.findIndex(t => t[0] === cur));
  const name = t => t[1] + ' ' + t[0][0].toUpperCase() + t[0].slice(1);
  const b = h('button', { class: 'btn quiet', title: `Colours: ${THEMES[i][2]}. Click to change.` }, name(THEMES[i]));
  b.addEventListener('click', () => {
    const next = THEMES[(THEMES.findIndex(t => t[0] === applyTheme()) + 1) % THEMES.length];
    try { localStorage.setItem('ml.theme', next[0]); } catch (_) {}
    applyTheme(); b.textContent = name(next); b.title = `Colours: ${next[2]}. Click to change.`; toast('Colours: ' + next[2], 1500);
  });
  return b;
}
function header() {
  // The main places first; the kinds of library item sit in a second row when you are in the library.
  const places = [['library', 'Library', '#/'], ['notes', 'Notes', '#/notes'], ['writing', 'Writing', '#/writing'], ['courses', 'Courses', '#/courses'], ['calendar', 'Calendar', '#/calendar'], ['matrix', 'Matrix', '#/matrix'], ['lexicon', 'Lexicon', '#/lexicon'], ['search', 'Search', '#/search']];
  const shelves = [['all', 'Everything', '#/'], ['books', 'Books', '#/books'], ['articles', 'Articles', '#/articles'], ['dispatches', 'Dispatches', '#/dispatches'], ['presentations', 'Presentations', '#/presentations'], ['zotero', 'Zotero', '#/zotero']];
  const inLibrary = shelves.some(s => s[0] === state.tab);
  const place = inLibrary ? 'library' : state.tab;
  const search = h('input', { type: 'search', class: 'search', placeholder: state.tab === 'notes' ? 'Filter the notes…' : 'Filter by title, author, tag…', value: state.query });
  search.addEventListener('input', () => {
    state.query = search.value;
    if (state.tab === 'notes') renderNotesList(); else renderShelf();
  });
  const file = h('input', { type: 'file', multiple: true, accept: '.pdf,.epub,.zip,.html,.htm,.xhtml,.txt,.md', hidden: true });
  file.addEventListener('change', () => { if (file.files.length) uploadFiles([...file.files]); file.value = ''; });
  const more = menuButton('☰', [
    EMBEDDED ? null : ['Tabs', 'Several things open at once, two of them side by side', () => { localSet('ml.tabs', '1'); showWorkspace(location.hash || '#/'); }],
    ['Convert books', 'Web pages → EPUB or PDF, or a PDF\'s page numbers into an EPUB', () => convertDialog()],
    ['Book workshop', 'A PDF → an EPUB, side by side: check it, edit it, save it beside the PDF', () => { location.hash = '#/workshop'; }],
    ['Colours', 'Light, dark, or as the computer has it', () => themeDialog()],
    ['Settings', 'Search, AI, backups, notes export…', () => { location.hash = '#/settings'; }],
    ['Deleted files', 'Removed and replaced files: open, put back, or delete for good', () => { location.hash = '#/trash'; }],
    [(typeof relay !== 'undefined' && relay.on && !EMBEDDED) ? '✓ Take notes here' : 'Take notes here', 'Highlights made on the tablet open here for title, note and links', () => relaySet(!(typeof relay !== 'undefined' && relay.on))],
    ['Tablet screen', 'See and control the tablet from here', () => { location.hash = '#/screen'; }],
    ['Keyboard shortcuts', 'What the keys do', () => shortcutsDialog()],
    ['Sign out', 'Sign this browser out', async () => { try { await api('logout', { method: 'POST' }); } catch (_) {} showLogin(); }],
  ].filter(Boolean), 'btn quiet morebtn');
  more.classList.add('right'); more.querySelector('button').title = 'More: tabs, convert books, colours, settings, shortcuts, sign out';
  return h('header', { class: 'top' }, h('div', { class: 'top-inner' },
    h('div', { class: 'brand', onclick: () => { location.hash = '#/'; } }, 'Marginalia Lectoris', h('small', null, state.device || 'Tablet')),
    h('nav', { class: 'tabs' }, places.map(([k, label, href]) =>
      h('button', { class: place === k ? 'on' : '', onclick: () => { location.hash = href; } }, label))),
    h('div', { class: 'spacer' }),
    inLibrary || state.tab === 'notes' ? search : null,
    h('button', { class: 'btn palbtn', title: 'Open a book, a note or a document, or do something — from anywhere (Ctrl+K)', onclick: () => openPalette() }, 'Go to…', h('kbd', null, 'Ctrl K')),
    h('button', { class: 'btn fill', onclick: () => file.click(), title: 'Or drag files anywhere onto this page' }, '+ Add files'),
    file, more),
    inLibrary ? h('div', { class: 'top-inner subnav' }, h('nav', { class: 'shelves' }, shelves.map(([k, label, href]) =>
      h('button', { class: state.tab === k ? 'on' : '', onclick: () => { location.hash = href; } }, label)))) : null);
}
/** The two colour choices of this browser: the app (light / dark) and the book page. */
function coloursControls(onChange) {
  const box = h('div');
  const draw = () => {
    const cur = applyTheme(), page = pageThemeChoice();
    clear(box).append(
      h('div', { class: 'label', style: { marginBottom: '4px' } }, 'The app'),
      h('div', { class: 'wnmodes' }, THEMES.map(([k, icon, label]) => h('button', { class: 'wnmode' + (k === cur ? ' on' : ''), onclick: () => { localSet('ml.theme', k); applyTheme(); draw(); onChange && onChange(); } }, h('b', null, icon + '  ' + label)))),
      h('div', { class: 'label', style: { margin: '12px 0 4px' } }, 'The book page, when you read'),
      h('div', { class: 'wnmodes' }, PAGE_THEMES.map(([k, label]) => h('button', { class: 'wnmode' + (k === page ? ' on' : ''), onclick: () => { setPageTheme(k); draw(); onChange && onChange(); } }, h('b', null, label)))),
      h('div', { class: 'muted', style: { fontSize: '13px', marginTop: '8px' } }, '“Follows light / dark” makes the page black when the app is dark. Choose White or Cream to keep a light page in a dark app. These choices are kept in this browser; the tablet has its own under its reading settings.'));
  };
  draw();
  return box;
}
function themeDialog() {
  modal((box, close) => { box.append(h('h2', null, 'Colours'), coloursControls(), h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Close'))); });
}
function coloursSettingsSection() {
  return h('section', { class: 'set-group', id: 'set-colours' }, h('h2', null, 'Colours (this browser)'), coloursControls());
}

// ------------------------------------------------------------------ recordings

function clockOf(ms) { const s = Math.floor((ms || 0) / 1000); return s >= 3600 ? `${Math.floor(s / 3600)}:${String(Math.floor(s / 60) % 60).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}` : `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`; }
const recPath = (d, r, tail) => `doc/${d.id}/recordings/${encodeURIComponent(r.id)}${tail ? '/' + tail : ''}`;

/** The book page's Recordings section: play, transcribe (here, on the tablet, online), read, delete. */
// ------------------------------------------------------------------ the item's files

const fileUrl = (d, rel, dl) => `/api/doc/${d.id}/files?rel=${encodeURIComponent(rel)}${dl ? '&download=1' : ''}`;

/** Sends files into an item's folder (another edition, images, notes…), one after the other. */
async function uploadItemFiles(d, files, done) {
  for (const f of files) {
    toast(`Adding ${f.name} to “${d.title}”…`, 1500);
    try {
      const r = await fetch(`/api/doc/${d.id}/files?op=upload&name=${encodeURIComponent(f.name)}`, { method: 'POST', headers: { 'X-Marginalia': '1', 'Content-Type': 'application/octet-stream' }, body: f });
      if (r.status === 401) { showLogin(); return; }
      if (!r.ok) { let m = r.status; try { m = (await r.json()).error || m; } catch (_) {} throw new Error(m); }
      toast(`Added ${f.name} to “${d.title}”`);
    } catch (e) { fail(e); }
  }
  done && done();
}

function pickItemFiles(d, done) {
  const inp = h('input', { type: 'file', multiple: true, style: { display: 'none' } });
  inp.addEventListener('change', () => { const fs = [...inp.files]; inp.remove(); if (fs.length) uploadItemFiles(d, fs, done); });
  document.body.append(inp); inp.click();
}

/** A book's two editions, its PDF and its EPUB, through its page map: the other one (when it is there) and,
   for a note made in it, where the note stands in the one open now ({ pdfPage } in the PDF, { file } in the EPUB). */
function sharedEditions(d, map) {
  const base = s => String(s || '').split('#')[0].split('/').pop();
  const none = { other: null, place: () => null };
  if (!map || !map.pdf || !map.epub || !Array.isArray(map.pages)) return none;
  const pdf = base(map.pdf.name || map.pdf.rel), epub = base(map.epub.name || map.epub.rel), here = base(d.fileName);
  if (here !== pdf && here !== epub) return none;
  const first = l => String(l || '').trim().replace(/^pp?\.\s*/, '').split(/[–,-]/)[0].trim();
  const place = n => {
    if (!n || !n.file || n.file === here || (n.file !== pdf && n.file !== epub)) return null;
    if (here === epub) {
      const p = map.pages.filter(x => x.pdfPage && x.pdfPage <= n.pageNumber && x.href).sort((a, b) => a.pdfPage - b.pdfPage).pop();
      return p ? { file: base(p.href), label: p.label } : null;
    }
    const l = first(n.printedPageLabel || n.pageEquivalent);
    const p = l && map.pages.find(x => String(x.label) === l && x.pdfPage);
    return p ? { pdfPage: p.pdfPage } : null;
  };
  return { other: { file: here === pdf ? epub : pdf, kind: here === pdf ? 'EPUB' : 'PDF' }, place };
}
/** To the book's other edition, at the same printed page. */
async function switchEdition(ctx, place) {
  const d = ctx.d, o = ctx.otherEdition; if (!o) return;
  const map = ctx.pageMap || { pages: [] };
  let printed = place.printed || '';
  if (!printed && place.pdfPage) { const p = map.pages.filter(x => x.pdfPage && x.pdfPage <= place.pdfPage).sort((a, b) => a.pdfPage - b.pdfPage).pop(); if (p) printed = String(p.label); }
  try {
    await api(`doc/${d.id}/files`, { method: 'POST', json: { op: 'main', rel: o.file } });
    let q = '';
    if (o.kind === 'PDF') { const p = map.pages.find(x => String(x.label) === printed && x.pdfPage); q = p ? `?page=${p.pdfPage}` : printed ? `?pp=${encodeURIComponent(printed)}` : ''; }
    else if (printed) q = `?pp=${encodeURIComponent(printed)}`;
    const target = `#/read/${d.id}${q}`;
    if (location.hash === target) route(); else location.replace(target);
  } catch (e) { fail(e); }
}

/** A note made in another file of the item: make that file the main one, then open the note. */
async function openNoteInFile(d, n) {
  try {
    await api(`doc/${d.id}/files`, { method: 'POST', json: { op: 'main', rel: n.file } });
    toast(`Opening ${n.file}`);
    const target = `#/read/${d.id}?hl=${n.id}`;
    if (location.hash === target) route(); else location.hash = target;
  } catch (e) { fail(e); }
}

/** After an import: the new file looks like an item already in the library. */
function offerAttach(data, job) {
  const like = data.lookalike;
  confirmBox('Another file of a book you have?', `“${data.title}” (${data.fileType}) looks like “${like.title}” (${like.fileType}) in your library. Add the file to that item instead of keeping it as a new one? Each file keeps its own place and notes.`, 'Add to that item', async () => {
    try {
      await api(`doc/${data.id}/attach-to`, { method: 'POST', json: { target: like.id } });
      if (job) job.status.textContent = `Added to “${like.title}” as another file`;
      toast(`Added to “${like.title}”`);
      refreshAfterUpload();
    } catch (e) { fail(e); }
  });
}

/** The item's folder, like a file explorer: every file that makes up the item. */
function filesSection(d, again) {
  const box = h('div', { class: 'ifiles' }, h('div', { class: 'muted', style: { padding: '8px' } }, 'Reading the folder…'));
  const pathEl = h('div', { class: 'muted mono', style: { fontSize: '11px', margin: '-4px 0 6px', wordBreak: 'break-all' } });
  const fmtTime = t => { const x = new Date(t); return x.toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' }); };
  const act = async (json, msg) => { try { const r = await api(`doc/${d.id}/files`, { method: 'POST', json }); toast(msg); draw(r); if (json.op === 'main' || json.op === 'cover') again(); } catch (e) { fail(e); } };
  const draw = r => {
    clear(box);
    pathEl.textContent = r.folder;
    if (!r.files.length) box.append(h('div', { class: 'muted', style: { padding: '8px' } }, 'The folder is empty.'));
    r.files.forEach(f => {
      const ext = (f.name.split('.').pop() || '').toLowerCase();
      const canView = !f.dir && (f.image || ['pdf', 'txt', 'md', 'html', 'htm', 'json', 'bib', 'ris', 'm4a', 'mp3', 'wav', 'ogg'].includes(ext));
      const acts = h('span', { class: 'acts' });
      if (f.main) acts.append(h('button', { class: 'btn fill', onclick: () => { location.hash = `#/read/${d.id}`; } }, 'Read'));
      else if (f.readable) acts.append(h('button', { class: 'btn', title: 'Make this the file that Read opens (each file keeps its own place)', onclick: () => act({ op: 'main', rel: f.rel }, `${f.name} is now the main file`) }, 'Make main'));
      if (f.image && !f.cover) acts.append(h('button', { class: 'btn', onclick: () => act({ op: 'cover', rel: f.rel }, 'Cover changed') }, 'Make cover'));
      if (canView) acts.append(h('a', { class: 'btn quiet', href: fileUrl(d, f.rel), target: '_blank', rel: 'noopener' }, 'Open'));
      if (!f.dir) acts.append(h('a', { class: 'btn quiet', href: fileUrl(d, f.rel, true) }, 'Download'));
      if (f.rel !== '@cover') acts.append(h('button', { class: 'btn quiet', onclick: () => {
        const name = prompt('New name', f.name); if (!name || name === f.name) return;
        act({ op: 'rename', rel: f.rel, name }, 'Renamed');
      } }, 'Rename'));
      if (!f.main && f.rel !== '@cover') acts.append(h('button', { class: 'btn quiet', onclick: () => confirmBox('Remove this file?', `“${f.name}” is moved to the _to_delete folder in Readmark (nothing is erased).`, 'Move to _to_delete', () => act({ op: 'delete', rel: f.rel }, 'Moved to _to_delete')) }, 'Delete'));
      box.append(h('div', { class: 'ifile' + (f.rel.includes('/') ? ' sub' : '') },
        f.image ? h('span', { class: 'ik thumb' }, h('img', { src: fileUrl(d, f.rel), loading: 'lazy', alt: '' })) : h('span', { class: 'ik' }, f.dir ? 'DIR' : f.kind.slice(0, 8)),
        h('span', { class: 'nm', title: f.rel }, f.dir ? '📁 ' : '', f.rel === '@cover' ? f.name + ' (app cover cache)' : f.rel, f.main ? h('span', { class: 'badge2', title: 'Read opens this file' }, 'MAIN') : null, f.cover ? h('span', { class: 'badge2 c' }, 'COVER') : null),
        h('span', { class: 'sz' }, f.dir ? '' : fmtSize(f.size)),
        h('span', { class: 'dt' }, fmtTime(f.modified)),
        acts));
    });
  };
  const load = () => api(`doc/${d.id}/files`).then(draw).catch(e => { clear(box).append(h('div', { class: 'muted', style: { padding: '8px' } }, 'Could not read the folder: ' + e.message)); });
  load();
  const dz = h('div', { class: 'ifiles-drop' }, 'Drop files here to add them to this item, or ', h('a', { href: 'javascript:void 0', onclick: () => pickItemFiles(d, load) }, 'choose files…'));
  dz.addEventListener('dragover', e => { if (hasFiles(e)) { e.preventDefault(); dz.classList.add('over'); } });
  dz.addEventListener('dragleave', () => dz.classList.remove('over'));
  dz.addEventListener('drop', e => { if (!hasFiles(e)) return; e.preventDefault(); e.stopPropagation(); dz.classList.remove('over'); dragDepth = 0; document.getElementById('drop').hidden = true; uploadItemFiles(d, [...e.dataTransfer.files], load); });
  return h('div', { class: 'section' },
    h('h2', null, 'Files', h('span', { class: 'spacer' }), h('button', { class: 'chip', onclick: () => pickItemFiles(d, load) }, '+ Add files'), h('button', { class: 'chip', onclick: load }, 'Refresh')),
    pathEl, box, dz);
}

function recordingsSection(d) {
  const box = h('div', { class: 'section', hidden: true });
  let timer = 0;
  const load = async () => {
    let data;
    try { data = await api(`doc/${d.id}/recordings`); } catch (_) { return; }
    const list = data.recordings || [];
    if (!list.length && !data.recording) { box.hidden = true; return; }
    box.hidden = false;
    clear(box).append(h('h2', null, 'Recordings', h('span', { class: 'count' }, list.length),
      data.recording ? h('span', { class: 'recnow' }, (data.recording.paused ? 'Paused ' : '● Recording ') + clockOf(data.recording.elapsedMs)) : null));
    list.forEach(r => box.append(recordingItem(d, r, data, load)));
    clearTimeout(timer);
    if (box.isConnected || !box.parentNode) timer = setTimeout(() => { if (box.isConnected) load(); }, list.some(r => r.status) || data.recording ? 3000 : 20000);
  };
  load();
  return box;
}

function recordingItem(d, r, data, reload) {
  const when = new Date(r.started).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
  const lang = { no: 'Norwegian', en: 'English' }[r.language] || '';
  const engines = [
    { label: 'On this computer', hint: 'Whisper in this browser', fn: () => transcribeHere(d, r, reload) },
    data.offline ? { label: 'On the tablet', hint: 'offline, slow', fn: () => askLanguage(r, lang => api(recPath(d, r, 'transcribe'), { method: 'POST', json: { engine: 'tablet', language: lang } }).then(() => { toast('Transcribing on the tablet'); reload(); }).catch(fail)) } : null,
    ...(data.online || []).map(p => ({ label: 'With ' + p.label, hint: 'audio is sent to ' + p.label, fn: () => askLanguage(r, lang => api(recPath(d, r, 'transcribe'), { method: 'POST', json: { engine: 'online', provider: p.id, language: lang } }).then(() => { toast('Sent to ' + p.label); reload(); }).catch(fail)) }))
  ].filter(Boolean);
  return h('div', { class: 'rec' },
    h('div', { class: 'rec-head' },
      h('b', null, when),
      h('span', { class: 'mono muted' }, [clockOf(r.durationMs), `${r.events} events`, fmtSize(r.size), r.transcribed ? 'transcribed' + (lang ? ' · ' + lang : '') : ''].filter(Boolean).join(' · '))),
    h('audio', { controls: true, preload: 'none', src: '/api/' + recPath(d, r, 'audio') }),
    r.status ? h('div', { class: 'rec-status' }, r.status) : null,
    r.error ? h('div', { class: 'warn' }, r.error) : null,
    h('div', { class: 'row' },
      r.transcribed ? h('button', { class: 'btn', onclick: () => showTranscript(d, r) }, 'Transcript') : null,
      menuButton(r.transcribed ? 'Transcribe again ▾' : 'Transcribe ▾', engines.map(e => [e.label, e.hint, e.fn]), r.transcribed ? 'btn' : 'btn fill'),
      menuButton('Download ▾', [
        ['Audio (.m4a)', '', () => download(recPath(d, r, 'audio') + '?download=1', 'Downloading…')],
        r.transcribed ? ['Transcript (.md)', 'with links to your highlights', () => download(recPath(d, r, 'transcript') + '?format=md&download=1', 'Downloading…')] : null
      ].filter(Boolean)),
      h('button', { class: 'btn quiet', onclick: () => confirmBox('Delete this recording?', 'The audio, timeline and transcript are deleted, and the spoken comments it added to your notes are removed.', 'Delete', async () => {
        try { await api(recPath(d, r), { method: 'DELETE' }); toast('Recording deleted'); reload(); } catch (e) { fail(e); }
      }) }, 'Delete')));
}

function askLanguage(r, then) {
  modal((box, close) => {
    let lang = r.language === 'no' || r.language === 'en' ? r.language : 'auto';
    const chips = h('div', { class: 'row' });
    const draw = () => clear(chips).append(...[['auto', 'Detect'], ['no', 'Norwegian'], ['en', 'English']].map(([v, l]) => h('button', { class: 'chip' + (lang === v ? ' on' : ''), onclick: () => { lang = v; draw(); } }, l)));
    draw();
    box.append(h('h2', null, 'Language of the recording'),
      h('p', { class: 'muted', style: { marginTop: 0 } }, 'Choosing it gives better results; Norwegian uses the National Library’s NB-Whisper.'),
      chips,
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: () => { close(); then(lang); } }, 'Transcribe')));
  });
}

async function showTranscript(d, r) {
  let md;
  try {
    const res = await fetch('/api/' + recPath(d, r, 'transcript') + '?format=md', { credentials: 'same-origin' });
    if (!res.ok) throw new Error('Could not load the transcript.');
    md = await res.text();
  } catch (e) { fail(e); return; }
  const body = md.replace(/^---[\s\S]*?\n---\n/, '').trim();
  const audio = h('audio', { controls: true, src: '/api/' + recPath(d, r, 'audio'), style: { width: '100%' } });
  const out = h('div', { class: 'transcript' });
  body.split('\n').forEach(line => {
    if (/^!\[\[/.test(line)) return;
    const head = /^### \[\[[^|\]]*#t=(\d+)\|([^\]]+)\]\]\s*(.*)$/.exec(line);
    if (head) {
      out.append(h('h4', null, h('a', { href: 'javascript:void 0', onclick: () => { audio.currentTime = +head[1]; audio.play(); } }, '▶ ' + head[2]), ' ', head[3].replace(/\[\[([^\]]+)\]\]/g, '$1')));
    } else if (/^> /.test(line)) out.append(h('blockquote', null, line.slice(2)));
    else if (line.trim()) out.append(h('p', null, line));
  });
  modal((box, close) => {
    box.classList.add('wide');
    box.append(h('h2', null, 'Transcript'), h('div', { class: 'muted', style: { marginBottom: '8px' } }, new Date(r.started).toLocaleString()), audio, out,
      h('div', { class: 'foot' },
        h('button', { class: 'btn', onclick: () => copyText(md, 'Transcript copied as Markdown') }, 'Copy Markdown'),
        h('button', { class: 'btn fill', onclick: close }, 'Close')));
  }, () => { try { audio.pause(); } catch (_) {} });
}

/** Whisper running in this browser (transformers.js). The model is downloaded once and kept by the browser. */
const TRANSFORMERS = 'https://cdn.jsdelivr.net/npm/@huggingface/transformers@3.7.6';
let asrCache = {};
/** [pathOf] gives the recording's API path for a tail (audio, transcript); a book's recording by default. */
async function transcribeHere(d, r, reload, pathOf) {
  const rp = pathOf || (t => recPath(d, r, t));
  askLanguage(r, async lang => {
    const gpu = !!navigator.gpu;
    let cancelled = false;
    const status = h('div', { class: 'mono', style: { fontSize: '12px', margin: '10px 0' } }, 'Loading Whisper…');
    const bar = h('div', { class: 'pbar' }, h('i'));
    const setP = (text, frac) => { status.textContent = text; if (frac != null) bar.firstChild.style.width = Math.round(frac * 100) + '%'; };
    const close = modal((box, close) => {
      box.append(h('h2', null, 'Transcribing on this computer'),
        h('p', { class: 'muted', style: { marginTop: 0 } }, gpu ? 'Using the graphics card (WebGPU).' :
          'This browser does not offer WebGPU on this address, so Whisper runs on the processor, which is slower. To use the graphics card in Chrome or Edge, open chrome://flags, find “Insecure origins treated as secure”, add ' + location.origin + ' and restart the browser.'),
        status, bar,
        h('p', { class: 'muted', style: { fontSize: '12px' } }, 'Keep this tab open until it is done. The first time, the speech model is downloaded (about 250–400 MB) and kept by the browser.'),
        h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: () => { cancelled = true; close(); } }, 'Cancel')));
    }, () => { cancelled = true; });
    try {
      const { pipeline, env } = await import(TRANSFORMERS);
      env.allowLocalModels = false;
      const model = lang === 'no' ? 'onnx-community/nb-whisper-small-ONNX' : 'onnx-community/whisper-small';
      const key = model + (gpu ? ':gpu' : ':cpu');
      const files = {};
      if (!asrCache[key]) {
        asrCache[key] = pipeline('automatic-speech-recognition', model, {
          device: gpu ? 'webgpu' : 'wasm',
          dtype: gpu ? { encoder_model: 'fp16', decoder_model_merged: 'q4' } : { encoder_model: 'q8', decoder_model_merged: 'q8' },
          progress_callback: p => {
            if (p.status === 'progress' && p.file) {
              files[p.file] = [p.loaded || 0, p.total || 0];
              const v = Object.values(files), got = v.reduce((a, x) => a + x[0], 0), all = v.reduce((a, x) => a + x[1], 0);
              setP(`Downloading the speech model: ${Math.round(got / 1e6)} of ${Math.round(all / 1e6)} MB`, all ? got / all : null);
            }
          }
        });
      }
      const asr = await asrCache[key];
      if (cancelled) return;
      setP('Reading the recording…', 0);
      const buf = await (await fetch('/api/' + rp('audio'), { credentials: 'same-origin' })).arrayBuffer();
      const actx = new (window.AudioContext || window.webkitAudioContext)({ sampleRate: 16000 });
      const audio = await actx.decodeAudioData(buf);
      actx.close();
      const pcm = audio.getChannelData(0);
      const CH = 16000 * 300, total = pcm.length, segments = [];
      let detected = lang === 'auto' ? '' : lang;
      for (let off = 0; off < total; off += CH) {
        if (cancelled) return;
        setP(`Transcribing: ${Math.round(off / total * 100)}%  (${clockOf(off / 16)} of ${clockOf(total / 16)})`, off / total);
        const part = pcm.subarray(off, Math.min(total, off + CH));
        const opts = { return_timestamps: true, chunk_length_s: 30, stride_length_s: 5, task: 'transcribe' };
        if (lang === 'no') opts.language = 'norwegian'; else if (lang === 'en') opts.language = 'english';
        const res = await asr(part, opts);
        const base = off / 16;
        (res.chunks || [{ timestamp: [0, part.length / 16000], text: res.text }]).forEach(c => {
          const t = (c.text || '').trim(); if (!t || /^\[.*\]$/.test(t)) return;
          const [a, b] = c.timestamp || [0, null];
          segments.push({ start: Math.round(base + (a || 0) * 1000), end: Math.round(base + ((b == null ? a : b) || 0) * 1000), text: t });
        });
      }
      setP('Linking to your highlights on the tablet…', 1);
      await api(rp('transcript'), { method: 'POST', json: { segments, language: detected || 'auto', engine: 'Whisper in the browser (' + (gpu ? 'WebGPU' : 'CPU') + ')' } });
      close(); toast('Transcribed — saved on the tablet'); reload();
    } catch (e) {
      console.error(e);
      setP('Could not transcribe: ' + (e.message || e));
    }
  });
}

// ------------------------------------------------------------------ reader: info panel (left, like Zotero)

const INFO_ORDER = ['TITLE', 'SUBTITLE', '@AUTHOR', 'EDITOR', 'TRANSLATOR', 'JOURNAL', 'BOOKTITLE', 'PUBLISHER', 'PLACE', 'YEAR', 'EDITION',
  'VOLUME', 'ISSUE', 'PAGES', 'SERIES', 'LANGUAGE', 'DOI', 'ISBN', 'ISSN', 'URL', 'CITEKEY'];
const INFO_LABELS = { SUBTITLE: 'Subtitle', EDITOR: 'Editor(s)', TRANSLATOR: 'Translator', JOURNAL: 'Publication', BOOKTITLE: 'Book title', PUBLISHER: 'Publisher',
  PLACE: 'Place', YEAR: 'Date', EDITION: 'Edition', VOLUME: 'Volume', ISSUE: 'Issue', PAGES: 'Pages', SERIES: 'Series', LANGUAGE: 'Language', DOI: 'DOI', ISBN: 'ISBN', ISSN: 'ISSN', URL: 'URL', CITEKEY: 'Citation key' };
const INFO_TYPES = [['book', 'Book'], ['article', 'Journal article'], ['incollection', 'Book section'], ['inbook', 'Book chapter'], ['phdthesis', 'Thesis'], ['techreport', 'Report'], ['misc', 'Other']];

// ------------------------------------------------------------------ people (authors, editors, translators)

/** A stored or typed list of people: split at ; or new lines; a single entry also at "and", "&", "og", or at commas between full names. */
function splitPeople(raw) {
  const s = String(raw || '').trim();
  if (!s) return [];
  let parts = s.split(/\s*[;\n]\s*/);
  if (parts.length === 1) {
    if (/\s(?:and|&|og)\s/i.test(s)) parts = s.split(/\s*,?\s+(?:and|og)\s+|\s*&\s*/i);
    else if (s.includes(',')) { const c = s.split(/\s*,\s*/); if (c.length > 2 || c.every(x => x.trim().includes(' '))) parts = c; }
  }
  return parts.map(x => x.trim().replace(/^[,.]+|[,.]+$/g, '').trim()).filter(Boolean);
}
const joinPeople = list => { const seen = new Set(); return list.map(x => x.trim()).filter(x => { const k = x.toLowerCase(); if (!x || seen.has(k)) return false; seen.add(k); return true; }).join('; '); };

/**
 * An input for several people: one field per person, × to remove, ↑ to move up and "+ Add author".
 * Returns a hidden input whose value is "Name One; Name Two" (set it to refill the fields); the
 * fields are in `._widget`.
 */
function peopleInput(value, opts = {}) {
  const hidden = h('input', { type: 'hidden' });
  const box = h('div', { class: 'people' });
  let rows = splitPeople(value);
  if (!rows.length) rows = [''];
  const desc = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value');
  const sync = () => { desc.set.call(hidden, joinPeople(rows)); hidden.dispatchEvent(new Event('input')); };
  const draw = focusIdx => {
    let toFocus = null;
    clear(box);
    rows.forEach((name, i) => {
      const inp = h('input', { value: name, placeholder: i === 0 ? (opts.placeholder || 'Name Nameson') : 'Another person' });
      inp.addEventListener('input', () => {
        if (/[;\n]/.test(inp.value)) { const more = splitPeople(inp.value); rows.splice(i, 1, ...(more.length ? more : [''])); sync(); draw(i + more.length - 1); return; }
        rows[i] = inp.value; sync();
      });
      inp.addEventListener('keydown', e => { if (e.key === 'Enter' && opts.enterAdds !== false) { e.preventDefault(); rows.splice(i + 1, 0, ''); draw(i + 1); } });
      box.append(h('div', { class: 'people-row' }, inp,
        i > 0 ? h('button', { class: 'btn quiet people-x', type: 'button', title: 'Move up', onclick: () => { [rows[i - 1], rows[i]] = [rows[i], rows[i - 1]]; sync(); draw(i - 1); } }, '↑') : null,
        h('button', { class: 'btn quiet people-x', type: 'button', title: 'Remove', onclick: () => { rows.splice(i, 1); if (!rows.length) rows = ['']; sync(); draw(Math.max(0, i - 1)); } }, '×')));
      if (i === focusIdx) toFocus = inp;
    });
    box.append(h('button', { class: 'btn people-add', type: 'button', onclick: () => { rows.push(''); draw(rows.length - 1); } }, '+ ' + (opts.add || 'Add author')));
    if (toFocus) { if (toFocus.isConnected) toFocus.focus(); else setTimeout(() => toFocus.focus(), 0); }
  };
  Object.defineProperty(hidden, 'value', { get: () => desc.get.call(hidden), set: v => { rows = splitPeople(v); if (!rows.length) rows = ['']; desc.set.call(hidden, joinPeople(rows)); draw(); } });
  desc.set.call(hidden, joinPeople(rows));
  draw();
  hidden._widget = box;
  hidden.classList.add('people-value');
  // Marks (just filled) show on the fields.
  hidden.classList.add = (...c) => box.classList.add(...c);
  hidden.classList.remove = (...c) => box.classList.remove(...c);
  return hidden;
}

function infoPanel(ctx) {
  const box = h('div', { class: 'info' });
  const open = Object.assign({ zotero: true }, JSON.parse(localGet('ml.infoOpen', '{"info":true,"abstract":true,"tags":true,"cite":true,"chapter":true,"file":false}')));
  const sec = (key, title, body, extra) => {
    const content = h('div', { class: 'info-body', hidden: !open[key] });
    const head = h('button', { class: 'info-head', onclick: () => { open[key] = content.hidden; content.hidden = !content.hidden; head.classList.toggle('closed', content.hidden); localSet('ml.infoOpen', JSON.stringify(open)); } },
      h('span', null, title), extra || null, h('span', { class: 'chev' }, '⌃'));
    head.classList.toggle('closed', !open[key]);
    content.append(...[].concat(body).filter(Boolean));
    return h('section', { class: 'info-sec' }, head, content);
  };
  const reload = async () => { try { const fresh = await api(`doc/${ctx.d.id}`); Object.assign(ctx.d, fresh); draw(); } catch (e) { fail(e); } };
  ctx.reloadInfo = reload;
  const saveDoc = async patch => { await api(`doc/${ctx.d.id}`, { method: 'PATCH', json: patch }); toast('Saved'); await reload(); };
  const saveBib = async patch => { await api(`doc/${ctx.d.id}/bib`, { method: 'PUT', json: patch }); toast('Saved'); await reload(); };

  /** A Zotero-style row: label left, value right; click the value to edit it. */
  const row = (label, value, onSave, opts = {}) => {
    const val = h('div', { class: 'info-val' + (value ? '' : ' empty'), tabindex: onSave ? 0 : -1, title: onSave ? 'Click to edit' : '' });
    const show = () => { clear(val).append(value ? (opts.link ? h('a', { href: opts.link(value), target: '_blank', rel: 'noopener' }, value) : value) : ''); };
    show();
    if (onSave) {
      const edit = () => {
        if (val.querySelector('input,textarea,select')) return;
        const inp = opts.long ? h('textarea', { rows: opts.rows || 3 }) : h('input', { type: 'text' });
        inp.value = value || '';
        clear(val).append(inp); inp.focus(); inp.select && inp.select();
        let done = false;
        const finish = async ok => {
          if (done) return; done = true;
          const v = inp.value.trim();
          if (!ok || v === (value || '').trim()) { show(); return; }
          val.classList.add('saving');
          try { await onSave(v); } catch (e) { fail(e); show(); }
          val.classList.remove('saving');
        };
        inp.addEventListener('keydown', e => { if (e.key === 'Enter' && (!opts.long || e.ctrlKey || e.metaKey)) { e.preventDefault(); finish(true); } else if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); finish(false); } });
        inp.addEventListener('blur', () => finish(true));
      };
      val.addEventListener('click', e => { if (e.target.tagName !== 'A') edit(); });
      val.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); edit(); } });
    }
    return h('div', { class: 'info-row' }, h('div', { class: 'info-lab' }, label), val);
  };

  /** Several people in the panel: each a line with ×; "+ Add" for another; click a name to change it. */
  const peopleRow = (label, value, onSave, addLabel) => {
    const val = h('div', { class: 'info-val info-people' });
    let list = splitPeople(value);
    const save = async next => { val.classList.add('saving'); try { await onSave(joinPeople(next)); } catch (e) { fail(e); draw(); } val.classList.remove('saving'); };
    const editor = (initial, onDone) => {
      const inp = h('input', { type: 'text', value: initial || '', placeholder: 'Name Nameson' });
      let done = false;
      const finish = ok => { if (done) return; done = true; onDone(ok ? inp.value.trim() : null); };
      inp.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); finish(true); } else if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); finish(false); } });
      inp.addEventListener('blur', () => finish(true));
      setTimeout(() => { if (document.activeElement !== inp) { inp.focus(); inp.select(); } }, 0);
      return inp;
    };
    const draw = () => {
      clear(val);
      list.forEach((name, i) => {
        const nm = h('span', { class: 'person-name', tabindex: 0, title: 'Click to edit' }, name);
        const line = h('div', { class: 'person' }, nm,
          h('button', { class: 'person-x', title: 'Remove ' + name, onclick: () => save(list.filter((_, k) => k !== i)) }, '×'));
        const edit = () => { const ed = editor(name, v => {
          if (v === null || v === name) { draw(); return; }
          const next = list.slice(); next.splice(i, 1, ...splitPeople(v)); save(next);
        }); line.replaceWith(h('div', { class: 'person' }, ed)); ed.focus(); ed.select(); };
        nm.addEventListener('click', edit);
        nm.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); edit(); } });
        val.append(line);
      });
      const add = h('button', { class: 'person-add', title: addLabel }, '+ ' + addLabel);
      add.addEventListener('click', () => { const ed = editor('', v => { if (!v) { draw(); return; } save(list.concat(splitPeople(v))); }); add.replaceWith(h('div', { class: 'person' }, ed)); ed.focus(); });
      val.append(add);
    };
    draw();
    return h('div', { class: 'info-row' }, h('div', { class: 'info-lab' }, label), val);
  };

  function chapterNow() {
    const d = ctx.d;
    if (!d.chapters || !ctx.place) return null;
    const p = ctx.place();
    const at = p.page || p.pos || 0;
    const list = d.chapters.filter(c => c.kind === 'chapter');
    return list.filter(c => c.startPage <= at && (!c.endPage || at <= c.endPage)).pop() || null;
  }

  function draw() {
    const d = ctx.d, bib = d.bib || { fields: {}, labels: {} }, f = bib.fields || {}, L = bib.labels || {};
    const isArticle = d.category === 'ARTICLE';
    // Item type
    const typeSel = h('select', { class: 'info-type' }, INFO_TYPES.map(([v, l]) => h('option', { value: v }, l)));
    typeSel.value = bib.entryType || (isArticle ? 'article' : 'book');
    typeSel.addEventListener('change', () => saveBib({ _type: typeSel.value }).catch(fail));
    const shelf = h('div', { class: 'row', style: { gap: '4px' } }, [['BOOK', 'Book'], ['ARTICLE', 'Article']].concat(isDispatch(d) ? [['DISPATCH', 'Dispatch']] : []).map(([v, l]) =>
      h('button', { class: 'chip' + (d.category === v ? ' on' : ''), onclick: () => { if (d.category !== v) saveDoc({ category: v }).catch(fail); } }, l)));
    const rows = [h('div', { class: 'info-row' }, h('div', { class: 'info-lab' }, 'Item type'), h('div', { class: 'info-val' }, typeSel)),
      h('div', { class: 'info-row' }, h('div', { class: 'info-lab' }, 'Shelf'), h('div', { class: 'info-val' }, shelf))];
    INFO_ORDER.forEach(k => {
      if (k === 'TITLE') { rows.push(row('Title', d.title, v => saveDoc({ title: v }), { long: true, rows: 2 })); return; }
      if (k === '@AUTHOR') {
        rows.push(peopleRow(d.folder ? 'Editor(s)' : 'Author(s)', d.author, v => saveDoc({ author: v }), d.folder ? 'Add editor' : 'Add author'));
        return;
      }
      if (isArticle && k === 'BOOKTITLE' && !f[k]) return;
      if (!isArticle && (k === 'JOURNAL' || k === 'ISSUE') && !f[k]) return;
      if ((k === 'EDITOR' && !d.folder) || k === 'TRANSLATOR') { rows.push(peopleRow(k === 'EDITOR' ? 'Editor(s)' : 'Translator(s)', f[k] || '', v => saveBib({ [k]: v }), k === 'EDITOR' ? 'Add editor' : 'Add translator')); return; }
      const label = INFO_LABELS[k] ? (k === 'JOURNAL' && !isArticle ? 'Container' : INFO_LABELS[k]) : (L[k] || k);
      rows.push(row(label, f[k] || '', v => saveBib({ [k]: v }), {
        link: k === 'DOI' ? v => 'https://doi.org/' + v.replace(/^https?:\/\/(dx\.)?doi\.org\//, '') : k === 'URL' ? v => v : null
      }));
    });
    rows.push(row('Added', fmtDate(d.dateAdded)), row('Last read', fmtDate(d.lastRead)));
    const tools = h('div', { class: 'row', style: { margin: '8px 0 2px', gap: '4px' } },
      h('button', { class: 'btn', onclick: async () => { try { editAll(await api(`doc/${d.id}`), 'lookup'); } catch (e) { fail(e); } } }, 'Look up details'),
      h('button', { class: 'btn quiet', onclick: async () => { try { editAll(await api(`doc/${d.id}`)); } catch (e) { fail(e); } } }, 'Edit all…'));

    // Abstract
    const abs = row('', d.summary, v => saveDoc({ summary: v }), { long: true, rows: 8 });
    abs.classList.add('info-abstract');
    // Tags
    const tagBox = h('div');
    const tagList = splitTags(d.tags);
    const drawTags = () => {
      clear(tagBox);
      const chips = h('div', { class: 'tags', style: { margin: '0 0 6px' } }, tagList.map(t => h('span', { class: 'tag' }, '#' + t,
        h('button', { class: 'tag-x', title: 'Remove', onclick: () => saveDoc({ tags: tagList.filter(x => x !== t).join(', ') }).catch(fail) }, '×'))));
      const add = h('input', { placeholder: 'Add a tag and press Enter' });
      add.addEventListener('keydown', e => {
        if (e.key !== 'Enter' || !add.value.trim()) return;
        const more = splitTags(add.value).filter(t => !tagList.some(x => x.toLowerCase() === t.toLowerCase()));
        saveDoc({ tags: tagList.concat(more).join(', ') }).catch(fail);
      });
      tagBox.append(tagList.length ? chips : h('div', { class: 'muted', style: { fontSize: '12px', marginBottom: '6px' } }, 'No tags yet.'), add);
    };
    drawTags();
    // Citation
    const citeBox = h('div');
    let style = bib.defaultStyle || 'CHICAGO_AUTHOR_DATE';
    const drawCite = () => clear(citeBox).append(citeBlock(bib, style));
    drawCite();
    // Chapter (edited volumes)
    const chBox = h('div');
    const drawChapter = () => {
      clear(chBox);
      const c = chapterNow();
      if (!c) { chBox.append(h('div', { class: 'muted', style: { fontSize: '12px' } }, 'Not inside a chapter of the chapter list.')); return; }
      chBox.append(...[
        h('div', { class: 'info-row' }, h('div', { class: 'info-lab' }, 'Chapter'), h('div', { class: 'info-val' }, [c.number, c.title].filter(Boolean).join('. '))),
        h('div', { class: 'info-row' }, h('div', { class: 'info-lab' }, 'Author(s)'), h('div', { class: 'info-val' + (c.authors ? '' : ' unknown') }, c.authors ? c.authors.split(';').map(s => s.trim()).join(', ') : 'Unknown author')),
        c.printedPages ? h('div', { class: 'info-row' }, h('div', { class: 'info-lab' }, 'Pages'), h('div', { class: 'info-val' }, c.printedPages)) : null,
        c.tags ? h('div', { class: 'info-row' }, h('div', { class: 'info-lab' }, 'Tags'), h('div', { class: 'info-val' }, splitTags(c.tags).map(t => '#' + t).join(' '))) : null,
        c.abstract ? h('div', { class: 'info-row' }, h('div', { class: 'info-lab' }, 'Abstract'), h('div', { class: 'info-val' }, c.abstract)) : null,
        h('div', { class: 'row', style: { marginTop: '6px', gap: '4px' } },
          h('button', { class: 'btn', onclick: () => citeChapter(d, c) }, 'Cite this chapter'),
          chapterExportMenu(d, c)),
        h('div', { class: 'muted', style: { fontSize: '11px', marginTop: '6px' } }, 'To change it, select text in the book and use Set as ▸ This chapter.')].filter(Boolean));
      chBox.dataset.key = c.index;
    };
    if (d.editedVolume && d.chapters) drawChapter();
    // File
    const fileRows = [
      row('File type', d.fileType), row('Size', fmtSize(d.size)), row(isEpub(d) ? 'Positions' : 'Pages', String(d.totalPages || '')),
      row('Notes', String((ctx.notes || []).length)), d.citekey ? row('Citation key', d.citekey) : null].filter(Boolean);

    clear(box).append(
      h('div', { class: 'info-title' }, d.title),
      sec('info', 'Info', [...rows, tools]),
      sec('abstract', 'Abstract', abs),
      sec('tags', 'Tags', tagBox, h('span', { class: 'info-count' }, tagList.length || '')),
      sec('cite', 'Citation', citeBox, styleSelect(bib, v => { style = v; drawCite(); })),
      sec('zotero', 'Zotero', zoteroInfoSection(ctx, (() => { const c = d.editedVolume && d.chapters ? chapterNow() : null; return c ? c.index : null; })())),
      d.editedVolume && d.chapters ? sec('chapter', 'Chapter', chBox) : null,
      sec('file', 'File', fileRows));
    box._drawChapter = d.editedVolume && d.chapters ? () => { const c = chapterNow(); if (!c || String(c.index) !== chBox.dataset.key) drawChapter(); } : null;
  }
  draw();
  // Keep the chapter section in step with where you are.
  const t = setInterval(() => { if (!box.isConnected) { clearInterval(t); return; } if (box._drawChapter) box._drawChapter(); }, 2000);
  return box;
}

// ------------------------------------------------------------------ right-click menus

let cmRoot = null;
function closeCtxMenu() { const r = cmRoot; cmRoot = null; if (r) r.remove(); }
['mousedown', 'wheel', 'blur', 'resize', 'hashchange'].forEach(ev => window.addEventListener(ev, e => {
  if (!cmRoot) return;
  if (ev === 'blur' && e.target !== window) return;
  if ((ev === 'mousedown' || ev === 'wheel') && cmRoot.contains(e.target)) return;
  closeCtxMenu();
}, true));
document.addEventListener('keydown', e => { if (e.key === 'Escape' && cmRoot) { e.stopPropagation(); closeCtxMenu(); } }, true);

/** Shows a menu at (x, y). Items: { label, hint, fn, sub (array or async function), color, danger, disabled } or '-'. */
function openCtxMenu(x, y, items) {
  closeCtxMenu();
  cmRoot = h('div', { class: 'ctxm-root', oncontextmenu: e => e.preventDefault() });
  document.body.append(cmRoot);
  const first = cmMenu(items, 0);
  cmRoot.append(first);
  cmPlace(first, x, y, null);
}

function cmPlace(m, x, y, fromRect) {
  const vw = window.innerWidth, vh = window.innerHeight, r = m.getBoundingClientRect();
  let left = x, top = y;
  if (fromRect) { left = fromRect.right - 2; top = fromRect.top - 4; if (left + r.width > vw - 4) left = Math.max(4, fromRect.left - r.width + 2); }
  else if (left + r.width > vw - 4) left = Math.max(4, vw - r.width - 4);
  if (top + r.height > vh - 4) top = Math.max(4, vh - r.height - 4);
  m.style.left = left + 'px'; m.style.top = top + 'px';
}

function cmMenu(items, level) {
  const m = h('div', { class: 'ctxm', 'data-level': level, role: 'menu' });
  const closeDeeper = () => [...cmRoot.querySelectorAll('.ctxm')].forEach(x => { if (+x.dataset.level > level) x.remove(); });
  const list = (items || []).filter(Boolean);
  if (!list.filter(x => x !== '-').length) list.splice(0, list.length, { label: 'Nothing here', disabled: true });
  list.forEach(it => {
    if (it === '-') { m.append(h('div', { class: 'ctxm-sep' })); return; }
    const b = h('button', { class: 'ctxm-item' + (it.danger ? ' danger' : '') + (it.sub ? ' has-sub' : ''), disabled: !!it.disabled, role: 'menuitem' },
      it.color ? h('i', { class: 'ctxm-sw', style: { background: it.color } }) : null,
      h('span', { class: 'ctxm-l' }, it.label),
      it.hint ? h('span', { class: 'ctxm-h' }, it.hint) : null,
      it.sub ? h('span', { class: 'ctxm-arrow' }, '▸') : null);
    let timer = 0;
    const openSub = async () => {
      closeDeeper();
      [...m.querySelectorAll('.ctxm-item.open')].forEach(x => x.classList.remove('open'));
      b.classList.add('open');
      const sm = cmMenu(Array.isArray(it.sub) ? it.sub : [{ label: 'Loading…', disabled: true }], level + 1);
      cmRoot.append(sm); cmPlace(sm, 0, 0, b.getBoundingClientRect());
      if (typeof it.sub === 'function') {
        let list;
        try { list = await it.sub(); } catch (e) { list = [{ label: e.message || String(e), disabled: true }]; }
        if (!sm.isConnected) return;
        const fresh = cmMenu(list && list.length ? list : [{ label: 'Nothing here', disabled: true }], level + 1);
        sm.replaceWith(fresh); cmPlace(fresh, 0, 0, b.getBoundingClientRect());
      }
    };
    if (it.sub) {
      b.addEventListener('mouseenter', () => { clearTimeout(timer); timer = setTimeout(openSub, 120); });
      b.addEventListener('mouseleave', () => clearTimeout(timer));
      b.addEventListener('click', e => { e.stopPropagation(); openSub(); });
    } else {
      b.addEventListener('mouseenter', () => { closeDeeper(); [...m.querySelectorAll('.ctxm-item.open')].forEach(x => x.classList.remove('open')); });
      b.addEventListener('click', () => { closeCtxMenu(); if (it.fn) it.fn(); });
    }
    m.append(b);
  });
  return m;
}

function onContext(el, build) {
  el.addEventListener('contextmenu', e => {
    const items = build(e);
    if (!items) return;
    e.preventDefault(); e.stopPropagation();
    openCtxMenu(e.clientX, e.clientY, items);
  });
}

/** In-text citation in the default style, with a page or location when known. */
function inTextFor(d, page) {
  const bib = (d && d.bib) || {};
  const st = (bib.styles || []).find(s => s.id === bib.defaultStyle) || (bib.styles || [])[0];
  let it = plainRef(st ? st.inText : '');
  if (!it || !page) return it;
  const p = String(page);
  const bare = p.replace(/^pp?\.\s*/, '');
  const id = st.id;
  const add = id === 'APA7' || id === 'HARVARD' ? (/[–-]/.test(bare) ? 'pp. ' : 'p. ') + bare : bare;
  if (id === 'CHICAGO_NOTES') return it.replace(/\.$/, '') + ', ' + add + '.';
  return /\)$/.test(it) ? it.replace(/\)$/, (id === 'MLA9' ? ' ' : ', ') + add + ')') : it + ', ' + add;
}

async function fullDoc(d) { return d.bib && d.highlightList ? d : api(`doc/${d.id}`); }

async function copyFromFile(path, what) {
  try {
    const r = await fetch('/api/' + path, { credentials: 'same-origin' });
    if (!r.ok) throw new Error('Error ' + r.status);
    copyText(await r.text(), what);
  } catch (e) { fail(e); }
}

// ----- library cards

function docMenu(d, onChanged) {
  const reload = onChanged || (() => route());
  const exportsFor = () => {
    const list = d.folder
      ? [['All chapters (.zip)', () => download(`doc/${d.id}/export/folder`, 'Exporting every chapter…')], ['BibTeX (.bib)', () => download(`doc/${d.id}/export/bib`, 'Preparing…')]]
      : EXPORTS.map(([k, label]) => [label, () => download(`doc/${d.id}/export/${k}`, 'Preparing ' + label.toLowerCase() + '…')]);
    const items = list.map(([label, fn]) => ({ label, fn }));
    if (!d.folder && !d.placeholder) items.push('-', { label: 'The book file', fn: () => download(`doc/${d.id}/file?download=1`, 'Downloading the book…') });
    if (isPdf(d)) items.push('-',
      { label: 'Clean text (.txt)', fn: () => download(`doc/${d.id}/export/clean-text`, 'Reading every page on the tablet…') },
      { label: 'Searchable PDF', fn: () => download(`doc/${d.id}/export/searchable-pdf`, 'Making a searchable PDF on the tablet…') });
    return items;
  };
  const copies = async () => {
    const f = await fullDoc(d);
    const bib = f.bib || {};
    const st = (bib.styles || []).find(s => s.id === bib.defaultStyle) || (bib.styles || [])[0] || {};
    return [
      st.inText ? { label: 'In-text citation', hint: plainRef(st.inText).slice(0, 34), fn: () => copyText(plainRef(st.inText), 'Citation copied') } : null,
      st.reference ? { label: 'Reference', hint: st.label, fn: () => copyText(plainRef(st.reference), 'Reference copied') } : null,
      f.citekey ? { label: 'Citation key', hint: f.citekey, fn: () => copyText(f.citekey, 'Citation key copied') } : null,
      f.overviewLink ? { label: 'Obsidian link', hint: f.overviewLink.slice(0, 34), fn: () => copyText(f.overviewLink, 'Link copied') } : null,
      '-',
      bib.bibtex ? { label: 'BibTeX', fn: () => copyText(bib.bibtex, 'BibTeX copied') } : null,
      bib.ris ? { label: 'RIS', fn: () => copyText(bib.ris, 'RIS copied') } : null,
      { label: 'Title', fn: () => copyText(f.title, 'Title copied') }
    ];
  };
  const withFull = fn => async () => { try { fn(await fullDoc(d)); } catch (e) { fail(e); } };
  const other = d.category === 'ARTICLE' ? ['BOOK', 'Books'] : ['ARTICLE', 'Articles'];
  if (isDispatch(d)) other[1] = 'Articles (keep it)';
  return [
    canRead(d) ? { label: d.progress > 0 ? 'Continue reading' : 'Read', fn: () => { location.hash = `#/read/${d.id}`; } } : null,
    { label: d.folder ? 'Open the folder book' : 'Open details', fn: () => { location.hash = `#/book/${d.id}`; } },
    // In the tabbed view: in a tab of its own, or in the other pane.
    EMBEDDED ? { label: 'Open in a new tab', fn: () => parent.postMessage({ ml: 'open', hash: canRead(d) ? `#/read/${d.id}` : `#/book/${d.id}` }, location.origin) } : null,
    EMBEDDED ? { label: 'Open to the side', fn: () => parent.postMessage({ ml: 'open', hash: canRead(d) ? `#/read/${d.id}` : `#/book/${d.id}`, side: true }, location.origin) } : null,
    '-',
    { label: 'Export', sub: exportsFor() },
    { label: 'Copy', sub: copies },
    '-',
    { label: 'Edit details…', fn: withFull(f => editAll(f)) },
    d.folder ? null : { label: 'Look up details…', hint: 'DOI · ISBN · title', fn: withFull(f => editAll(f, 'lookup')) },
    d.folder ? null : { label: 'Change cover…', fn: () => changeCover(d) },
    d.placeholder ? { label: 'Get the file from Zotero', fn: () => placeholderFetch(d, reload) } : null,
    d.placeholder ? { label: 'Add the file from this computer…', fn: () => placeholderUpload(d, reload) } : null,
    { label: 'Tags…', fn: () => editTags(d, reload) },
    { label: `Move to ${other[1]}`, fn: async () => {
      try { await api(`doc/${d.id}`, { method: 'PATCH', json: { category: other[0] } }); toast(`Moved to ${other[1]}`); reload(); } catch (e) { fail(e); }
    } },
    d.folder ? null : { label: d.inFolder ? 'Move to another folder book…' : 'Add to a folder book…', fn: () => addToFolderBook(d) },
    { label: d.pinned ? 'Unpin from widget' : 'Pin to widget', fn: async () => {
      try { const r = await api(`doc/${d.id}/pin`, { method: 'POST', json: { pinned: !d.pinned } }); d.pinned = r.pinned; toast(r.pinned ? 'Pinned to the widget' : 'Unpinned from the widget'); reload(); } catch (e) { fail(e); }
    } },
    '-',
    { label: 'Delete…', danger: true, fn: () => confirmBox(d.folder ? 'Delete this folder book?' : 'Delete this book?',
      d.folder ? `“${d.title}” is removed. Its chapters go back on the shelf.` : `“${d.title}” and its ${d.highlights || 0} notes will be removed from the tablet.`, 'Delete', async () => {
        try { await api(`doc/${d.id}`, { method: 'DELETE' }); toast('Deleted'); if (location.hash.startsWith('#/book/')) location.hash = '#/'; else reload(); } catch (e) { fail(e); }
      }) }
  ];
}

function editTags(d, onSaved) {
  modal((box, close) => {
    const g = tagInput(d.tags || '', false);
    const save = async () => {
      try { await api(`doc/${d.id}`, { method: 'PATCH', json: { tags: g.value } }); tagCache = null; close(); toast('Tags saved'); onSaved && onSaved(); } catch (e) { fail(e); }
    };
    box.append(h('h2', null, 'Tags'), h('div', { class: 'muted', style: { marginBottom: '8px' } }, d.title),
      h('div', { class: 'tagwrap' }, g._widget),
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: save }, 'Save')));
  });
}

// ----- notes

function noteMenu(n, d, onChanged, openIt) {
  const recolor = c => async () => {
    try { const r = await api(`highlight/${n.id}`, { method: 'PATCH', json: { colorHex: c } }); Object.assign(n, r); toast('Colour changed'); onChanged && onChanged(); } catch (e) { fail(e); }
  };
  return [
    openIt ? { label: 'Show in book', fn: openIt } : null,
    { label: 'Edit…', fn: () => editNote(n, onChanged) },
    { label: 'Change colour', sub: COLORS.map(([name, hex]) => ({ label: name, color: hex, hint: (n.colorHex || '').toUpperCase() === hex ? '✓' : '', fn: recolor(hex) })) },
    '-',
    { label: 'Add to person or concept…', fn: () => addToDialog(n, onChanged) },
    '-',
    { label: 'Copy quote', fn: () => copyText(n.highlightedText, 'Quote copied') },
    { label: 'Copy as Markdown', fn: () => copyFromFile(`doc/${n.documentId}/export/note?id=${n.id}`, 'Note copied as Markdown') },
    { label: 'Copy Obsidian link', hint: `[[${(n.title || '').slice(0, 24)}…]]`, fn: () => copyText(`[[${n.title}]]`, 'Link copied') },
    { label: 'Download .md', fn: () => download(`doc/${n.documentId}/export/note?id=${n.id}`, 'Preparing the note…') },
    '-',
    { label: 'Delete…', danger: true, fn: () => confirmBox('Delete this note?', n.title, 'Delete', async () => {
      try { await api(`highlight/${n.id}`, { method: 'DELETE' }); toast('Note deleted'); onChanged && onChanged(); } catch (e) { fail(e); }
    }) }
  ];
}

// ----- reader

/** "Set as ▸" grouped: this chapter, people, title, identifiers, publication, journal, tags. */
function setAsSub(ctx, sel, onDone) {
  return async () => {
    const pv = await api(`doc/${ctx.d.id}/set-as/preview`, { method: 'POST', json: Object.assign({ text: sel.text }, sel.loc || {}) });
    const f = Object.fromEntries((pv.fields || []).map(x => [x.key, x]));
    const g = pv.guess || {}, ch = pv.chapter;
    const short = v => v ? (v.length > 30 ? v.slice(0, 30) + '…' : v) : '';
    const pick = (target, label, value, current, opts = {}) => () => setAsConfirm(ctx, sel, pv, Object.assign({ target, label, value, current }, opts), onDone);
    const field = (k, opts) => f[k] ? { label: f[k].label, hint: short(f[k].value) || '—', fn: pick(k, f[k].label, f[k].value, f[k].current, opts) } : null;
    const groups = [];
    if (pv.isBook) groups.push({ label: 'This chapter', hint: ch ? short(ch.title) : '', sub: [
      { label: 'Chapter title', hint: short(g.title), fn: pick('chapter:title', 'Chapter title', g.title, ch && ch.title) },
      { label: 'Chapter author', hint: short(g.author), fn: pick('chapter:author', 'Chapter author(s)', g.author, ch && ch.authors, { adds: ch && ch.authorsAdd }) },
      { label: 'Chapter abstract', fn: pick('chapter:abstract', 'Chapter abstract', g.abstract, ch && ch.abstract, { long: true }) },
      { label: 'Chapter tags', hint: short((pv.tags || []).join(', ')), fn: pick('chapter:tags', 'Chapter tags', (pv.tags || []).join(', '), ch && ch.tags, { tags: true }) }] });
    groups.push({ label: 'People', sub: [
      { label: pv.isBook ? 'Author of the book' : 'Author', hint: short(g.author), fn: pick('author', pv.isBook ? 'Author of the book' : 'Author', g.author, pv.bookAuthor) },
      f.EDITOR ? { label: pv.isBook ? 'Book editor' : 'Editor', hint: short(f.EDITOR.value), fn: pick('EDITOR', pv.isBook ? 'Book editor(s)' : 'Editor(s)', f.EDITOR.value, f.EDITOR.current, { adds: true }) } : null,
      field('TRANSLATOR')] });
    groups.push({ label: 'Title', sub: [field('TITLE', { long: true }), field('SUBTITLE')] });
    groups.push({ label: 'Identifiers', sub: ['DOI', 'ISBN', 'ISSN', 'URL'].map(k => field(k)) });
    groups.push({ label: 'Publication', sub: ['YEAR', 'PUBLISHER', 'PLACE', 'EDITION', 'SERIES', 'LANGUAGE'].map(k => field(k)) });
    groups.push({ label: pv.isBook ? 'Container' : 'Journal', sub: (pv.isBook ? ['BOOKTITLE', 'VOLUME', 'PAGES'] : ['JOURNAL', 'VOLUME', 'ISSUE', 'PAGES']).map(k => field(k)) });
    groups.push('-',
      { label: pv.isBook ? 'Abstract of the book' : 'Abstract', fn: pick('abstract', 'Abstract', g.abstract, pv.bookAbstract, { long: true }) },
      { label: 'Tags', hint: short((pv.tags || []).join(', ')), fn: pick('tags', 'Tags of the book', (pv.tags || []).join(', '), pv.bookTags, { tags: true }) });
    return groups;
  };
}

function selectionMenu(ctx, sel, onDone) {
  const q = sel.text.trim();
  const word = q.split(/\s+/).length <= 3;
  const enc = encodeURIComponent(q.slice(0, 300));
  const web = url => () => window.open(url, '_blank', 'noopener');
  return [
    { label: 'Highlight', sub: COLORS.map(([name, hex]) => ({ label: name, color: hex, fn: async () => {
      localSet('ml.color', hex);
      try { await sel.save({ colorHex: hex }); toast('Highlighted'); onDone(); } catch (e) { fail(e); }
    } })) },
    { label: 'Add note…', fn: () => noteDialog(ctx, sel, localGet('ml.color', '#FFEB3B'), onDone) },
    { label: 'Add to person or concept…', fn: async () => {
      try { const r = await sel.save({ colorHex: localGet('ml.color', '#FFEB3B') }); onDone(); if (r && r.id) addToDialog(Object.assign({ documentId: ctx.d.id, highlightedText: sel.text }, r)); } catch (e) { fail(e); }
    } },
    '-',
    { label: 'Copy', fn: () => copyText(sel.text, 'Copied') },
    { label: 'Copy with citation', hint: inTextFor(ctx.d, sel.pageRef).slice(0, 30), fn: () => {
      const it = inTextFor(ctx.d, sel.pageRef);
      copyText(it ? `“${q}” ${it}` : `“${q}”`, 'Quote and citation copied');
    } },
    '-',
    { label: 'Set as', sub: setAsSub(ctx, sel, onDone) },
    { label: 'Look up', sub: [
      word ? { label: 'Dictionary', hint: q.slice(0, 20), fn: web(`https://www.google.com/search?q=define+${enc}`) } : null,
      { label: 'Wikipedia', fn: web(`https://en.wikipedia.org/w/index.php?search=${enc}`) },
      { label: 'Google Scholar', fn: web(`https://scholar.google.com/scholar?q=${enc}`) },
      { label: 'Web search', fn: web(`https://www.google.com/search?q=${enc}`) },
      { label: 'Translate', fn: web(`https://translate.google.com/?sl=auto&tl=en&text=${enc}`) }] }
  ];
}

function pageMenu(ctx) {
  const ro = readerOpen;
  const p = ctx.place ? ctx.place() : {};
  const pdf = ro && ro.kind === 'pdf';
  const items = [];
  if (pdf && p.page) {
    const name = ctx.d.sourceFile || ctx.d.fileName || 'book.pdf';
    const where = p.label ? `printed page ${p.label}` : `PDF page ${p.page}`;
    items.push({ label: 'Copy Obsidian link to this page', hint: where, fn: () => copyText(`[[${name}#page=${p.page}|${name}, ${where}]]`, 'Link copied') });
  }
  items.push({ label: 'Copy web link to this place', fn: () => copyText(location.origin + '/' + (pdf ? `#/read/${ctx.d.id}?page=${p.page}` : `#/read/${ctx.d.id}?pos=${p.pos || 1}`), 'Link copied') });
  items.push({ label: pdf ? 'Go to page…' : 'Go to position…', fn: () => goToDialog(ctx, pdf) });
  items.push('-');
  items.push({ label: 'Start a chapter here…', hint: p.chapter ? 'now: ' + p.chapter.slice(0, 22) : '', fn: () => startChapterDialog(ctx, p) });
  if (pdf) items.push({ label: 'Text & OCR for this page…', fn: () => { const b = document.querySelector('.rbar button[title^="Text & OCR"]'); if (b) setTimeout(() => b.click(), 0); else toast('Text tools are not available for this PDF.'); } });
  items.push('-');
  if (!pdf) items.push({ label: 'View', sub: RS_VIEWS.map(([id, label, , patch]) => ({ label, hint: rsView() === id ? '✓' : '', fn: () => setReaderSettings(patch) })) });
  items.push({ label: 'Reader settings', fn: () => { const b = document.querySelector('.rbar button[title^="Reading settings"]'); if (b) setTimeout(() => b.click(), 0); } });
  items.push({ label: 'Contents', fn: () => { const b = [...document.querySelectorAll('.rbar button')].find(x => x.textContent === 'Contents'); if (b) b.click(); } });
  return items;
}

function goToDialog(ctx, pdf) {
  modal((box, close) => {
    const inp = h('input', { type: 'number', min: 1, max: ctx.pageCount || '', placeholder: pdf ? 'PDF page' : 'Position' });
    const go = () => { const n = +inp.value; if (!n) return; close(); if (ctx.goToPage) ctx.goToPage(n); };
    inp.addEventListener('keydown', e => { if (e.key === 'Enter') go(); });
    box.append(h('h2', null, pdf ? 'Go to page' : 'Go to position'),
      h('label', { class: 'fields' }, h('span', { class: 'label' }, pdf ? `PDF page (1–${ctx.pageCount || '?'})` : `Position (1–${ctx.pageCount || '?'})`), inp),
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: go }, 'Go')));
  });
}

function startChapterDialog(ctx, p) {
  modal((box, close) => {
    const inp = h('input', { placeholder: 'e.g. 3 The Rule of Law' });
    const save = async () => {
      const value = inp.value.trim(); if (!value) { inp.focus(); return; }
      try {
        const r = await api(`doc/${ctx.d.id}/set-as`, { method: 'POST', json: Object.assign({ target: 'chapter:new', value, text: value }, p.loc || {}) });
        close(); toast(r.message || 'Saved');
      } catch (e) { fail(e); }
    };
    inp.addEventListener('keydown', e => { if (e.key === 'Enter') save(); });
    box.append(h('h2', null, 'Start a chapter here'),
      h('p', { class: 'muted', style: { marginTop: 0 } }, `The chapter begins ${p.page ? 'on PDF page ' + p.page : 'at this position'}. It is cited as a book section, with its own author and abstract.`),
      h('label', { class: 'fields' }, h('span', { class: 'label' }, 'Chapter title (a number in front is kept as its label)'), inp),
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: save }, 'Save')));
  });
}

/** Right-click inside the book: the selection's menu when the click is on selected text, otherwise the page's. */
function readerContext(ctx, e, inSelection) {
  if (inSelection && ctx.sel) return selectionMenu(ctx, ctx.sel, ctx.selDone);
  return pageMenu(ctx);
}

// ------------------------------------------------------------------ settings

/** The bin (Readmark/_to_delete on the tablet): deleted and replaced files, by book, to open, put back or delete for good. */
async function showTrash() {
  const app = clear(document.getElementById('app'));
  app.appendChild(header());
  const main = h('main', { class: 'trash' });
  app.appendChild(main);
  const q = h('input', { type: 'search', placeholder: 'Find a file or a book…' });
  const list = h('div', { class: 'trash-list' });
  let data = { items: [] };
  const url = (it, dl) => `/api/trash/file?rel=${encodeURIComponent(it.rel)}${dl ? '&download=1' : ''}`;
  const OPENS = ['pdf', 'txt', 'md', 'html', 'htm', 'json', 'png', 'jpg', 'jpeg', 'webp', 'gif', 'svg', 'mp3', 'm4a', 'm4b', 'ogg', 'oga', 'opus', 'wav', 'flac', 'mp4', 'webm'];
  const when = ms => { const d = new Date(ms); return isNaN(d) ? '' : d.toLocaleString(undefined, { year: 'numeric', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' }); };
  const act = async (fn, msg) => { try { await fn(); if (msg) toast(msg); await load(); } catch (e) { fail(e); } };
  const head = h('div', { class: 'trash-head' });
  function draw() {
    const term = q.value.trim().toLowerCase();
    const items = data.items.filter(it => !term || (it.name + ' ' + it.group).toLowerCase().includes(term));
    clear(head).append(
      h('div', null, h('h1', null, 'Deleted files'),
        h('p', { class: 'muted' }, data.items.length
          ? `${data.items.length} thing${data.items.length === 1 ? '' : 's'} · ${fmtSize(data.size || 0)} · removed and replaced files are kept here until you delete them for good.`
          : 'Nothing here. Removed and replaced files are kept here until you delete them for good.')),
      h('div', { class: 'row', style: { gap: '6px' } }, q,
        h('button', { class: 'btn', disabled: !data.items.length, onclick: () => confirmBox('Empty the bin?', `All ${data.items.length} thing${data.items.length === 1 ? '' : 's'} (${fmtSize(data.size || 0)}) are deleted from the tablet for good. This cannot be undone.`, 'Delete all for good',
          () => act(() => api('trash?all=1', { method: 'DELETE' }), 'The bin is empty')) }, 'Empty the bin')));
    clear(list);
    if (!items.length) { list.append(h('div', { class: 'muted', style: { padding: '24px 0' } }, data.items.length ? 'Nothing matches.' : '')); return; }
    const groups = new Map();
    items.forEach(it => { if (!groups.has(it.group)) groups.set(it.group, []); groups.get(it.group).push(it); });
    groups.forEach((its, g) => {
      list.append(h('section', { class: 'trash-group' }, h('h2', null, g === 'Writing' ? 'Writing (documents)' : g),
        ...its.map(it => {
          const ext = it.dir ? 'folder' : (it.ext || 'file');
          const acts = h('div', { class: 'trash-acts' });
          if (!it.dir && OPENS.includes(it.ext)) acts.append(h('a', { class: 'btn quiet', href: url(it), target: '_blank', rel: 'noopener' }, 'Open'));
          if (!it.dir) acts.append(h('a', { class: 'btn quiet', href: url(it, true) }, 'Download'));
          acts.append(
            h('button', { class: 'btn', title: it.from ? 'Back to ' + it.from : 'Back into its book’s folder', onclick: () => act(async () => { const r = await api('trash/restore', { method: 'POST', json: { rel: it.rel } }); toast(`Put back as “${r.name}”`, 3000); }) }, 'Put back'),
            h('button', { class: 'btn quiet', onclick: () => confirmBox('Delete for good?', `“${it.name}”${it.dir ? ` (a folder of ${it.files} files)` : ''} is deleted from the tablet. This cannot be undone.`, 'Delete for good',
              () => act(() => api('trash?rel=' + encodeURIComponent(it.rel), { method: 'DELETE' }), 'Deleted for good')) }, 'Delete for good'));
          return h('div', { class: 'trash-item' },
            h('span', { class: 'trash-kind mono' }, ext.toUpperCase().slice(0, 6)),
            h('div', { class: 'trash-what' }, h('b', null, it.name),
              h('div', { class: 'muted' }, [it.dir ? `folder · ${it.files} file${it.files === 1 ? '' : 's'}` : '', fmtSize(it.size), 'removed ' + when(it.deletedAt)].filter(Boolean).join(' · '))),
            acts);
        })));
    });
  }
  async function load() {
    try { data = await api('trash'); } catch (e) { fail(e); return; }
    draw();
  }
  q.addEventListener('input', draw);
  main.append(head, list);
  await load();
}

async function showSettings() {
  const app = clear(document.getElementById('app'));
  app.appendChild(header());
  const main = h('main', { class: 'settings' }, h('div', { class: 'loading', style: { position: 'static', height: '200px' } }, h('div', { class: 'spin' })));
  app.appendChild(main);
  let data;
  try { data = await api('settings'); } catch (e) { fail(e); return; }
  renderSettings(main, data);
}

/** Why the app closed on the tablet: Android's record of its last exits, and the error of each crash. */
function exitsSection() {
  const box = h('div');
  let report = '';
  const load = async () => {
    clear(box).append(h('div', { class: 'muted' }, 'Reading…'));
    let d; try { d = await api('diagnostics/exits'); } catch (e) { clear(box).append(h('div', { class: 'muted' }, e.message || String(e))); return; }
    const lines = [`Marginalia Lectoris ${d.app || ''}`];
    clear(box);
    if (d.exitsError) box.append(h('div', { class: 'muted' }, d.exitsError));
    const list = h('div', { class: 'exits' });
    (d.exits || []).forEach(x => {
      lines.push(`${x.time} · ${x.reason}${x.description ? ' · ' + x.description : ''} · ${x.memoryMB} MB${x.trace ? '\n' + x.trace : ''}`);
      list.append(h('div', { class: 'exit' }, h('b', null, x.time), ' ', h('span', null, x.reason),
        x.description ? h('div', { class: 'muted' }, x.description) : null, h('div', { class: 'muted' }, `${x.memoryMB} MB in use`),
        x.trace ? h('pre', { class: 'exit-trace' }, x.trace) : null));
    });
    if (!(d.exits || []).length) list.append(h('div', { class: 'muted' }, 'No exits recorded.'));
    box.append(h('h3', null, 'The last times the app closed'), list);
    if ((d.crashes || []).length) {
      box.append(h('h3', null, 'Errors saved at a crash'));
      d.crashes.forEach(c => { lines.push('\n--- ' + c.file + '\n' + c.text); box.append(h('pre', { class: 'exit-trace' }, c.text)); });
    } else box.append(h('div', { class: 'muted', style: { marginTop: '8px' } }, 'No crash errors saved yet (they are kept from this version on).'));
    report = lines.join('\n');
  };
  const copy = async () => {
    if (!report) await load();
    try { await navigator.clipboard.writeText(report); toast('Copied'); }
    catch (_) {
      // no clipboard (a page not served over https): show the text to copy by hand
      modal((mbox, close) => {
        const ta = h('textarea', { readonly: true, style: { width: '100%', height: '50vh', fontFamily: 'var(--mono)', fontSize: '11px' } }); ta.value = report;
        mbox.append(h('h2', null, 'Why the app closed'), h('p', { class: 'muted' }, 'Select all (Ctrl/⌘-A) and copy.'), ta, h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Close')));
        setTimeout(() => ta.select(), 50);
      });
    }
  };
  return h('section', { class: 'set-group', id: 'set-exits' }, h('h2', null, 'Why the app closed'),
    h('p', { class: 'muted' }, 'If the app quits on the tablet, this shows why: a crash, low memory, or freezing. Copy it and send it on, and the cause can be found.'),
    h('div', { class: 'row', style: { gap: '6px' } }, h('button', { class: 'btn', onclick: load }, 'Show'), h('button', { class: 'btn', onclick: copy }, 'Copy all')),
    box);
}

function settingsSlug(name) { return 'set-' + name.toLowerCase().replace(/[^a-z0-9]+/g, '-'); }

// Settings are pages: one section is shown at a time. On a narrow screen the list of pages comes
// first and a page has "← All settings"; on a wide one the list stays on the left. "Find a setting"
// searches every page at once.
let settingsPage = null; // the section id shown; null = the list of pages (narrow screens)
let settingsApply = null;
const settingsNarrowQuery = window.matchMedia('(max-width: 760px)');
settingsNarrowQuery.addEventListener('change', () => { if (settingsApply) settingsApply(); });

function renderSettings(main, data) {
  const y = window.scrollY;
  clear(main);
  const save = async patch => {
    try { const d = await api('settings', { method: 'PUT', json: patch }); toast('Saved on the tablet', 1400); return d; }
    catch (e) { fail(e); return null; }
  };
  const body = h('div', { class: 'set-body' });
  data.groups.forEach(g => {
    const sec = h('section', { class: 'set-group', id: settingsSlug(g.name) }, h('h2', null, g.name));
    if (g.name === 'AI') sec.appendChild(aiKeys(data, main));
    g.fields.forEach(f => sec.appendChild(settingRow(f, data, main, save)));
    body.appendChild(sec);
  });
  body.appendChild(coloursSettingsSection());
  body.appendChild(dictationSettingsSection());
  body.appendChild(latexSettingsSection());
  body.appendChild(notesExportSettingsSection());
  body.appendChild(searchSettingsSection());
  body.appendChild(zoteroSettingsSection());
  body.appendChild(gcalSettingsSection());
  body.appendChild(storageSection(data.info));
  body.appendChild(exitsSection());
  const sections = [...body.querySelectorAll(':scope > section')];
  if (settingsPage && !sections.some(s => s.id === settingsPage)) settingsPage = null;

  const find = h('input', { class: 'set-find', type: 'search', placeholder: 'Find a setting' });
  const layout = h('div', { class: 'set-layout' });
  const open = id => { settingsPage = id; find.value = ''; apply(); window.scrollTo(0, 0); };
  const links = sections.map(sec => h('a', { href: '#', 'data-id': sec.id, onclick: e => { e.preventDefault(); open(sec.id); } },
    sec.querySelector('h2') ? sec.querySelector('h2').textContent : sec.id));
  const nav = h('nav', { class: 'set-nav' }, links);
  const back = h('button', { class: 'btn set-back', onclick: () => { settingsPage = null; apply(); window.scrollTo(0, 0); } }, '← All settings');

  function apply() {
    const narrow = settingsNarrowQuery.matches;
    if (!narrow && !settingsPage) settingsPage = sections[0] && sections[0].id;
    const words = find.value.trim().toLowerCase().split(/\s+/).filter(Boolean);
    const searching = words.length > 0;
    const listOnly = narrow && !settingsPage && !searching;
    layout.classList.toggle('narrow', narrow);
    layout.classList.toggle('list-only', listOnly);
    layout.classList.toggle('searching', searching);
    back.hidden = !(narrow && settingsPage && !searching);
    links.forEach(a => a.classList.toggle('on', !searching && a.dataset.id === settingsPage));
    const hit = el => words.every(w => el.textContent.toLowerCase().includes(w));
    sections.forEach(sec => {
      const head = sec.querySelector('h2');
      const rows = [...sec.querySelectorAll('.set-row')];
      if (!searching) { sec.hidden = listOnly || sec.id !== settingsPage; rows.forEach(r => { r.hidden = false; }); return; }
      // Find a setting (as on the tablet): hides the rows, and then the sections, that do not match.
      if (head && hit(head)) { sec.hidden = false; rows.forEach(r => { r.hidden = false; }); return; }
      if (rows.length) { let any = false; rows.forEach(r => { r.hidden = !hit(r); any = any || !r.hidden; }); sec.hidden = !any; }
      else sec.hidden = !hit(sec);
    });
  }
  settingsApply = () => { if (main.contains(layout)) apply(); };
  find.oninput = apply;
  layout.append(nav, h('div', { class: 'set-page' }, back, body));
  main.append(h('div', { class: 'set-head' }, h('h1', null, 'Settings'),
    h('p', { class: 'muted' }, 'The same settings as on the tablet. Changes are saved there straight away.'), find), layout);
  apply();
  window.scrollTo(0, y);
}

function settingRow(f, data, main, save) {
  const after = d => { if (d) { data.groups = d.groups; data.keys = d.keys; } };
  let control;
  if (f.type === 'bool') {
    const cb = h('input', { type: 'checkbox' }); cb.checked = !!f.value;
    cb.addEventListener('change', async () => { const d = await save({ [f.key]: cb.checked }); if (d) renderSettings(main, d); });
    control = h('label', { class: 'set-switch' }, cb, h('span', null, f.value ? 'On' : 'Off'));
    cb.addEventListener('change', () => { control.querySelector('span').textContent = cb.checked ? 'On' : 'Off'; });
  } else if (f.type === 'choice') {
    control = f.options.length <= 4
      ? h('div', { class: 'row' }, f.options.map(o => h('button', {
          class: 'chip' + (String(f.value) === o.value ? ' on' : ''),
          onclick: async () => { const d = await save({ [f.key]: o.value }); if (d) renderSettings(main, d); }
        }, o.label)))
      : (() => {
          const sel = h('select', null, f.options.map(o => { const op = h('option', { value: o.value }, o.label); if (String(f.value) === o.value) op.selected = true; return op; }));
          sel.addEventListener('change', async () => { const d = await save({ [f.key]: sel.value }); if (d) renderSettings(main, d); });
          return sel;
        })();
  } else if (f.type === 'number') {
    const inp = h('input', { type: 'number', min: f.min, max: f.max, step: f.step, value: f.value, class: 'set-num' });
    inp.addEventListener('change', async () => { const d = await save({ [f.key]: Number(inp.value) }); after(d); if (d) { const nf = d.groups.flatMap(g => g.fields).find(x => x.key === f.key); if (nf) inp.value = nf.value; } });
    control = h('div', { class: 'row' }, inp, h('span', { class: 'muted mono', style: { fontSize: '11px' } }, `${f.min}–${f.max}`));
  } else {
    const inp = f.type === 'longtext' ? h('textarea', { rows: 3 }) : h('input', { type: 'text' });
    inp.value = f.value == null ? '' : f.value;
    let last = inp.value;
    inp.addEventListener('change', async () => { if (inp.value === last) return; const d = await save({ [f.key]: inp.value }); if (d) { last = inp.value; after(d); } });
    control = inp;
  }
  return h('div', { class: 'set-row' + (f.type === 'longtext' ? ' wide' : '') },
    h('div', { class: 'set-label' }, h('div', null, f.label), f.help ? h('div', { class: 'muted set-help' }, f.help) : null),
    h('div', { class: 'set-control' }, control));
}

function aiKeys(data, main) {
  const box = h('div', { class: 'set-keys' },
    h('div', { class: 'set-label' }, h('div', null, 'API keys'),
      h('div', { class: 'muted set-help' }, 'Stored encrypted on the tablet and never included in backups. Only the last four characters are shown here.')));
  data.keys.forEach(k => {
    const inp = h('input', { type: 'password', placeholder: k.saved ? 'Paste a new key to replace it' : 'Paste key', autocomplete: 'off', spellcheck: 'false' });
    const send = async key => {
      try { const d = await api('settings/ai-key', { method: 'POST', json: { provider: k.provider, key } }); toast(key ? 'Key saved on the tablet' : 'Key removed', 1600); renderSettings(main, d); }
      catch (e) { fail(e); }
    };
    inp.addEventListener('keydown', e => { if (e.key === 'Enter' && inp.value.trim()) send(inp.value.trim()); });
    box.appendChild(h('div', { class: 'set-key' },
      h('div', { class: 'set-key-name' }, k.label,
        h('div', { class: 'mono set-key-state' + (k.saved ? ' ok' : '') }, k.saved ? `Saved  ••••${k.last4 || ''}` : 'No key')),
      inp,
      h('button', { class: 'btn fill', onclick: () => { if (inp.value.trim()) send(inp.value.trim()); else toast('Paste a key first'); } }, 'Save'),
      k.saved ? h('button', { class: 'btn', onclick: () => confirmBox('Remove this key?', `The ${k.label} key is deleted from the tablet. AI features using ${k.label} stop working until you add a key again.`, 'Remove', () => send('')) }, 'Remove') : null));
  });
  return box;
}

function storageSection(info) {
  const when = ms => ms ? new Date(ms).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' }) : 'Never';
  return h('section', { class: 'set-group', id: 'set-storage' }, h('h2', null, 'Storage & backup'),
    h('div', { class: 'set-row' }, h('div', { class: 'set-label' }, h('div', null, 'Library folder'), h('div', { class: 'muted set-help' }, 'Change it on the tablet, where the folder can be checked.')),
      h('div', { class: 'set-control mono', style: { fontSize: '12px', wordBreak: 'break-all' } }, info.libraryFolder || '—')),
    h('div', { class: 'set-row' }, h('div', { class: 'set-label' }, h('div', null, 'Book folders last checked'), h('div', { class: 'muted set-help' }, 'Edits made to the notes and .ris/.bib files outside the app are read in.')),
      h('div', { class: 'set-control row' }, h('span', { class: 'mono', style: { fontSize: '12px' } }, when(info.lastFolderCheck)),
        h('button', { class: 'btn', onclick: async () => { try { await api('settings/check-folders', { method: 'POST' }); toast('Checking the folders…'); setTimeout(showSettings, 2500); } catch (e) { fail(e); } } }, 'Check now'))),
    h('div', { class: 'set-row' }, h('div', { class: 'set-label' }, h('div', null, 'Last backup'), h('div', { class: 'muted set-help' }, 'The automatic daily backup is set up on the tablet, which chooses where it is saved.')),
      h('div', { class: 'set-control mono', style: { fontSize: '12px' } }, `${when(info.lastBackup)} · Automatic: ${info.autoBackup ? 'on' : 'off'}`)),
    backupRows());
}

// ------------------------------------------------------------------ backup & restore from the browser

const fmtBytes = n => n >= 2 ** 30 ? (n / 2 ** 30).toFixed(1) + ' GB' : n >= 2 ** 20 ? Math.round(n / 2 ** 20) + ' MB' : Math.max(1, Math.round(n / 1024)) + ' KB';
const sleep = ms => new Promise(r => setTimeout(r, ms));

function backupRows() {
  const status = h('div', { class: 'mono', style: { fontSize: '12px', whiteSpace: 'pre-wrap' } });
  const bar = h('progress', { max: '1', style: { width: '100%', display: 'none' } });
  const say = (text, isError) => { status.textContent = text || ''; status.style.color = isError ? '#b91c1c' : ''; };
  const showBar = frac => { if (frac === null) { bar.style.display = 'none'; return; } bar.style.display = ''; if (frac < 0) bar.removeAttribute('value'); else bar.value = frac; };

  // Follows the tablet's job until it is finished; a restore ends with the tablet restarting.
  let watching = false;
  async function watch() {
    if (watching) return; watching = true;
    try {
      for (;;) {
        let st;
        try { st = await api('backup/status'); } catch (e) { if (e.status === 401) return; await sleep(2000); continue; }
        if (st.restarting) { say(`${(st.message || 'Restored.').replace(/ Restarting…$/, '')}\nThe tablet is restarting — this page reloads when it is back.`); showBar(-1); await waitForTablet(); return; }
        if (st.awaitingTablet) { say(`Confirm the ${st.awaitingTablet.mode === 'merge' ? 'merge' : 'restore'} on the tablet. It is waiting for you there.`); showBar(-1); }
        else if (st.running) { const p = st.progress; showBar(p && p.total > 0 ? p.done / p.total : -1); say(st.message); }
        else { showBar(null); if (st.message) say(st.message, st.error); return; }
        await sleep(1000);
      }
    } finally { watching = false; }
  }
  async function waitForTablet() {
    await sleep(4000);
    for (let i = 0; i < 120; i++) {
      try { const r = await fetch('/api/session', { credentials: 'same-origin' }); if (r.ok) { location.reload(); return; } } catch (_) {}
      await sleep(2000);
    }
    say('The tablet has not come back yet. Open the app on the tablet, then reload this page.', true);
  }

  // --- back up
  const enc = h('input', { type: 'checkbox' });
  const pw = h('input', { type: 'password', placeholder: 'Password (at least 8 characters)', autocomplete: 'new-password' });
  const pw2 = h('input', { type: 'password', placeholder: 'Repeat password', autocomplete: 'new-password' });
  const keys = h('input', { type: 'checkbox', disabled: true });
  const pwBox = h('div', { class: 'row', style: { gap: '8px', flexWrap: 'wrap', display: 'none' } }, pw, pw2);
  enc.addEventListener('change', () => { pwBox.style.display = enc.checked ? '' : 'none'; keys.disabled = !enc.checked; if (!enc.checked) keys.checked = false; });

  async function backup() {
    let password = '';
    if (enc.checked) {
      if (pw.value.length < 8) { toast('Use a password of at least 8 characters'); return; }
      if (pw.value !== pw2.value) { toast("The passwords don't match"); return; }
      password = pw.value;
    }
    // Ask where to save first (it needs the click); not every browser can save straight into a folder.
    let handle = null;
    if (window.showSaveFilePicker) {
      try { handle = await window.showSaveFilePicker({ suggestedName: 'Marginalia-Lectoris-backup.zip', types: [{ description: 'Marginalia Lectoris backup', accept: { 'application/zip': ['.zip'] } }] }); }
      catch (e) { if (e && e.name === 'AbortError') return; handle = null; }
    }
    let d;
    try { d = await api('backup/prepare', { method: 'POST', json: { password, includeKeys: keys.checked } }); }
    catch (e) { fail(e); return; }
    pw.value = ''; pw2.value = '';
    const url = '/api/backup/download?t=' + encodeURIComponent(d.token);
    if (handle) {
      say('Backing up…'); showBar(-1);
      const writable = await handle.createWritable();
      try {
        const r = await fetch(url, { credentials: 'same-origin' });
        if (!r.ok) { const t = await r.json().catch(() => ({})); throw new Error(t.error || ('Error ' + r.status)); }
        watch();
        await r.body.pipeTo(writable);
        await sleep(1200); // let the status catch up
        watch();
      } catch (e) { try { await writable.abort(); } catch (_) {} showBar(null); say('Backup failed: ' + (e.message || e), true); }
    } else {
      const a = h('a', { href: url, download: d.name, style: { display: 'none' } });
      document.body.appendChild(a); a.click(); a.remove();
      say('The backup is being made on the tablet and downloads as it goes. Keep this page open until it is done.');
      await sleep(1500);
      watch();
    }
  }

  // --- restore
  const file = h('input', { type: 'file', accept: '.zip,application/zip,application/octet-stream' });
  const rpw = h('input', { type: 'password', placeholder: 'Backup password', autocomplete: 'current-password', style: { display: 'none' } });
  const rkeys = h('input', { type: 'checkbox' }); rkeys.checked = true;
  const rmode = h('select', null,
    h('option', { value: 'replace' }, 'Replace the library with the backup'),
    h('option', { value: 'merge' }, 'Merge: add to the library, newest change wins'));
  const rkeysLabel = h('label', { class: 'row', style: { gap: '6px', display: 'none' } }, rkeys, 'Restore API keys, if the backup has them');
  let encrypted = false;
  file.addEventListener('change', async () => {
    const f = file.files && file.files[0];
    encrypted = false;
    if (f) { try { const b = new Uint8Array(await f.slice(0, 4).arrayBuffer()); encrypted = String.fromCharCode(...b) === 'MLBK'; } catch (_) {} }
    rpw.style.display = encrypted ? '' : 'none'; rkeysLabel.style.display = encrypted ? '' : 'none';
    if (f) say(`${f.name} · ${fmtBytes(f.size)}${encrypted ? ' · encrypted' : ''}`);
  });

  async function restore() {
    const f = file.files && file.files[0];
    if (!f) { toast('Choose a backup file first'); return; }
    if (encrypted && !rpw.value) { toast('Enter the backup password'); return; }
    const password = encrypted ? rpw.value : '';
    const mode = rmode.value;
    confirmBox(mode === 'merge' ? 'Merge this backup?' : 'Restore this backup?',
      `${f.name} (${fmtBytes(f.size)}) is uploaded to the tablet and ` +
      (mode === 'merge'
        ? 'combined with your library: where both have the same book or highlight, the one changed most recently is kept, and items deleted on either side stay deleted. Settings on the tablet stay as they are. '
        : 'replaces your current library, notes and settings. The backup is checked first; if anything goes wrong, the library is left as it was. ') +
      'You confirm it on the tablet before anything changes, and the app restarts afterwards.',
      'Upload', async () => {
        try {
          const start = await api('backup/upload', { method: 'POST', json: { name: f.name, size: f.size } });
          await uploadChunks(f, start.id, start.chunk);
          say('Checking the backup…'); showBar(-1);
          await api(`backup/upload/${start.id}/restore`, { method: 'POST', json: { password, restoreKeys: rkeys.checked, mode }, timeout: 180000 });
          rpw.value = '';
          watch();
        } catch (e) { showBar(null); say('Restore failed: ' + (e.message || e), true); }
      });
  }

  async function uploadChunks(f, id, chunk) {
    const hex = b => Array.from(new Uint8Array(b), x => x.toString(16).padStart(2, '0')).join('');
    let offset = 0, tries = 0;
    showBar(0);
    while (offset < f.size) {
      const buf = await f.slice(offset, Math.min(f.size, offset + chunk)).arrayBuffer();
      const sha = window.crypto && crypto.subtle ? hex(await crypto.subtle.digest('SHA-256', buf)) : '';
      try {
        const r = await fetch(`/api/backup/upload/${id}?offset=${offset}`, {
          method: 'PUT', credentials: 'same-origin', body: buf,
          headers: { 'X-Marginalia': '1', 'X-Sha256': sha, 'Content-Type': 'application/octet-stream' }
        });
        const t = await r.json().catch(() => ({}));
        if (!r.ok) throw new ApiError(r.status, t.error || ('Error ' + r.status));
        offset = t.received; tries = 0;
        showBar(offset / f.size);
        say(`Uploading… ${Math.floor(100 * offset / f.size)} % (${fmtBytes(offset)} of ${fmtBytes(f.size)})`);
      } catch (e) {
        if (e.status === 401 || e.status === 404 || ++tries > 8) throw e;
        say(`The connection dropped; trying again (${tries}/8)…`);
        await sleep(Math.min(30000, 1000 * 2 ** tries));
        try { offset = (await api(`backup/upload/${id}`)).received; } catch (_) {}
      }
    }
  }

  // Pick up a job that is already running (e.g. after reloading the page).
  api('backup/status').then(st => { if (st.running || st.awaitingTablet || st.restarting) watch(); }).catch(() => {});

  return [
    h('div', { class: 'set-row' },
      h('div', { class: 'set-label' }, h('div', null, 'Back up to this computer'),
        h('div', { class: 'muted set-help' }, 'Everything: books, notes, highlights, audiobooks, recordings, presentations and settings, as one .zip. With a password the backup is encrypted, and only then can it include API keys. The password is not saved; without it the backup cannot be opened.')),
      h('div', { class: 'set-control', style: { display: 'flex', flexDirection: 'column', gap: '8px', alignItems: 'flex-start' } },
        h('label', { class: 'row', style: { gap: '6px' } }, enc, 'Encrypt with a password'),
        pwBox,
        h('label', { class: 'row', style: { gap: '6px' } }, keys, 'Include API keys (encrypted backups only)'),
        h('button', { class: 'btn fill', onclick: backup }, 'Download backup'))),
    h('div', { class: 'set-row' },
      h('div', { class: 'set-label' }, h('div', null, 'Restore from a backup'),
        h('div', { class: 'muted set-help' }, 'Uploads the backup to the tablet in pieces (a dropped connection resumes). Replace makes the library exactly the backup; Merge adds the backup to it, keeping the most recently changed version of each item. Either must be confirmed on the tablet.')),
      h('div', { class: 'set-control', style: { display: 'flex', flexDirection: 'column', gap: '8px', alignItems: 'flex-start' } },
        file, rmode, rpw, rkeysLabel,
        h('button', { class: 'btn', onclick: restore }, 'Upload and restore'))),
    h('div', { class: 'set-row wide' }, bar, status)
  ];
}

// ------------------------------------------------------------------ library

async function loadLibrary() {
  const data = await api('library');
  state.device = data.device || state.device;
  state.docs = data.documents || [];
  return state.docs;
}

async function showLibrary() {
  const app = clear(document.getElementById('app'));
  app.appendChild(header());
  const main = h('main', { id: 'main' }, h('div', { class: 'loading', style: { position: 'static', height: '200px' } }, h('div', { class: 'spin' })));
  app.appendChild(main);
  try { await loadLibrary(); } catch (e) { fail(e); return; }
  clear(main);
  main.append(h('div', { class: 'toolbar', id: 'toolbar' }), h('div', { class: 'tagbar', id: 'tagbar' }), h('div', { id: 'shelf' }));
  renderShelf();
}

function filteredDocs() {
  let docs = state.docs.slice();
  if (state.tab === 'books') docs = docs.filter(d => d.category !== 'ARTICLE' && !isDispatch(d));
  if (state.tab === 'articles') docs = docs.filter(d => d.category === 'ARTICLE');
  if (state.tab === 'dispatches') docs = docs.filter(isDispatch);
  if (state.tab === 'all' && !state.query.trim()) docs = docs.filter(d => !isDispatch(d));
  if (state.tag) docs = docs.filter(d => splitTags(d.tags).some(t => t.toLowerCase() === state.tag.toLowerCase()));
  if (state.hidePh) docs = docs.filter(d => !d.placeholder);
  const q = norm(state.query.trim().replace(/^#/, ''));
  if (!q) docs = docs.filter(d => !d.inFolder);
  if (q) {
    const terms = q.split(/\s+/);
    docs = docs.filter(d => { const hay = norm([d.title, d.displayAuthor, d.author, d.tags, d.fileName].join(' ')); return terms.every(t => hay.includes(t)); });
  }
  const by = {
    recent: (a, b) => b.lastRead - a.lastRead,
    added: (a, b) => b.dateAdded - a.dateAdded,
    title: (a, b) => a.title.localeCompare(b.title),
    author: (a, b) => (a.displayAuthor || '').localeCompare(b.displayAuthor || '') || a.title.localeCompare(b.title),
    progress: (a, b) => b.progress - a.progress,
    notes: (a, b) => b.highlights - a.highlights,
  }[state.sort] || ((a, b) => b.lastRead - a.lastRead);
  return docs.sort(by);
}

function coverUrl(d) { return `/api/doc/${d.id}/cover?v=${d.coverVersion || 0}`; }

function coverImg(d, cls) {
  const img = h('img', { src: coverUrl(d), alt: '', loading: 'lazy', class: cls || null, draggable: 'false' });
  img.addEventListener('error', () => {
    const fb = h('div', { class: 'fallback' + (cls ? ' ' + cls : '') }, d.title);
    img.replaceWith(fb);
  });
  return img;
}

/** A shelf cover in its own proportions (tall or wide), standing on the shelf line like in the app. */
function coverFrame(d, ...extras) {
  const frame = h('div', { class: 'frame' });
  const setRatio = r => {
    if (!(r > 0.2 && r < 3)) r = 2 / 3;
    frame.style.setProperty('--r', r.toFixed(4));
    frame.classList.toggle('tall', r < 2 / 3);
  };
  setRatio(d.coverRatio || 2 / 3);
  const img = h('img', { src: coverUrl(d), alt: '', loading: 'lazy', draggable: 'false' });
  img.addEventListener('load', () => { if (img.naturalWidth && img.naturalHeight) setRatio(img.naturalWidth / img.naturalHeight); });
  img.addEventListener('error', () => { img.replaceWith(h('div', { class: 'fallback' }, d.title)); setRatio(2 / 3); });
  frame.append(img, ...extras.filter(Boolean));
  return h('div', { class: 'cover' }, frame);
}

/** Dragging a book out of the page saves its file (Chrome and Edge). */
function makeDraggable(el, d) {
  el.setAttribute('draggable', 'true');
  el.addEventListener('dragstart', e => {
    const url = `${location.origin}/api/doc/${d.id}/file?download=1`;
    const mime = isPdf(d) ? 'application/pdf' : isEpub(d) ? 'application/epub+zip' : 'application/octet-stream';
    try { e.dataTransfer.setData('DownloadURL', `${mime}:${d.fileName || d.title}:${url}`); } catch (_) {}
    e.dataTransfer.setData('text/uri-list', url);
    e.dataTransfer.effectAllowed = 'copy';
    dragOut = true;
  });
  el.addEventListener('dragend', () => { dragOut = false; });
}

// ------------------------------------------------------------------ cover

const COVER_MAX = 1600;
/** While the cover dialog is open: hands it an image dropped or pasted anywhere on the page. */
let coverTake = null;

function isImageFile(f) { return !!f && (/^image\//.test(f.type || '') || /\.(jpe?g|png|webp|gif|bmp|avif|heic)$/i.test(f.name || '')); }

function coverButton(d) {
  return h('button', { class: 'btn quiet covbtn', type: 'button', onclick: () => changeCover(d) }, 'Change cover…');
}

/** Any image (file, clipboard image or a drawn PDF page) as a JPEG of at most COVER_MAX px on its long side. */
async function coverBlob(src) {
  let pic = src;
  if (src instanceof Blob) {
    try { pic = await createImageBitmap(src, { imageOrientation: 'from-image' }); }
    catch (_) {
      pic = await new Promise((res, rej) => {
        const i = new Image();
        i.onload = () => res(i);
        i.onerror = () => rej(new Error('The browser cannot read this image. Try a JPEG or PNG.'));
        i.src = URL.createObjectURL(src);
      });
    }
  }
  const w = pic.naturalWidth || pic.width, ht = pic.naturalHeight || pic.height;
  if (!w || !ht) throw new Error('This image is empty.');
  const k = Math.min(1, COVER_MAX / Math.max(w, ht));
  const c = document.createElement('canvas');
  c.width = Math.max(1, Math.round(w * k)); c.height = Math.max(1, Math.round(ht * k));
  const g = c.getContext('2d');
  g.fillStyle = '#fff'; g.fillRect(0, 0, c.width, c.height);
  g.drawImage(pic, 0, 0, c.width, c.height);
  return new Promise((res, rej) => c.toBlob(b => b ? res(b) : rej(new Error('Could not prepare the image.')), 'image/jpeg', 0.9));
}

async function sendCover(id, blob) {
  let r;
  try {
    r = await fetch(`/api/doc/${id}/cover`, { method: 'POST', credentials: 'same-origin', headers: { 'X-Marginalia': '1', 'Content-Type': 'image/jpeg' }, body: blob });
  } catch (_) { throw new ApiError(0, 'The tablet is not answering. Is the app\'s server still switched on?'); }
  if (r.status === 401) { showLogin(); throw new ApiError(401, 'Please sign in.'); }
  const text = await r.text();
  let data = {};
  try { data = text ? JSON.parse(text) : {}; } catch (_) { data = { error: text }; }
  if (!r.ok) throw new ApiError(r.status, data.error || ('Error ' + r.status));
  return data;
}

function clipboardImage(e) {
  const items = [...((e.clipboardData && e.clipboardData.items) || [])];
  const it = items.find(i => i.kind === 'file' && /^image\//.test(i.type));
  return it ? it.getAsFile() : null;
}

/** Ctrl+V with an image on a book's page opens the cover dialog with it. */
document.addEventListener('paste', e => {
  const img = clipboardImage(e);
  if (!img) return;
  if (coverTake) { e.preventDefault(); coverTake(img); return; }
  const t = e.target;
  if (!state.currentDoc || readerOpen || document.querySelector('.scrim')) return;
  if (t && (t.closest && t.closest('input, textarea, [contenteditable]'))) return;
  e.preventDefault();
  changeCover(state.currentDoc, img);
});

/**
 * The cover dialog: drop, paste or choose an image, use a page of the PDF, or go back to the
 * original. Nothing changes on the tablet until Save (or Reset) is pressed.
 */
function changeCover(d, initial) {
  if (coverTake) return;
  const folder = !!d.folder;
  const sources = isPdf(d) ? [d] : (d.parts || []).filter(isPdf);
  let chosen = null, chosenUrl = null, busy = false;
  let pdf = null, pdfFor = null, pageNo = 1, renderSeq = 0;

  modal((box, close) => {
    const prev = h('img', { class: 'coverprev', src: coverUrl(d), alt: '' });
    prev.addEventListener('error', () => { prev.removeAttribute('src'); prev.alt = 'No cover yet'; });
    const status = h('div', { class: 'muted', style: { fontSize: '13px', minHeight: '18px' } }, 'Current cover');
    const save = h('button', { class: 'btn fill', disabled: true }, 'Save cover');

    const show = (blob, label) => {
      chosen = blob;
      if (chosenUrl) URL.revokeObjectURL(chosenUrl);
      chosenUrl = URL.createObjectURL(blob);
      prev.src = chosenUrl;
      status.textContent = `${label} · ${Math.round(blob.size / 1024)} KB — press Save cover to use it`;
      save.disabled = false;
    };
    const take = async (file, label) => {
      try { status.textContent = 'Preparing the image…'; show(await coverBlob(file), label || file.name || 'Pasted image'); }
      catch (e) { status.textContent = ''; fail(e); }
    };
    coverTake = f => take(f);

    // Drop zone: drop, paste or choose a file.
    const file = h('input', { type: 'file', accept: 'image/*', hidden: true });
    file.addEventListener('change', () => { if (file.files[0]) take(file.files[0]); file.value = ''; });
    const zone = h('div', { class: 'coverdrop', tabindex: '0' },
      h('div', null, h('b', null, 'Drop an image here'), ' or paste one with Ctrl+V (⌘V)'),
      h('button', { class: 'btn', type: 'button', onclick: () => file.click() }, 'Choose image…'), file);
    zone.addEventListener('dragover', e => { e.preventDefault(); zone.classList.add('over'); });
    zone.addEventListener('dragleave', () => zone.classList.remove('over'));
    zone.addEventListener('drop', e => {
      e.preventDefault(); e.stopPropagation(); zone.classList.remove('over');
      const f = [...e.dataTransfer.files].find(isImageFile);
      if (f) take(f); else toast('Drop an image file (JPEG, PNG, WebP…)');
    });

    // A page of the PDF (for a folder book: of one of its chapters).
    let pdfPanel = null;
    if (sources.length) {
      const pick = sources.length > 1
        ? h('select', null, sources.map((p, i) => h('option', { value: i }, `${p.number ? p.number + '. ' : ''}${p.title}`)))
        : null;
      const pageIn = h('input', { type: 'number', min: 1, value: 1, style: { width: '76px' } });
      const of = h('span', { class: 'muted' }, '');
      const usePage = async () => {
        const src = sources[pick ? +pick.value : 0];
        const seq = ++renderSeq;
        try {
          status.textContent = 'Opening the PDF…';
          if (pdfFor !== src.id) {
            if (pdf) { pdf.destroy(); pdf = null; }
            pdfjsLib.GlobalWorkerOptions.workerSrc = 'lib/pdf.worker.min.js';
            pdf = await pdfjsLib.getDocument({ url: `/api/doc/${src.id}/file`, withCredentials: true, rangeChunkSize: 65536, disableAutoFetch: true, disableStream: true }).promise;
            pdfFor = src.id;
          }
          pageNo = Math.min(Math.max(1, parseInt(pageIn.value, 10) || 1), pdf.numPages);
          pageIn.value = pageNo; pageIn.max = pdf.numPages; of.textContent = `of ${pdf.numPages}`;
          status.textContent = `Drawing page ${pageNo}…`;
          const page = await pdf.getPage(pageNo);
          const base = page.getViewport({ scale: 1 });
          const vp = page.getViewport({ scale: Math.min(4, COVER_MAX / Math.max(base.width, base.height)) });
          const c = document.createElement('canvas');
          c.width = Math.round(vp.width); c.height = Math.round(vp.height);
          const g = c.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, c.width, c.height);
          await page.render({ canvasContext: g, viewport: vp }).promise;
          if (seq !== renderSeq) return;
          show(await coverBlob(c), `Page ${pageNo}${pick ? ' of ' + src.title : ''}`);
        } catch (e) { if (seq === renderSeq) { status.textContent = ''; fail(e); } }
      };
      const step = k => { pageIn.value = Math.max(1, (parseInt(pageIn.value, 10) || 1) + k); usePage(); };
      pageIn.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); usePage(); } });
      if (pick) pick.addEventListener('change', () => { pageIn.value = 1; usePage(); });
      pdfPanel = h('div', { class: 'coverpdf' },
        h('div', { class: 'label' }, folder ? 'Or a page of a chapter' : 'Or a page of the PDF'),
        pick,
        h('div', { class: 'row', style: { alignItems: 'center' } },
          h('button', { class: 'btn', type: 'button', title: 'Previous page', onclick: () => step(-1) }, '‹'),
          h('span', null, 'Page'), pageIn, of,
          h('button', { class: 'btn', type: 'button', title: 'Next page', onclick: () => step(1) }, '›'),
          h('button', { class: 'btn', type: 'button', onclick: usePage }, 'Use this page')));
    }

    const finish = async (work, done) => {
      if (busy) return;
      busy = true; save.disabled = true; status.textContent = 'Saving on the tablet…';
      try { await work(); close(); toast(done); tagCache = null; route(); }
      catch (e) { status.textContent = ''; fail(e); busy = false; save.disabled = !chosen; }
    };
    save.addEventListener('click', () => { if (chosen) finish(() => sendCover(d.id, chosen), 'Cover changed'); });
    const reset = h('button', { class: 'btn quiet', type: 'button', onclick: () => {
      if (reset.dataset.sure !== '1') { reset.dataset.sure = '1'; reset.textContent = folder ? 'Press again: plain title cover' : 'Press again to reset'; return; }
      finish(() => api(`doc/${d.id}/cover`, { method: 'DELETE', timeout: 120000 }), 'Cover reset');
    } }, folder ? 'Reset to a plain title cover' : (isPdf(d) ? 'Reset to the first page' : 'Reset to the original'));

    box.classList.add('covermodal');
    box.append(
      h('h2', null, 'Change cover'),
      h('div', { class: 'coverwrap' },
        h('div', { class: 'coverside' }, prev),
        h('div', { class: 'covermain' }, zone, pdfPanel, status)),
      h('div', { class: 'foot' }, reset, h('span', { style: { flex: '1' } }), h('button', { class: 'btn', onclick: close }, 'Cancel'), save));
    if (initial) take(initial);
  }, () => {
    coverTake = null;
    renderSeq++;
    if (pdf) { try { pdf.destroy(); } catch (_) {} pdf = null; }
    if (chosenUrl) URL.revokeObjectURL(chosenUrl);
  });
}

function renderShelf() {
  const shelf = document.getElementById('shelf'); if (!shelf) return;
  const mainEl = document.getElementById('main'); if (mainEl) mainEl.classList.toggle('wide', state.view === 'table');
  const toolbar = document.getElementById('toolbar'), tagbar = document.getElementById('tagbar');
  const docs = filteredDocs();
  if (state.tab === 'dispatches') { renderDispatches(shelf, toolbar, tagbar, docs); return; }

  clear(toolbar).append(...[
    h('div', { class: 'label' }, `${docs.length} of ${state.docs.filter(d => !d.inFolder).length}`),
    h('button', { class: 'btn', onclick: () => newFolderBook() , title: 'One book made of several files, one per chapter' }, '+ New folder book'),
    h('button', { class: 'btn', onclick: () => newPhysicalBook(), title: 'A printed book on your shelf: its pages are photographed with the phone' }, '+ Physical book'),
    h('div', { class: 'spacer' }),
    h('span', { class: 'label' }, 'Sort'),
    (() => {
      const s = h('select', { style: { width: 'auto' } },
        [['recent', 'Last read'], ['added', 'Date added'], ['title', 'Title'], ['author', 'Author'], ['progress', 'Progress'], ['notes', 'Most notes']]
          .map(([v, l]) => h('option', { value: v, selected: state.sort === v }, l)));
      s.addEventListener('change', () => { state.sort = s.value; localSet('ml.sort', s.value); renderShelf(); });
      return s;
    })(),
    h('button', { class: 'chip' + (sel.selecting ? ' on' : ''), title: 'Tap items to select them (or Ctrl/⌘-click and Shift-click any time)', onclick: () => { sel.selecting = !sel.selecting; if (!sel.selecting) clearSelection(); renderShelf(); } }, sel.selecting ? 'Selecting…' : 'Select'),
    state.docs.some(d => d.placeholder) ? h('button', { class: 'chip' + (state.hidePh ? ' on' : ''), title: 'Zotero items in the library without a file', onclick: () => { state.hidePh = !state.hidePh; localSet('ml.hidePh', state.hidePh ? '1' : '0'); renderShelf(); } }, state.hidePh ? 'Placeholders hidden' : 'Hide placeholders') : null,
    h('button', { class: 'chip' + (state.view === 'grid' ? ' on' : ''), onclick: () => { state.view = 'grid'; localSet('ml.view', 'grid'); renderShelf(); } }, 'Covers'),
    h('button', { class: 'chip' + (state.view === 'list' ? ' on' : ''), onclick: () => { state.view = 'list'; localSet('ml.view', 'list'); renderShelf(); } }, 'List'),
    h('button', { class: 'chip' + (state.view === 'table' ? ' on' : ''), title: 'A table with columns and an item panel, as in Zotero', onclick: () => { state.view = 'table'; localSet('ml.view', 'table'); renderShelf(); } }, 'Details')
  ].filter(Boolean));

  const counts = {};
  state.docs.forEach(d => splitTags(d.tags).forEach(t => { const k = t.toLowerCase(); counts[k] = counts[k] || [t, 0]; counts[k][1]++; }));
  const tags = Object.values(counts).sort((a, b) => b[1] - a[1]);
  // The chosen tag comes first, so it shows on the one line too.
  const ci = tags.findIndex(([t]) => state.tag && t.toLowerCase() === state.tag.toLowerCase());
  if (ci > 0) tags.unshift(tags.splice(ci, 1)[0]);
  clear(tagbar);
  if (tags.length) {
    const open = localGet('ml.tagsOpen', '0') === '1';
    const wrap = h('div', { class: 'tagline' + (open ? '' : ' one') });
    wrap.append(h('button', { class: 'chip' + (state.tag ? '' : ' on'), onclick: () => { state.tag = ''; renderShelf(); } }, 'All tags'));
    tags.forEach(([t, n]) => wrap.append(h('button', { class: 'chip' + (state.tag.toLowerCase() === t.toLowerCase() ? ' on' : ''), onclick: () => { state.tag = t; renderShelf(); } }, `#${t} ${n}`)));
    const more = h('button', { class: 'chip tagmore', hidden: true, onclick: () => { localSet('ml.tagsOpen', open ? '0' : '1'); renderShelf(); } },
      open ? 'Show less ▴' : `Show all ${tags.length} tags ▾`);
    tagbar.append(wrap, more);
    // Only offer it when the tags do not fit on one line.
    requestAnimationFrame(() => {
      if (open) { wrap.classList.add('one'); const over = wrap.scrollHeight > wrap.clientHeight + 2; wrap.classList.remove('one'); more.hidden = !over; }
      else more.hidden = !(wrap.scrollHeight > wrap.clientHeight + 2);
    });
  }

  clear(shelf);
  if (!state.docs.length) {
    shelf.append(h('div', { class: 'empty' }, h('h2', null, 'The library is empty'), h('div', { class: 'muted' }, 'Drag PDF or EPUB files onto this page, or use “+ Add files”.')));
    return;
  }
  if (!docs.length) { shelf.append(h('div', { class: 'empty' }, h('h2', null, 'Nothing matches'), h('div', { class: 'muted' }, 'Try another search or tag.'))); return; }

  if (state.view === 'table') { renderDetailsTable(shelf, docs); return; }
  if (state.view === 'list') {
    const list = h('div', { class: 'list' });
    docs.forEach(d => {
      const row = h('div', { class: 'li' + (sel.ids.has(d.id) ? ' picked' : ''), 'data-pick': d.id, onclick: e => { if (selectionClick(e, d.id, docs.map(x => x.id))) return; location.hash = `#/book/${d.id}`; } },
        coverImg(d, 'ph'),
        h('div', { style: { minWidth: 0 } }, h('div', { class: 't' }, d.title), h('div', { class: 'muted', style: { fontSize: '13px' } }, d.displayAuthor || d.author)),
        h('div', { class: 'mono muted', style: { fontSize: '11px' } }, splitTags(d.tags).slice(0, 3).map(t => '#' + t).join(' ')),
        h('div', { class: 'mono', style: { fontSize: '12px' } }, `${pct(d.progress)}%`),
        h('div', { class: 'mono muted', style: { fontSize: '11px' } }, `${d.placeholder ? 'No file · Zotero' : d.fileType} · ${d.highlights} notes`));
      if (!d.placeholder) makeDraggable(row, d);
      onContext(row, () => docMenu(d, () => showLibrary()));
      list.append(row);
    });
    shelf.append(list);
    sel.order = docs.map(x => x.id);
    renderBulkBar();
    return;
  }
  const grid = h('div', { class: 'grid' });
  docs.forEach(d => {
    const card = h('div', { class: 'card' + (sel.ids.has(d.id) ? ' picked' : ''), 'data-pick': d.id, onclick: e => { if (selectionClick(e, d.id, docs.map(x => x.id))) return; location.hash = `#/book/${d.id}`; }, title: 'Open · Ctrl/⌘-click or Shift-click to select · drag to your desktop to save the file' },
      coverFrame(d, h('span', { class: 'badge' + (d.placeholder ? ' phbadge' : '') }, d.folder ? `FOLDER · ${d.partCount || 0}` : d.placeholder ? 'NO FILE · ZOTERO' : d.fileType), d.pinned ? h('span', { class: 'pin', title: 'Pinned to the widget' }, '◆') : null),
      h('div', { class: 'bar' }, h('i', { style: { width: pct(d.progress) + '%' } })),
      h('div', { class: 't' }, d.title),
      h('div', { class: 'a' }, d.displayAuthor || d.author || ' '),
      h('div', { class: 'm' }, d.placeholder ? `No file yet · ${d.highlights} note${d.highlights === 1 ? '' : 's'}` : `${pct(d.progress)}% · ${d.highlights} note${d.highlights === 1 ? '' : 's'}`));
    if (!d.placeholder) makeDraggable(card, d);
    onContext(card, () => docMenu(d, () => showLibrary()));
    grid.append(card);
  });
  shelf.append(grid);
  sel.order = docs.map(x => x.id);
  renderBulkBar();
}

// ------------------------------------------------------------------ book page

const EXPORTS = [
  ['bundle', 'Complete bundle (.zip)', 'Book file, every note, Notes on …, highlight.md, cover'],
  ['moc', 'Notes overview (.md)', 'The “Notes on …” map of content'],
  ['notes', 'All notes in one file (.md)', 'Obsidian note with every highlight'],
  ['vault', 'Obsidian vault (.zip)', 'One file per note plus the overview'],
  ['bib', 'BibTeX (.bib)', 'The bibliographic record'],
  ['ris', 'RIS (.ris)', 'For Zotero, EndNote, Mendeley'],
];

async function showBook(id) {
  const app = clear(document.getElementById('app'));
  state.tab = '';
  app.appendChild(header());
  const main = h('main', null, h('div', { class: 'loading', style: { position: 'static', height: '200px' } }, h('div', { class: 'spin' })));
  app.appendChild(main);
  let d;
  try { d = await api(`doc/${id}`); } catch (e) { fail(e); clear(main).append(h('div', { class: 'empty' }, h('h2', null, 'Not found'), h('a', { href: '#/' }, 'Back to the library'))); return; }
  clear(main);
  renderBook(main, d);
}

function renderBook(main, d) {
  state.currentDoc = d;
  if (d.folder) return renderFolder(main, d);
  const again = () => showBook(d.id);
  const exportMenu = menuButton('Export ▾', EXPORTS.map(([k, label, sub]) => [label, sub, () => download(`doc/${d.id}/export/${k}`, 'Preparing ' + label.toLowerCase() + '…')]));
  const tags = splitTags(d.tags);
  const left = h('div', null,
    h('div', { style: { cursor: canRead(d) ? 'pointer' : 'default' }, onclick: () => { if (canRead(d)) location.hash = `#/read/${d.id}`; } },
      (() => { const img = coverImg(d, 'bc'); makeDraggable(img, d); onContext(img, () => docMenu(d, () => showBook(d.id))); return img; })()),
    coverButton(d),
    h('div', { class: 'facts', style: { flexDirection: 'column', gap: '4px' } },
      d.placeholder ? h('span', null, 'No file yet · from Zotero') : h('span', null, `${d.fileType} · ${fmtSize(d.size)}`),
      d.placeholder ? h('span', null, catLabel(d)) : h('span', null, `${catLabel(d)} · ${d.totalPages} ${isEpub(d) ? 'positions' : 'pages'}`),
      h('span', null, `Added ${fmtDate(d.dateAdded)}`),
      d.placeholder ? null : h('span', null, `Last read ${fmtDate(d.lastRead)}`),
      d.search && d.search.state !== 'none' ? h('span', { title: 'Whether the text of this book can be searched yet' }, bookIndexText(d.search)) : null),
    bibFacts(d));

  const right = h('div', null,
    h('div', { class: 'label' }, catLabel(d), isDispatch(d) ? ' · ' + dispatchStatus(d) : '', d.editedVolume ? ' · Edited volume' : '',
      d.folderNav ? h('span', null, ' · Chapter ', d.folderNav.number, ' of ', h('a', { href: `#/book/${d.folderNav.id}` }, d.folderNav.title)) : null),
    h('h1', null, d.title),
    h('div', { class: 'by' }, d.displayAuthor || d.author || 'Unknown author'),
    tags.length ? h('div', { class: 'tags' }, tags.map(t => h('span', { class: 'tag' }, '#' + t))) : null,
    d.physical ? physicalBlock(d, again) : null,
    d.placeholder ? h('div', { class: 'phnote' }, h('b', null, 'Placeholder from Zotero. '),
      'The file is not on the tablet yet. Its details follow Zotero (changes there arrive when the Zotero tab is opened or refreshed), and what you change here is sent to Zotero. Notes and the Obsidian overview note work as for any book.') :
      d.zoteroSynced ? h('div', { class: 'muted', style: { fontSize: '12px', marginBottom: '8px' } }, 'Details kept in step with Zotero.') : null,
    h('div', { class: 'facts' },
      d.placeholder ? null : h('span', null, `${pct(d.progress)}% read`),
      d.chapter ? h('span', null, d.chapter) : null,
      h('span', null, `${d.highlights} note${d.highlights === 1 ? '' : 's'}`)),
    d.placeholder ? null : h('div', { class: 'bar', style: { height: '4px', background: 'var(--rule)', marginBottom: '16px' } }, h('i', { style: { display: 'block', height: '100%', background: 'var(--ink)', width: pct(d.progress) + '%' } })),
    h('div', { class: 'row' },
      d.placeholder ? h('button', { class: 'btn fill', onclick: () => placeholderFetch(d, again) }, 'Get the file from Zotero') : null,
      d.placeholder ? h('button', { class: 'btn', onclick: () => placeholderUpload(d, again) }, 'Add the file from this computer…') : null,
      d.placeholder ? h('button', { class: 'btn', onclick: () => placeholderNote(d, again) }, 'New note') : null,
      canRead(d) ? h('button', { class: 'btn fill', onclick: () => { location.hash = `#/read/${d.id}`; } }, d.progress > 0 ? 'Continue reading' : 'Read') : null,
      d.placeholder ? null : h('button', { class: 'btn', onclick: () => download(`doc/${d.id}/file?download=1`, 'Downloading the book…') }, 'Download file'),
      d.placeholder || d.folder ? null : h('button', { class: 'btn', title: 'Add another file to this item: another edition (EPUB, PDF), images, notes…', onclick: () => pickItemFiles(d, again) }, 'Add file…'),
      exportMenu,
      h('button', { class: 'btn', onclick: () => editAll(d) }, 'Edit details'),
      h('button', { class: 'btn', onclick: () => addToFolderBook(d) }, d.folderNav ? 'Move to another folder book…' : 'Add to a folder book…'),
      h('button', { class: 'btn', onclick: async () => {
        try { const r = await api(`doc/${d.id}/pin`, { method: 'POST', json: { pinned: !d.pinned } }); d.pinned = r.pinned; toast(r.pinned ? 'Pinned to the widget' : 'Unpinned from the widget'); renderBook(clear(main), d); } catch (e) { fail(e); }
      } }, d.pinned ? 'Unpin from widget' : 'Pin to widget'),
      h('button', { class: 'btn quiet', onclick: () => confirmBox('Delete this book?', `“${d.title}” and its ${d.highlights} notes will be removed from the tablet.`, 'Delete', async () => {
        try { await api(`doc/${d.id}`, { method: 'DELETE' }); toast('Deleted'); location.hash = '#/'; } catch (e) { fail(e); }
      }) }, 'Delete')),
    d.summary ? h('div', { class: 'section' }, h('h2', null, 'Abstract'), h('div', { class: 'summary' }, d.summary)) : null,
    d.chapters ? chaptersSection(d) : null,
    d.placeholder ? null : filesSection(d, again),
    notesSection(d, main),
    audiobookSection(d),
    recordingsSection(d),
    bibSection(d, main));

  main.append(h('div', { class: 'book' }, left, right));
}

// ------------------------------------------------------------------ folder books

let tagCache = null;
async function allTags() {
  if (!tagCache) tagCache = api('tags').catch(() => ({ documents: [], notes: [] }));
  return tagCache;
}

/**
 * A tag field: each tag is a chip (hover shows ×), new tags are typed in the small box and added
 * with Enter or a comma, Backspace in the empty box removes the last one. Below it, the tags used
 * before can be clicked to add. Returns a hidden input whose value is “a, b, c” (so forms read
 * it like a text field) with the widget in ._widget.
 */
function tagInput(initial, forNotes) {
  const hidden = h('input', { type: 'hidden' });
  let tags = [];
  const norm = t => t.trim().replace(/^#+/, '').replace(/\s+/g, ' ');
  const has = t => tags.some(x => x.toLowerCase() === t.toLowerCase());
  const chips = h('div', { class: 'tagchips' });
  const typed = h('input', { class: 'tagtype', placeholder: 'Add a tag and press Enter', 'aria-label': 'Add a tag' });
  const field = h('div', { class: 'tagfield', onclick: e => { if (e.target === field || e.target === chips) typed.focus(); } }, chips, typed);
  const suggestions = h('div', { class: 'tagpick' });
  let all = [], expanded = false;

  const sync = () => {};   // the value is read live from the chips (see the getter below)
  const drawChips = () => {
    clear(chips);
    tags.forEach((t, i) => chips.append(h('span', { class: 'tagchip' }, '#' + t,
      h('button', { type: 'button', class: 'x', title: 'Remove ' + t, 'aria-label': 'Remove ' + t, onclick: e => { e.stopPropagation(); tags.splice(i, 1); sync(); drawChips(); drawSuggestions(); } }, '×'))));
  };
  const add = raw => {
    let changed = false;
    raw.split(/[,;]/).map(norm).filter(Boolean).forEach(t => { if (!has(t)) { tags.push(t); changed = true; } });
    if (changed) { sync(); drawChips(); }
    drawSuggestions();
  };
  const drawSuggestions = () => {
    clear(suggestions);
    const partial = norm(typed.value).toLowerCase();
    const list = all.filter(t => !has(t) && (!partial || t.toLowerCase().includes(partial)));
    if (!list.length) return;
    const shown = expanded || partial ? list.slice(0, 80) : list.slice(0, 16);
    suggestions.append(h('span', { class: 'label' }, partial ? 'Matching tags — click to add' : 'Your tags — click to add'));
    shown.forEach(t => suggestions.append(h('button', { class: 'chip', type: 'button', onmousedown: e => e.preventDefault(), onclick: () => { typed.value = ''; add(t); typed.focus(); } }, '#' + t)));
    if (!expanded && !partial && list.length > shown.length) suggestions.append(h('button', { class: 'btn quiet', type: 'button', style: { padding: '2px 6px' }, onclick: () => { expanded = true; drawSuggestions(); } }, `All ${list.length}…`));
  };

  typed.addEventListener('keydown', e => {
    if (e.key === 'Enter' || e.key === ',' || e.key === ';' || (e.key === 'Tab' && typed.value.trim())) {
      if (typed.value.trim()) { e.preventDefault(); add(typed.value); typed.value = ''; }
      else if (e.key === 'Enter') e.preventDefault();
    } else if (e.key === 'Backspace' && !typed.value && tags.length) {
      tags.pop(); sync(); drawChips(); drawSuggestions();
    }
  });
  typed.addEventListener('input', () => {
    if (/[,;]/.test(typed.value)) { add(typed.value); typed.value = ''; }
    drawSuggestions();
  });
  typed.addEventListener('paste', e => {
    const text = (e.clipboardData || window.clipboardData).getData('text');
    if (/[,;\n]/.test(text)) { e.preventDefault(); add(text.replace(/\n/g, ',')); }
  });
  // A tag still being typed when the form is saved is kept.
  typed.addEventListener('blur', () => { if (typed.value.trim()) { add(typed.value); typed.value = ''; } });
  Object.defineProperty(hidden, 'value', {
    get() { const pending = norm(typed.value); return (pending && !has(pending) ? [...tags, pending] : tags).join(', '); },
    set(v) { tags = []; (v || '').split(/[,;]/).map(norm).filter(Boolean).forEach(t => { if (!has(t)) tags.push(t); }); drawChips(); }
  });
  hidden.value = initial || '';
  allTags().then(t => {
    const seen = new Set();
    all = (forNotes ? [...t.notes, ...t.documents] : [...t.documents, ...t.notes]).filter(x => { const k = x.toLowerCase(); if (seen.has(k)) return false; seen.add(k); return true; });
    drawSuggestions();
  });
  hidden._widget = h('div', null, field, suggestions);
  return hidden;
}

function folderDetailsDialog(title, init, onSave) {
  modal((box, close) => {
    const t = h('input', { value: init.title || '', placeholder: 'Ethical Theory and Ontology' });
    const e = peopleInput(init.editors || '', { add: 'Add editor' });
    const g = tagInput(init.tags || '', false);
    const s = h('textarea', { rows: 4 }, init.summary || '');
    const save = async () => {
      if (!t.value.trim()) { t.focus(); return; }
      try { await onSave({ title: t.value.trim(), editors: e.value, tags: g.value, summary: s.value }); close(); } catch (err) { fail(err); }
    };
    box.append(h('h2', null, title), h('p', { class: 'muted', style: { marginTop: 0 } }, 'One book made of several files, one per chapter — for example an edited volume.'),
      h('div', { class: 'fields' },
        h('label', null, h('span', { class: 'label' }, 'Title'), t),
        h('div', { class: 'people-cell' }, h('span', { class: 'label' }, 'Editor(s)'), e._widget),
        h('div', { class: 'tagwrap' }, h('span', { class: 'label' }, 'Tags'), g._widget),
        h('label', null, h('span', { class: 'label' }, 'Abstract (optional)'), s)),
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: save }, 'Save')));
  });
}

// ------------------------------------------------------------------ physical books

/** A printed book on the shelf: title, author and where it is kept. Its pages come from the phone's camera. */
function newPhysicalBook() {
  modal((box, close) => {
    const f = { title: h('input', { placeholder: 'The book\'s title' }), author: h('input', { placeholder: 'Who wrote it' }),
      room: h('input', { placeholder: 'e.g. Living room' }), shelf: h('input', { placeholder: 'e.g. Bookcase by the window, shelf 3' }), note: h('input', { placeholder: 'Anything else (optional)' }) };
    const ok = h('button', { class: 'btn fill', onclick: async () => {
      if (!f.title.value.trim()) { toast('Give the book a title'); return; }
      ok.disabled = true;
      try {
        const d = await api('physical', { method: 'POST', json: { title: f.title.value, author: f.author.value, location: { room: f.room.value, shelf: f.shelf.value, note: f.note.value } } });
        close(); toast('Physical book added. Photograph its pages with the phone.'); location.hash = `#/book/${d.id}`;
      } catch (e) { ok.disabled = false; fail(e); }
    } }, 'Add the book');
    box.append(h('h2', null, 'New physical book'),
      h('p', { class: 'muted', style: { marginTop: 0 } }, 'A printed book on your shelf. On the phone, Photograph a page and choose this book: the page appears here with its text ready to select, highlight and take notes on.'),
      h('label', null, 'Title', f.title), h('label', null, 'Author', f.author),
      h('div', { class: 'row', style: { gap: '8px' } }, h('label', { style: { flex: 1 } }, 'Room', f.room), h('label', { style: { flex: 1 } }, 'Shelf', f.shelf)),
      h('label', null, 'Note', f.note),
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), ok));
  });
}

/** On a physical book's page: where it is, how many pages, and photos waiting for a decision. */
function physicalBlock(d, again) {
  const where = d.locationLabel || 'Where it is kept: not given yet';
  return h('div', { class: 'physical' },
    h('div', null, h('b', null, 'On the shelf: '), where),
    h('div', { class: 'muted' }, `${d.physicalPages || 0} page${d.physicalPages === 1 ? '' : 's'} photographed`,
      d.physicalPending ? h('span', { class: 'pend' }, ` · ${d.physicalPending} taken again, to decide on`) : null),
    h('button', { class: 'btn', onclick: () => physicalDialog(d, again) }, d.physicalPending ? 'Compare and decide…' : 'Where it is & pages…'));
}

/**
 * A physical book's place and pages: change where it is kept; for a page photographed again (same printed
 * number), the earlier and the new photo side by side, then replace (notes stay), keep both, give the right
 * number or discard; and the pages so far, whose numbers can be corrected.
 */
async function physicalDialog(d, onChanged) {
  let b;
  try { b = await api(`doc/${d.id}/physical`); } catch (e) { fail(e); return; }
  const photo = (id, w) => h('img', { class: 'pgphoto', loading: 'lazy', src: `/api/doc/${d.id}/physical/pages/${encodeURIComponent(id)}/photo?w=${w}`, alt: 'Photo of the page' });
  let changed = false;
  modal((box, close) => {
    box.style.width = '880px';
    const body = h('div');
    const run = async (path, opts) => {
      try { b = await api(`doc/${d.id}/physical${path}`, opts); changed = true; draw(); toast('Saved'); } catch (e) { fail(e); }
    };
    function draw() {
      clear(body);
      const loc = b.location || {};
      const room = h('input', { value: loc.room || '', placeholder: 'e.g. Living room' }), shelf = h('input', { value: loc.shelf || '', placeholder: 'e.g. Shelf 3' }), note = h('input', { value: loc.note || '', placeholder: 'Anything else' });
      body.append(h('h3', null, 'Where it is kept'),
        h('div', { class: 'row', style: { gap: '8px', alignItems: 'flex-end' } },
          h('label', { style: { flex: 1 } }, 'Room', room), h('label', { style: { flex: 1 } }, 'Shelf', shelf), h('label', { style: { flex: 1 } }, 'Note', note),
          h('button', { class: 'btn', onclick: () => run('', { method: 'PUT', json: { location: { room: room.value, shelf: shelf.value, note: note.value } } }) }, 'Save')));
      if ((b.pending || []).length) {
        body.append(h('h3', null, `Taken again? ${b.pending.length} to decide on`),
          h('p', { class: 'muted' }, 'These photos have the number of a page already in the book. The number is read from the photo and may be wrong, so compare them first.'));
        b.pending.forEach(p => {
          const other = h('input', { placeholder: 'e.g. 43', style: { width: '90px' } });
          body.append(h('div', { class: 'pgcompare' },
            h('div', { class: 'pgpair' },
              h('figure', null, h('figcaption', null, 'In the book · page ', (p.existing && p.existing.printed) || '?'), p.existing ? photo(p.existing.id, 600) : h('div', { class: 'muted' }, '(no longer in the book)')),
              h('figure', null, h('figcaption', null, 'New photo · read as page ', p.printed || '?'), photo(p.id, 600))),
            h('div', { class: 'row', style: { gap: '6px', flexWrap: 'wrap' } },
              h('button', { class: 'btn fill', onclick: () => run(`/pending/${p.id}`, { method: 'POST', json: { action: 'replace' } }) }, 'Replace (notes stay)'),
              h('button', { class: 'btn', onclick: () => run(`/pending/${p.id}`, { method: 'POST', json: { action: 'both' } }) }, 'Keep both'),
              h('span', { class: 'muted' }, 'or it is page'), other,
              h('button', { class: 'btn', onclick: () => { if (!other.value.trim()) { toast('Type the page number'); return; } run(`/pending/${p.id}`, { method: 'POST', json: { action: 'renumber', printed: other.value } }); } }, 'Save as that page'),
              h('span', { class: 'spacer' }),
              h('button', { class: 'btn quiet danger', onclick: () => run(`/pending/${p.id}`, { method: 'POST', json: { action: 'discard' } }) }, 'Discard the new one'))));
        });
      }
      const pages = b.pages || [];
      body.append(h('h3', null, pages.length ? `${pages.length} page${pages.length === 1 ? '' : 's'} photographed` : 'No pages yet'));
      if (!pages.length) body.append(h('p', { class: 'muted' }, 'On the phone: Library → the camera button (Photograph a page), then choose this book.'));
      const grid = h('div', { class: 'pggrid' });
      pages.forEach(p => {
        const num = h('input', { value: p.printed || '', placeholder: 'no.', style: { width: '64px' } });
        grid.append(h('div', { class: 'pgcell' },
          h('a', { href: `#/read/${d.id}?page=${p.pdfPage}`, onclick: () => close(), title: 'Read this page' }, photo(p.id, 240)),
          h('div', { class: 'row', style: { gap: '4px' } }, num,
            h('button', { class: 'btn quiet', title: 'Correct the page number', onclick: () => { if (num.value.trim() !== (p.printed || '')) run(`/pages/${p.id}`, { method: 'PATCH', json: { printed: num.value } }); } }, '✓'),
            h('button', { class: 'btn quiet danger', title: 'Take this page out of the book', onclick: () => confirmBox('Remove this page?', 'Its photo is taken out of the book. Notes made on it stay in the notes list.', 'Remove', () => run(`/pages/${p.id}`, { method: 'DELETE' })) }, '×'))));
      });
      body.append(grid);
    }
    box.append(h('h2', null, d.title, h('span', { class: 'muted', style: { fontSize: '13px', fontWeight: 'normal', marginLeft: '8px' } }, 'Physical book')), body,
      h('div', { class: 'foot' }, h('button', { class: 'btn fill', onclick: close }, 'Close')));
    draw();
  }, () => { if (changed && onChanged) onChanged(); });
}

function newFolderBook(withParts) {
  folderDetailsDialog('New folder book', {}, async v => {
    const f = await api('folders', { method: 'POST', json: Object.assign(v, { parts: withParts || [] }) });
    toast('Folder book made');
    location.hash = `#/book/${f.id}`;
  });
}

async function addToFolderBook(d) {
  try { await loadLibrary(); } catch (e) { fail(e); return; }
  const folders = state.docs.filter(x => x.folder);
  if (!folders.length) return newFolderBook([d.id]);
  modal((box, close) => {
    box.append(h('h2', null, 'Add to a folder book'), h('p', { class: 'muted', style: { marginTop: 0 } }, `“${d.title}” becomes a chapter of the book you choose.`));
    folders.forEach(f => box.append(h('button', { class: 'btn', style: { display: 'flex', width: '100%', justifyContent: 'space-between', marginBottom: '6px', padding: '10px 12px' }, onclick: async () => {
      try { await api(`doc/${f.id}/parts`, { method: 'POST', json: { ids: [d.id] } }); close(); toast(`Added to “${f.title}”`); location.hash = `#/book/${f.id}`; } catch (e) { fail(e); }
    } }, h('span', { class: 'serif', style: { fontSize: '15px' } }, f.title), h('span', null, `${f.partCount || 0} chapters`))));
    box.append(h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: () => { close(); newFolderBook([d.id]); } }, 'New folder book…')));
  });
}

function pickFromLibrary(folder, onPicked) {
  const pickable = state.docs.filter(x => !x.folder && !x.inFolder);
  modal((box, close) => {
    box.style.width = '640px';
    const chosen = new Set();
    const q = h('input', { type: 'search', placeholder: 'Search the library' });
    const list = h('div', { style: { maxHeight: '50vh', overflow: 'auto', borderTop: '1px solid var(--ink)', marginTop: '8px' } });
    const count = h('button', { class: 'btn fill', disabled: true }, 'Add');
    const draw = () => {
      clear(list);
      const terms = norm(q.value).split(/\s+/).filter(Boolean);
      pickable.filter(x => terms.every(t => norm(x.title + ' ' + x.displayAuthor).includes(t))).forEach(x => {
        const cb = h('input', { type: 'checkbox', checked: chosen.has(x.id) });
        cb.addEventListener('change', () => { if (cb.checked) chosen.add(x.id); else chosen.delete(x.id); count.disabled = !chosen.size; count.textContent = chosen.size ? `Add ${chosen.size}` : 'Add'; });
        list.append(h('label', { class: 'row', style: { padding: '7px 2px', borderBottom: '1px solid var(--rule)', cursor: 'pointer', flexWrap: 'nowrap' } }, cb,
          h('span', { style: { minWidth: 0 } }, h('b', { class: 'serif' }, x.title), h('div', { class: 'muted', style: { fontSize: '12px' } }, `${x.displayAuthor || x.author} · ${x.fileType}`))));
      });
      if (!list.firstChild) list.append(h('div', { class: 'muted', style: { padding: '10px 0' } }, 'Nothing to add.'));
    };
    q.addEventListener('input', draw);
    count.addEventListener('click', async () => { try { await onPicked([...chosen]); close(); } catch (e) { fail(e); } });
    box.append(h('h2', null, `Add to “${folder.title}”`), q, list, h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), count));
    draw();
  });
}

function renderFolder(main, d) {
  state.uploadFolder = { id: d.id, title: d.title };
  const parts = d.parts || [];
  const tags = splitTags(d.tags);
  const file = h('input', { type: 'file', multiple: true, accept: '.pdf,.epub,.zip,.html,.htm,.txt,.md', hidden: true });
  file.addEventListener('change', () => { if (file.files.length) uploadFiles([...file.files]); file.value = ''; });
  const reload = () => showBook(d.id);
  const partAction = async (path, opts) => { try { await api(path, opts); reload(); } catch (e) { fail(e); } };
  const resume = parts.find(p => p.id === d.resumeId);

  const left = h('div', null,
    h('div', { style: { cursor: parts.length ? 'pointer' : 'default' }, onclick: () => { if (resume) location.hash = `#/read/${resume.id}`; } }, coverImg(d, 'bc')),
    coverButton(d),
    h('div', { class: 'facts', style: { flexDirection: 'column', gap: '4px' } },
      h('span', null, `Folder book · ${parts.length} chapter${parts.length === 1 ? '' : 's'}`),
      h('span', null, `${parts.reduce((a, p) => a + (p.totalPages || 0), 0)} pages in all`),
      h('span', null, `Added ${fmtDate(d.dateAdded)}`),
      h('span', null, `Last read ${fmtDate(d.lastRead)}`)),
    bibFacts(d));

  const list = h('div', { class: 'chapters' });
  if (!parts.length) list.append(h('div', { class: 'empty', style: { padding: '28px 16px' } }, h('h2', null, 'No chapters yet'),
    h('div', { class: 'muted' }, 'Drag the chapter PDFs onto this page, use “Add files”, or add books already in the library.')));
  parts.forEach((p, i) => {
    const meta = [p.fileType, `${p.totalPages} ${isEpub(p) ? 'positions' : 'pages'}`, p.progress >= 0.999 ? 'read ✓' : p.progress > 0 ? `${pct(p.progress)}% read` : '', p.highlights ? `${p.highlights} notes` : '', p.id === d.resumeId && d.progress > 0 ? '◆ reading now' : ''].filter(Boolean).join(' · ');
    list.append(h('div', { class: 'ch' },
      h('div', { class: 'no' }, p.number),
      h('div', { style: { minWidth: 0 } },
        h('a', { class: 'ct', href: `#/read/${p.id}`, style: { textDecoration: 'none' } }, p.title),
        p.author && p.author !== 'Unknown Author' ? h('div', { class: 'ca' }, p.author) : null,
        h('div', { class: 'cm' }, meta)),
      h('div', { class: 'row', style: { gap: '2px' } },
        canRead(p) ? h('button', { class: 'btn quiet', onclick: () => { location.hash = `#/read/${p.id}`; } }, 'Read') : null,
        h('button', { class: 'btn quiet', title: 'Details, notes and exports of this chapter', onclick: () => { location.hash = `#/book/${p.id}`; } }, 'Open'),
        h('button', { class: 'btn quiet', title: 'Cite this chapter as a book section', onclick: () => citePart(d, p) }, 'Cite'),
        zoteroSectionButton(d, { part: p.id }, p.zoteroKey, reload),
        partExportMenu(p),
        h('button', { class: 'btn quiet', title: 'Move up', disabled: i === 0, onclick: () => partAction(`doc/${d.id}/parts/${p.id}/move`, { method: 'POST', json: { delta: -1 } }) }, '↑'),
        h('button', { class: 'btn quiet', title: 'Move down', disabled: i === parts.length - 1, onclick: () => partAction(`doc/${d.id}/parts/${p.id}/move`, { method: 'POST', json: { delta: 1 } }) }, '↓'),
        h('button', { class: 'btn quiet', title: 'Take out of this book (it goes back on the shelf)', onclick: () => partAction(`doc/${d.id}/parts/${p.id}`, { method: 'DELETE' }) }, '×'))));
  });

  // Notes, grouped by chapter
  const notesBox = h('div');
  const byPart = new Map(parts.map(p => [p.id, []]));
  (d.highlightList || []).forEach(n => { if (byPart.has(n.documentId)) byPart.get(n.documentId).push(n); });
  let anyNotes = false;
  parts.forEach(p => {
    const ns = byPart.get(p.id) || [];
    if (!ns.length) return;
    anyNotes = true;
    notesBox.append(h('div', { class: 'label', style: { marginTop: '12px' } }, `${p.number} · ${p.title}`));
    ns.forEach(n => notesBox.append(noteItem(n, p, reload)));
  });
  if (!anyNotes) notesBox.append(h('div', { class: 'muted' }, 'No notes yet. Open a chapter and select text to make one.'));

  const right = h('div', null,
    h('div', { class: 'label' }, 'Folder book'),
    h('h1', null, d.title),
    h('div', { class: 'by' }, d.displayAuthor || d.author || ''),
    tags.length ? h('div', { class: 'tags' }, tags.map(t => h('span', { class: 'tag' }, '#' + t))) : null,
    h('div', { class: 'facts' }, h('span', null, `${pct(d.progress)}% read`), resume && d.progress > 0 ? h('span', null, `Reading: ${resume.title}`) : null, h('span', null, `${d.highlights} notes`)),
    h('div', { class: 'bar', style: { height: '4px', background: 'var(--rule)', marginBottom: '16px' } }, h('i', { style: { display: 'block', height: '100%', background: 'var(--ink)', width: pct(d.progress) + '%' } })),
    h('div', { class: 'row' },
      resume ? h('button', { class: 'btn fill', onclick: () => { location.hash = `#/read/${resume.id}`; } }, d.progress > 0 ? 'Continue reading' : 'Read from the start') : null,
      h('button', { class: 'btn', onclick: () => file.click(), title: 'Or drag files onto this page' }, '+ Add files'), file,
      h('button', { class: 'btn', onclick: () => pickFromLibrary(d, async ids => { await api(`doc/${d.id}/parts`, { method: 'POST', json: { ids } }); toast('Added'); reload(); }) }, 'Add from library'),
      menuButton('Export ▾', [
        ['All chapters (.zip)', 'Every chapter’s notes, overview, BibTeX and file, plus a contents note', () => download(`doc/${d.id}/export/folder`, 'Exporting every chapter…')],
        ['BibTeX of the book (.bib)', 'The book’s own record', () => download(`doc/${d.id}/export/bib`, 'Preparing…')],
      ]),
      h('button', { class: 'btn', onclick: () => editAll(d) }, 'Edit details'),
      h('button', { class: 'btn quiet', onclick: () => confirmBox('Delete this folder book?', `The folder book is removed. Its ${parts.length} chapter files and their notes stay in the library and are shown on the shelf again.`, 'Delete', async () => {
        try { await api(`doc/${d.id}`, { method: 'DELETE' }); toast('Deleted'); location.hash = '#/'; } catch (e) { fail(e); }
      }) }, 'Delete')),
    d.summary ? h('div', { class: 'section' }, h('h2', null, 'Abstract'), h('div', { class: 'summary' }, d.summary)) : null,
    h('div', { class: 'section' }, h('h2', null, 'Chapters', h('span', { class: 'count' }, parts.length), h('span', { class: 'spacer' }),
      zoteroAllSectionsButton(d, parts.filter(p => !p.zoteroKey).length, reload)), list),
    h('div', { class: 'section' }, h('h2', null, 'Notes', h('span', { class: 'count' }, d.highlights)), notesBox),
    bibSection(d, main));
  main.append(h('div', { class: 'book' }, left, right));
}

function menuButton(label, items, cls = 'btn') {
  const wrap = h('div', { class: 'menu' });
  const pop = h('div', { class: 'menu-pop', hidden: true });
  items.forEach(([t, sub, fn]) => pop.append(h('button', { onclick: () => { pop.hidden = true; fn(); } }, h('b', null, t), sub ? h('span', null, sub) : null)));
  const btn = h('button', { class: cls, onclick: e => { e.stopPropagation(); document.querySelectorAll('.menu-pop').forEach(x => { if (x !== pop) x.hidden = true; }); pop.hidden = !pop.hidden; } }, label);
  document.addEventListener('click', () => { pop.hidden = true; });
  wrap.append(btn, pop);
  return wrap;
}

/** One editor for everything about a book: its details and its bibliographic record (kept in step). */
function editAll(d, focus) {
  const bib = d.bib || { fields: {}, labels: {} };
  const f = bib.fields || {};
  modal((box, close) => {
    box.style.width = '860px';
    const folder = !!d.folder;
    const t = h('input', { value: d.title });
    const a = peopleInput(folder ? (d.editors || d.author || '') : d.author, { add: folder ? 'Add editor' : 'Add author' });
    const g = tagInput(d.tags || '', false);
    const s = h('textarea', { rows: 5 }, d.summary || '');
    const reset = h('input', { type: 'checkbox' });
    let category = d.category === 'ARTICLE' ? 'ARTICLE' : 'BOOK';
    const catBox = h('span', { class: 'row', style: { gap: '4px' } });
    const drawCat = () => clear(catBox).append(
      h('button', { class: 'chip' + (category === 'BOOK' ? ' on' : ''), type: 'button', onclick: () => { category = 'BOOK'; drawCat(); } }, 'Book'),
      h('button', { class: 'chip' + (category === 'ARTICLE' ? ' on' : ''), type: 'button', onclick: () => { category = 'ARTICLE'; drawCat(); } }, 'Article'));
    drawCat();
    const inputs = {};
    const grid = h('div', { class: 'bibgrid' });
    Object.keys(bib.labels || {}).forEach(k => {
      if (k === 'TITLE' || k === 'CITEKEY' || (folder && k === 'EDITOR')) return;   // title and editors are the ones above
      if (k === 'EDITOR' || k === 'TRANSLATOR') {
        const pi = peopleInput(f[k] || '', { add: k === 'EDITOR' ? 'Add editor' : 'Add translator' });
        inputs[k] = pi;
        grid.append(h('div', { class: 'people-cell' }, h('span', { class: 'label' }, bib.labels[k]), pi._widget));
        return;
      }
      const i = h('input', { value: f[k] || '' });
      inputs[k] = i;
      grid.append(h('label', null, h('span', { class: 'label' }, bib.labels[k]), i));
    });
    let entryType = bib.entryType || '', typeChanged = false;
    const mainTitle = () => {
      const sub = (inputs.SUBTITLE && inputs.SUBTITLE.value.trim()) || '';
      const m = t.value.trim();
      return sub && m.toLowerCase().endsWith((': ' + sub).toLowerCase()) ? m.slice(0, m.length - sub.length - 2).trim() : m;
    };
    const lookPanel = lookupPanel({
      d, inputs, labels: bib.labels || {}, a, s, folder, mainTitle,
      current: () => { const o = { TITLE: mainTitle(), TYPE: entryType }; Object.entries(inputs).forEach(([k, i]) => { o[k] = i.value; }); if (folder) o.EDITOR = a.value; return o; },
      apply: chosen => {
        let main = mainTitle(), retitle = false;
        const mark = el => { el.classList.add('justfilled'); setTimeout(() => el.classList.remove('justfilled'), 4000); };
        chosen.forEach(r => {
          if (r.key === 'AUTHOR' || (folder && r.key === 'EDITOR')) { a.value = r.found; mark(a); }
          else if (r.key === 'ABSTRACT') { s.value = r.found; mark(s); }
          else if (r.key === 'TYPE') {
            entryType = r.found; typeChanged = true;
            if (r.found === 'article' && !folder) { category = 'ARTICLE'; drawCat(); }
            if (r.found === 'book' || r.found === 'incollection') { category = 'BOOK'; drawCat(); }
          }
          else if (r.key === 'TITLE') { main = r.found; retitle = true; }
          else if (inputs[r.key]) { inputs[r.key].value = r.found; mark(inputs[r.key]); if (r.key === 'SUBTITLE') retitle = true; }
        });
        if (retitle) { const sub = (inputs.SUBTITLE && inputs.SUBTITLE.value.trim()) || ''; t.value = sub && !main.toLowerCase().endsWith(sub.toLowerCase()) ? `${main}: ${sub}` : main; mark(t); }
      }
    });
    const save = async () => {
      if (!t.value.trim()) { t.focus(); return; }
      try {
        const tags = g.value.split(',').map(x => x.trim()).filter(Boolean).join(', ');
        await api(`doc/${d.id}`, { method: 'PATCH', json: { title: t.value, author: a.value, tags, summary: s.value, resetCover: reset.checked, category } });
        tagCache = null;
        const sub = (inputs.SUBTITLE && inputs.SUBTITLE.value.trim()) || '';
        let main = t.value.trim();
        if (sub && main.toLowerCase().endsWith((': ' + sub).toLowerCase())) main = main.slice(0, main.length - sub.length - 2).trim();
        const body = { TITLE: main };
        Object.entries(inputs).forEach(([k, i]) => { body[k] = i.value; });
        if (typeChanged) body._type = entryType;
        await api(`doc/${d.id}/bib`, { method: 'PUT', json: body });
        close(); toast('Saved'); showBook(d.id);
      } catch (e) { fail(e); }
    };
    // RIS: fill in from a file or pasted text; copy or download this item's record.
    const risFile = h('input', { type: 'file', accept: '.ris,.txt,application/x-research-info-systems', hidden: true });
    const overwrite = h('input', { type: 'checkbox' });
    const applyRis = async text => {
      try {
        const r = await api(`doc/${d.id}/ris`, { method: 'POST', json: { text, overwrite: overwrite.checked } });
        close(); toast(r.risFilled ? `Filled ${r.risFilled} field${r.risFilled === 1 ? '' : 's'} from RIS` : 'The RIS record had nothing new'); tagCache = null; showBook(d.id);
      } catch (e) { fail(e); }
    };
    risFile.addEventListener('change', async () => { const f0 = risFile.files[0]; if (f0) applyRis(await f0.text()); risFile.value = ''; });
    const pasteRis = async () => {
      if (navigator.clipboard && window.isSecureContext) {
        try { const txt = await navigator.clipboard.readText(); if (txt && /TY\s{1,2}-/.test(txt)) return applyRis(txt); } catch (_) {}
      }
      modal((pb, pclose) => {
        const ta = h('textarea', { rows: 12, placeholder: 'TY  - BOOK\nTI  - …\nAU  - …\nER  - ' });
        pb.append(h('h2', null, 'Paste a RIS record'), h('p', { class: 'muted', style: { marginTop: 0 } }, 'Press Ctrl+V (⌘V) in the box. Browsers only let pages read the clipboard directly over https.'), ta,
          h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: pclose }, 'Cancel'), h('button', { class: 'btn fill', onclick: () => { pclose(); applyRis(ta.value); } }, 'Fill in')));
      });
    };
    const copyRis = async () => {
      try {
        const r = await fetch(`/api/doc/${d.id}/export/ris`, { credentials: 'same-origin' });
        if (!r.ok) throw new Error('Error ' + r.status);
        copyText(await r.text(), 'RIS copied');
      } catch (e) { fail(e); }
    };
    const risPanel = h('div', { class: 'rispanel' },
      h('div', { class: 'label' }, 'RIS — Zotero, EndNote, Mendeley, library catalogues'),
      h('div', { class: 'row' },
        h('button', { class: 'btn', type: 'button', onclick: () => risFile.click() }, 'Import RIS file…'), risFile,
        h('button', { class: 'btn', type: 'button', onclick: pasteRis }, 'Paste RIS…'),
        h('button', { class: 'btn', type: 'button', onclick: copyRis }, 'Copy RIS'),
        h('button', { class: 'btn', type: 'button', onclick: () => download(`doc/${d.id}/export/ris`, 'Preparing RIS…') }, 'Download .ris')),
      h('label', { class: 'row', style: { flexDirection: 'row', fontSize: '13px' } }, overwrite, h('span', null, 'Importing replaces fields that are already filled (otherwise only empty ones are filled)')));

    box.append(h('h2', null, 'Edit details'),
      h('div', { class: 'row', style: { margin: '4px 0 10px' } }, h('span', { class: 'label' }, folder ? 'Folder book · shelf' : 'Shelf'), catBox),
      h('div', { class: 'fields' },
        h('label', null, h('span', { class: 'label' }, 'Title'), t),
        h('div', { class: 'people-cell' }, h('span', { class: 'label' }, folder ? 'Editor(s)' : 'Author(s)'), a._widget),
        h('div', { class: 'tagwrap' }, h('span', { class: 'label' }, 'Tags'), g._widget),
        h('label', null, h('span', { class: 'label' }, 'Abstract'), s),
        folder ? null : h('label', { class: 'row', style: { flexDirection: 'row' } }, reset, h('span', null, 'Make the cover again from the file'))),
      h('hr', { class: 'rule' }),
      h('div', { class: 'label', style: { marginBottom: '8px' } }, 'Bibliography — used for citations, BibTeX and exports'),
      lookPanel, h('div', { style: { height: '10px' } }),
      risPanel, h('div', { style: { height: '10px' } }),
      grid,
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: save }, 'Save')));
    if (focus === 'bib') setTimeout(() => { const first = grid.querySelector('input'); if (first) { first.scrollIntoView({ block: 'center' }); first.focus(); } }, 40);
    if (focus === 'lookup') setTimeout(() => { lookPanel.scrollIntoView({ block: 'center' }); const b = lookPanel.querySelector('button'); if (b) b.click(); }, 60);
  });
}

/** References come with *italics* marks: shown as italics, copied without them. */
function plainRef(t) { return (t || '').replace(/\*/g, ''); }
function refHtml(t) {
  const esc = (t || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  return esc.replace(/\*([^*]+)\*/g, '<em>$1</em>').replace(/(https?:\/\/[^\s<]+[^\s<.,;)])/g, '<a href="$1" target="_blank" rel="noopener">$1</a>');
}

/** Bibliographic facts shown under the cover. */
function bibFacts(d) {
  const f = (d.bib && d.bib.fields) || {}, labels = (d.bib && d.bib.labels) || {};
  const order = ['EDITOR', 'YEAR', 'PUBLISHER', 'PLACE', 'EDITION', 'SERIES', 'VOLUME', 'ISBN', 'ISSN', 'DOI', 'TRANSLATOR', 'JOURNAL', 'BOOKTITLE', 'PAGES', 'LANGUAGE', 'URL'];
  const short = { EDITOR: 'Editor(s)', YEAR: 'Year', PLACE: 'Place', ISSUE: 'Issue', JOURNAL: 'Journal', BOOKTITLE: 'In', PAGES: 'Pages' };
  const rows = order.filter(k => (f[k] || '').trim()).map(k =>
    h('div', { class: 'bf' }, h('span', { class: 'label' }, short[k] || labels[k] || k),
      k === 'DOI' ? (() => { const doi = f[k].trim().replace(/^(?:https?:\/\/)?(?:dx\.)?doi\.org\//i, '').replace(/^doi:\s*/i, ''); return h('a', { href: 'https://doi.org/' + doi, target: '_blank', rel: 'noopener' }, doi); })() :
      k === 'URL' ? h('a', { href: f[k].trim(), target: '_blank', rel: 'noopener' }, 'link') : h('span', null, f[k])));
  return h('div', { class: 'bibfacts' }, rows.length ? rows : h('div', { class: 'muted', style: { fontSize: '12px' } }, 'No ISBN, publisher or year yet.'),
    h('button', { class: 'btn quiet', style: { padding: '3px 0', marginTop: '4px' }, onclick: () => editAll(d, 'bib') }, rows.length ? 'Edit' : 'Add details'));
}


/** Folded entries per contents list (kept while the page is open). */
const foldMemory = new Map();
/**
 * A contents list that folds: each entry with entries under it (deeper levels) gets ▾/▸, with the
 * number hidden when folded; Expand all / Collapse all; a filter box that shows matching entries
 * (and what they are under). rows[i] is the element of items[i]; depth(i) its level.
 */
function foldableContents(key, items, depth, rows, opts = {}) {
  const n = items.length, dep = items.map((_, i) => depth(i));
  const kids = items.map((_, i) => { let j = i + 1; while (j < n && dep[j] > dep[i]) j++; return j - i - 1; });
  const folded = foldMemory.get(key) || new Set(); foldMemory.set(key, folded);
  const noun = opts.noun || (i => 'entries');
  let filter = '';
  const toggles = rows.map((row, i) => {
    if (!kids[i]) { const sp = h('span', { class: 'fold none' }); row.prepend(sp); return null; }
    const t = h('button', { class: 'fold', title: 'Fold or unfold what is under this', onclick: e => { e.preventDefault(); e.stopPropagation(); if (folded.has(i)) folded.delete(i); else folded.add(i); apply(); } });
    row.prepend(t);
    // "6 sections" beside the title while folded.
    t._count = h('span', { class: 'foldcount' });
    const title = row.querySelector('.ct, .tt');
    if (title) title.after(t._count); else row.append(t._count);
    return t;
  });
  const titleOf = i => (opts.text ? opts.text(items[i]) : rows[i].textContent || '');
  function apply() {
    const f = filter ? wordsOf(filter) : null;
    let show = null;
    if (f && f.length) {
      show = new Array(n).fill(false);
      for (let i = 0; i < n; i++) {
        const w = wordsOf(titleOf(i)).join(' ');
        if (!f.every(x => w.includes(x))) continue;
        show[i] = true;
        let d = dep[i];
        for (let j = i - 1; j >= 0 && d > 0; j--) if (dep[j] < d) { show[j] = true; d = dep[j]; }
      }
    }
    let foldAt = Infinity;
    for (let i = 0; i < n; i++) {
      if (dep[i] <= foldAt) foldAt = Infinity;
      const hiddenByFold = !show && dep[i] > foldAt;
      rows[i].hidden = show ? !show[i] : hiddenByFold;
      if (!show && !hiddenByFold && folded.has(i) && kids[i]) foldAt = dep[i];
      const t = toggles[i];
      if (t) {
        const isF = !show && folded.has(i);
        t.textContent = isF ? '▸' : '▾';
        t.classList.toggle('shut', isF);
        t._count.textContent = isF ? `▸ ${kids[i]} ${noun(i, kids[i])}` : '';
      }
    }
    count.textContent = show ? `${show.filter(Boolean).length} shown` : '';
  }
  const count = h('span', { class: 'muted mono', style: { fontSize: '11px' } });
  const input = h('input', { type: 'search', class: 'foldfilter', placeholder: opts.placeholder || 'Find in the contents…' });
  input.addEventListener('input', () => { filter = input.value.trim(); apply(); });
  const bar = h('div', { class: 'foldbar' }, input,
    h('button', { class: 'btn quiet', title: 'Unfold everything', onclick: () => { folded.clear(); apply(); } }, 'Expand all'),
    h('button', { class: 'btn quiet', title: 'Fold everything to the top level', onclick: () => { kids.forEach((k, i) => { if (k) folded.add(i); }); apply(); } }, 'Collapse all'),
    count);
  apply();
  return bar;
}

function chaptersSection(d) {
  const list = h('div', { class: 'chapters' });
  let bar = null;
  const draw = () => {
    clear(list);
    const items = d.chapters, rows = [];
    items.forEach(c => {
      const pages = c.printedPages ? `pp. ${c.printedPages}` : (isPdf(d) ? `PDF p. ${c.startPage}–${c.endPage}` : '');
      const go = () => { location.hash = isPdf(d) ? `#/read/${d.id}?page=${c.startPage}` : `#/read/${d.id}?href=${encodeURIComponent(c.href || '')}&pos=${c.startPage}`; };
      rows.push(h('div', { class: 'ch ' + (c.kind === 'part' ? 'part' : c.kind === 'section' ? 'sec' : c.kind === 'matter' ? 'matter' : '') },
        h('div', { class: 'no' }, c.number || ''),
        h('div', { style: { minWidth: 0 } },
          h('a', { class: 'ct', href: 'javascript:void 0', onclick: go, style: { textDecoration: 'none' } }, c.title),
          c.authors ? h('div', { class: 'ca' }, c.authors.split(';').map(s => s.trim()).join(', '))
            : d.editedVolume && c.kind === 'chapter' ? h('div', { class: 'ca unknown' }, 'Unknown author') : null,
          h('div', { class: 'cm' }, [pages, c.notes ? `${c.notes} notes` : '', c.progress >= 0.999 ? 'read ✓' : c.progress > 0 ? `${pct(c.progress)}% read` : '', splitTags(c.tags).map(t => '#' + t).join(' ')].filter(Boolean).join(' · '))),
        c.kind === 'chapter' ? h('div', { class: 'row', style: { gap: '2px' } },
          h('button', { class: 'btn quiet', onclick: go }, 'Read'),
          h('button', { class: 'btn quiet', title: 'Cite this chapter as a book section', onclick: () => citeChapter(d, c) }, 'Cite'),
          zoteroSectionButton(d, { chapter: c.index }, c.zoteroKey, () => showBook(d.id)),
          chapterExportMenu(d, c)) : h('div')));
    });
    // Parts hold chapters, chapters hold sections.
    const lvl = c => c.kind === 'part' ? 0 : c.kind === 'section' ? 2 : 1;
    list.append(...rows);
    bar = foldableContents('book:' + d.id, items, i => lvl(items[i]), rows, {
      text: c => [c.number, c.title, c.authors].filter(Boolean).join(' '),
      noun: (i, k) => items[i].kind === 'part' ? (k === 1 ? 'entry' : 'entries') : (k === 1 ? 'section' : 'sections'),
    });
    list.prepend(bar);
  };
  draw();
  return h('div', { class: 'section' },
    h('h2', null, 'Chapters', h('span', { class: 'count' }, d.chapters.filter(c => c.kind === 'chapter').length),
      h('span', { class: 'spacer' }),
      zoteroAllSectionsButton(d, d.chapters.filter(c => c.kind === 'chapter' && !c.zoteroKey).length, () => showBook(d.id))),
    list);
}

/** For an edited volume: a contents title → its chapter's author ('' if unknown, null if not a chapter). */
function tocAuthorLookup(d) {
  if (!d.editedVolume || !d.chapters) return () => null;
  const key = t => (t || '').toLowerCase().replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
  const strip = t => key(t).replace(/^(chapter\s+)?([0-9]+|[ivxlc]+)\s+/, '');
  const map = new Map();
  d.chapters.filter(c => c.kind === 'chapter').forEach(c => {
    const a = (c.authors || '').split(';').map(x => x.trim()).filter(Boolean).join(', ');
    [key(c.title), key([c.number, c.title].filter(Boolean).join(' '))].forEach(k => { if (k && !map.has(k)) map.set(k, a); });
  });
  return t => map.has(key(t)) ? map.get(key(t)) : map.has(strip(t)) ? map.get(strip(t)) : null;
}

function noteLocus(n, d) {
  const bits = [];
  if (n.chapterTitle) bits.push(n.chapterTitle);
  if (n.printedPageLabel) bits.push((/[–-]/.test(n.printedPageLabel) ? 'pp. ' : 'p. ') + n.printedPageLabel);
  else if (n.pageEquivalent) bits.push('p. ' + n.pageEquivalent);
  if (!d || isPdf(d)) bits.push(n.pdfPages && /[–-]/.test(n.pdfPages) ? 'PDF pp. ' + n.pdfPages : 'PDF p. ' + n.pageNumber); else if (!n.printedPageLabel) bits.push('pos. ' + n.pageNumber);
  return bits.join(' · ');
}

/** A note that can be dragged: into a writing document (also in another tab) it is quoted or cited; elsewhere its quote is dropped as text. */
function noteDragData(el, n) {
  el.addEventListener('dragstart', e => {
    if (e.target !== el && e.target.closest && e.target.closest('a, button, input, textarea')) return;
    e.dataTransfer.setData('application/x-ml-note', String(n.id));
    e.dataTransfer.setData('text/plain', n.highlightedText || n.userNotes || n.title || '');
    e.dataTransfer.effectAllowed = 'copy';
  });
}
function noteItem(n, d, onChanged) {
  const tags = splitTags(n.tags);
  const openIt = () => {
    if (!d || !canRead(d)) return;
    location.hash = isPdf(d) ? `#/read/${d.id}?page=${n.pageNumber}&hl=${n.id}` : `#/read/${d.id}?pos=${n.pageNumber}&hl=${n.id}`;
  };
  const el = h('div', { class: 'note', draggable: 'true', title: 'Drag into a writing document to quote or cite it' },
    h('div', { class: 'sw', style: { background: n.colorHex || '#E4E4E7' } }),
    h('div', { style: { minWidth: 0 } },
      h('div', { class: 'nt' }, n.title),
      h('blockquote', null, n.highlightedText),
      n.userNotes ? h('div', { class: 'nn' }, notesCache && notesCache.list ? noteBody(n.userNotes, n, (notesCache.idx = notesCache.idx || noteIndex(notesCache.list)), href => { location.hash = href; }) : n.userNotes) : null,
      tags.length ? h('div', { class: 'tags' }, tags.map(t => h('span', { class: 'tag' }, '#' + t))) : null,
      h('div', { class: 'nl' }, noteLocus(n, d)),
      h('div', { class: 'acts' },
        d && canRead(d) ? h('button', { class: 'btn', onclick: openIt }, 'Show in book') : null,
        h('button', { class: 'btn', onclick: () => editNote(n, onChanged) }, 'Edit'),
        h('button', { class: 'btn', onclick: () => copyText(`> ${n.highlightedText}\n\n${n.userNotes || ''}`.trim(), 'Note copied') }, 'Copy'),
        h('button', { class: 'btn', onclick: () => download(`doc/${n.documentId}/export/note?id=${n.id}`, 'Preparing the note…') }, '.md'),
        h('button', { class: 'btn quiet', onclick: () => confirmBox('Delete this note?', n.title, 'Delete', async () => {
          try { await api(`highlight/${n.id}`, { method: 'DELETE' }); toast('Note deleted'); onChanged && onChanged(); } catch (e) { fail(e); }
        }) }, 'Delete'))));
  onContext(el, () => noteMenu(n, d, onChanged, d && canRead(d) ? openIt : null));
  noteDragData(el, n);
  return el;
}

// ----- page numbers laid down by hand

const ROMAN = [[1000, 'm'], [900, 'cm'], [500, 'd'], [400, 'cd'], [100, 'c'], [90, 'xc'], [50, 'l'], [40, 'xl'], [10, 'x'], [9, 'ix'], [5, 'v'], [4, 'iv'], [1, 'i']];
const toRoman = n => { let s = ''; if (n <= 0) return ''; ROMAN.forEach(([v, r]) => { while (n >= v) { s += r; n -= v; } }); return s; };
const fromRoman = t => { let s = String(t).toLowerCase().trim(), n = 0; if (!/^[ivxlcdm]+$/.test(s)) return NaN; ROMAN.forEach(([v, r]) => { while (s.startsWith(r)) { n += v; s = s.slice(r.length); } }); return s ? NaN : n; };
/** The printed number of a PDF page under sections [{ from, start, roman }]: pages before the first section count backwards from it. */
function pageLabelFor(sections, page) {
  const secs = sections.slice().sort((a, b) => a.from - b.from);
  if (!secs.length) return null;
  const s = secs.filter(x => x.from <= page).pop() || secs[0];
  const k = s.start + (page - s.from);
  return k <= 0 ? '' : s.roman ? toRoman(k) : String(k);
}
/**
 * The dialog where the printed page numbers of a PDF are laid down: "PDF page 4 is printed page 183",
 * and for a book further sections (roman numerals, then starting again at 1). The notes are renumbered
 * to match after you have seen the list.
 */
async function pageNumbersDialog(d, current, total, currentLabel, onDone) {
  let saved = [];
  try { saved = (await api(`doc/${d.id}/page-numbers`)).sections || []; } catch (e) { fail(e); return; }
  modal((box, close) => {
    box.classList.add('wide');
    const rows = saved.length ? saved.map(s => ({ from: String(s.from), start: s.roman ? toRoman(s.start) : String(s.start) }))
      : [{ from: String(current), start: currentLabel && currentLabel !== String(current) ? String(currentLabel) : '' }];
    const list = h('div', { class: 'pnrows' }), prev = h('div', { class: 'pnprev muted' }), err = h('div', { style: { color: 'var(--red)', fontSize: '13px' } });
    const parse = () => {
      const out = [];
      for (const r of rows) {
        if (!r.from.trim() && !r.start.trim()) continue;
        const from = +r.from, roman = /^[ivxlcdm]+$/i.test(r.start.trim()), start = roman ? fromRoman(r.start) : +r.start;
        if (!Number.isInteger(from) || from < 1 || from > total || !Number.isInteger(start) || start < 1) return null;
        out.push({ from, start, roman });
      }
      return out.sort((a, b) => a.from - b.from);
    };
    const drawPrev = () => {
      const secs = parse(); err.textContent = '';
      if (secs === null) { prev.textContent = ''; err.textContent = `Each line needs a PDF page (1–${total}) and the page number printed on it (a number, or roman numerals such as xii).`; return; }
      if (!secs.length) { prev.textContent = 'Nothing laid down: the numbers are read off the pages automatically.'; return; }
      // The start, each place the numbering changes, and the end.
      const show = new Set([1, 2, total]); secs.forEach(s => { [s.from - 1, s.from, s.from + 1].forEach(p => { if (p >= 1 && p <= total) show.add(p); }); });
      prev.textContent = 'PDF page → printed page:   ' + [...show].sort((a, b) => a - b).map(p => `${p} → ${pageLabelFor(secs, p) || '—'}`).join('   ·   ');
    };
    const draw = () => {
      clear(list);
      rows.forEach((r, i) => {
        const f = h('input', { type: 'number', min: '1', max: String(total), value: r.from, style: { width: '90px' } }), st = h('input', { value: r.start, placeholder: 'e.g. 183 or xii', style: { width: '130px' } });
        f.addEventListener('input', () => { r.from = f.value; drawPrev(); }); st.addEventListener('input', () => { r.start = st.value; drawPrev(); });
        list.append(h('div', { class: 'pnrow' }, h('span', null, i ? 'and from PDF page' : 'PDF page'), f, h('span', null, 'is printed page'), st,
          rows.length > 1 ? h('button', { class: 'btn quiet', title: 'Remove this section', onclick: () => { rows.splice(i, 1); draw(); } }, '×') : null));
      });
      drawPrev();
    };
    const put = json => api(`doc/${d.id}/page-numbers`, { method: 'PUT', json });
    const finish = async (secs, renumber) => {
      try { const r = await put({ sections: secs, save: true, renumber }); close(); toast(secs.length ? `Page numbers saved${r.renumbered ? ` · ${r.renumbered} note${r.renumbered === 1 ? '' : 's'} renumbered` : ''}` : 'Back to automatic page numbers', 2800); onDone && onDone(); }
      catch (e) { fail(e); }
    };
    const save = async () => {
      const secs = parse(); if (secs === null) { drawPrev(); return; }
      let r; try { r = await put({ sections: secs, save: false }); } catch (e) { fail(e); return; }
      if (!r.changes.length) { finish(secs, false); return; }
      // The notes that would change, to look over first.
      clear(box).append(h('h2', null, `Renumber ${r.changes.length} note${r.changes.length === 1 ? '' : 's'}?`),
        h('p', { class: 'muted', style: { fontSize: '13px' } }, 'These notes get a new page number. Notes whose page you typed in yourself are left alone.'),
        h('div', { class: 'pnchanges' }, h('table', null, h('tr', null, h('th', null, 'Note'), h('th', null, 'PDF page'), h('th', null, 'Now'), h('th', null, 'Becomes')),
          r.changes.map(c => h('tr', null, h('td', null, c.title), h('td', null, String(c.page)), h('td', null, c.old || '—'), h('td', null, h('b', null, c.new || '—')))))),
        h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'),
          h('button', { class: 'btn', title: 'Save the page numbers for new notes, and leave the existing notes as they are', onclick: () => finish(secs, false) }, 'Save, leave the notes'),
          h('button', { class: 'btn fill', onclick: () => finish(secs, true) }, 'Renumber')));
    };
    box.append(h('h2', null, 'Page numbers'),
      h('p', { class: 'muted', style: { fontSize: '13px' } }, 'Say which printed page a PDF page is, and every other page follows by counting; the numbers are then no longer read off the pages. For a book, add a section where the numbering starts again: roman numerals for the front matter (write xii), then 1 for the first chapter. Pages before the first line count backwards.'),
      list, h('button', { class: 'btn quiet', onclick: () => { rows.push({ from: '', start: '1' }); draw(); } }, '+ Add a section'), prev, err,
      h('div', { class: 'foot' },
        saved.length ? h('button', { class: 'btn quiet', style: { marginRight: 'auto' }, title: 'Forget what is laid down and read the numbers off the pages again', onclick: () => finish([], false) }, 'Back to automatic') : null,
        h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: save }, 'Save')));
    draw();
  });
}

function editNote(n, onSaved, opts = {}) {
  modal((box, close) => {
    let color = n.colorHex || '#FFEB3B';
    const t = h('input', { value: n.title }), body = h('textarea', { rows: 7 }, n.userNotes || ''), g = tagInput(n.tags || '', true);
    // The printed page, to correct by hand (a range as 183–184). A page typed here is kept when the document is renumbered.
    const hasPage = n.pageNumber > 0 && (n.fileType ? /pdf/i.test(n.fileType) : true) && !n.epubCfi;
    const pg = h('input', { value: n.printedPageLabel || '', placeholder: 'e.g. 183 or 183–184', style: { maxWidth: '180px' } });
    const save = async (andThen) => {
      try {
        const old = n.title;
        const json = { title: t.value, userNotes: body.value, tags: g.value, colorHex: color };
        if (hasPage && pg.value.trim() !== (n.printedPageLabel || '').trim()) json.printedPageLabel = pg.value.trim();
        const r = await api(`highlight/${n.id}`, { method: 'PATCH', json });
        Object.assign(n, r);
        if (typeof inkKeep === 'function') await inkKeep('h' + n.id, inkp);   // handwriting written here (ink.js)
        const moved = await retitleLinks(old, r.title, n.id);
        if (typeof andThen === 'function') { tagCache = null; await andThen(r); close(); return; }
        if (moved) toast(`Note saved · ${moved} link${moved === 1 ? '' : 's'} to it updated`, 2500); tagCache = null; close(); toast('Note saved'); onSaved && onSaved(r);
      } catch (e) { fail(e); }
    };
    body.addEventListener('keydown', e => { if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) save(); });
    linkComplete(body);
    // Writing by hand (a pen or touch screen): a pad under the text, read on the tablet (ink.js).
    let inkp = null;
    const inkBox = h('div');
    const inkBtn = typeof inkPad === 'function' ? h('button', { class: 'btn quiet', type: 'button', title: 'Write with a pen, a finger or the mouse; each line is read (Norwegian and English) and put in at the cursor', onclick: () => {
      if (inkp) { inkBox.hidden = !inkBox.hidden; return; }
      inkp = inkPad(body); inkBox.append(inkp.el);
    } }, '✎ Write by hand') : null;
    box.append(h('h2', null, opts.heading || 'Edit note'), opts.sub ? h('div', { class: 'muted', style: { marginTop: '-6px', marginBottom: '8px' } }, opts.sub) : null, h('div', { class: 'fields' },
      h('div', { class: 'quote' }, n.highlightedText),
      h('div', { class: 'dfield' }, h('span', { class: 'label' }, 'Title'), withMic(t, { oneLine: true })),
      h('div', { class: 'dfield' }, h('span', { class: 'label' }, 'Note'), withMic(body)), inkBtn, inkBox,
      hasPage ? h('label', null, h('span', { class: 'label' }, 'Printed page' + (n.pageManual ? ' · typed in by you' : '')), h('div', { class: 'row', style: { gap: '8px', alignItems: 'center' } }, pg,
        n.pdfPages || /pdf/i.test(n.fileType || '') ? h('span', { class: 'muted', style: { fontSize: '12px' } }, 'PDF p. ' + (n.pdfPages || n.pageNumber)) : null)) : null,
      h('div', { class: 'tagwrap' }, h('span', { class: 'label' }, 'Tags'), g._widget),
      h('div', null, h('div', { class: 'label', style: { marginBottom: '4px' } }, 'Colour'), swatches(color, c => { color = c; }))),
      h('div', { class: 'foot' },
        h('button', { class: 'btn quiet', style: { marginRight: 'auto', color: 'var(--red)' }, title: 'Delete this note', onclick: () => confirmBox('Delete this note?', n.title, 'Delete', async () => {
          try { await api(`highlight/${n.id}`, { method: 'DELETE' }); tagCache = null; close(); toast('Note deleted'); onSaved && onSaved(n, true); } catch (e) { fail(e); }
        }) }, 'Delete'),
        opts.onContinue && hasPage && /pdf/i.test(n.fileType || 'pdf') ? h('button', { class: 'btn', title: 'Keep what you have written, turn the tablet to the next page and select the rest of the quotation there', onclick: () => save(opts.onContinue) }, 'Continue on next page ›') : null,
        h('button', { class: 'btn', onclick: close }, opts.cancelLabel || 'Cancel'), h('button', { class: 'btn fill', onclick: () => save() }, 'Save')));
    if (opts.focusTitle) setTimeout(() => { t.focus(); t.select(); }, 30);
  }, opts.onClose);
}

function notesSection(d, main) {
  const list = h('div');
  const notes = (d.highlightList || []).slice();
  let order = localGet('ml.noteOrder', 'place');
  const draw = () => {
    clear(list);
    const sorted = notes.slice().sort(order === 'new' ? (a, b) => b.created - a.created : (a, b) => a.pageNumber - b.pageNumber || a.created - b.created);
    if (!sorted.length) list.append(h('div', { class: 'muted' }, canRead(d) ? 'No notes yet. Open the book and select text to make one.' : d.placeholder ? 'No notes yet. Use “New note” to write one.' : 'No notes yet.'));
    sorted.forEach(n => list.append(noteItem(n, d, () => showBook(d.id))));
  };
  draw();
  return h('div', { class: 'section' },
    h('h2', null, 'Notes', h('span', { class: 'count' }, notes.length), h('span', { class: 'spacer' }),
      h('button', { class: 'chip' + (order === 'place' ? ' on' : ''), onclick: e => { order = 'place'; localSet('ml.noteOrder', order); e.target.parentNode.querySelectorAll('.chip').forEach(c => c.classList.remove('on')); e.target.classList.add('on'); draw(); } }, 'In order'),
      h('button', { class: 'chip' + (order === 'new' ? ' on' : ''), onclick: e => { order = 'new'; localSet('ml.noteOrder', order); e.target.parentNode.querySelectorAll('.chip').forEach(c => c.classList.remove('on')); e.target.classList.add('on'); draw(); } }, 'Newest')),
    list);
}

/** A note of your own on a book without a file: title, notes, an optional quote, and where in the book. */
function placeholderNote(d, onDone) {
  modal((box, close) => {
    const title = h('input', { placeholder: 'Title' });
    const notes = h('textarea', { rows: 5, placeholder: 'Your notes' });
    const quote = h('textarea', { rows: 3, placeholder: 'Quote (optional)' });
    const page = h('input', { placeholder: 'Page, e.g. 42 or 42–44', style: { width: '160px' } });
    const chapter = h('input', { placeholder: 'Chapter (optional)' });
    const tags = tagInput('', true);
    const save = h('button', { class: 'btn fill', onclick: async () => {
      if (!title.value.trim() && !notes.value.trim() && !quote.value.trim()) { toast('Write the note first.'); return; }
      const label = page.value.trim();
      const n = parseInt((label.match(/\d+/) || ['1'])[0], 10) || 1;
      save.disabled = true;
      try {
        await api(`doc/${d.id}/highlights`, { method: 'POST', json: { title: title.value.trim(), userNotes: notes.value.trim(), text: quote.value.trim(), page: n, pageLabel: label, chapter: chapter.value.trim(), tags: tags.value } });
        toast('Note saved'); close(); onDone();
      } catch (e) { fail(e); save.disabled = false; }
    } }, 'Save');
    box.append(h('h2', null, 'New note'), h('div', { class: 'muted', style: { marginTop: '-6px', marginBottom: '8px' } }, d.title),
      h('label', { class: 'label' }, 'Title'), title, h('label', { class: 'label' }, 'Notes'), notes, h('label', { class: 'label' }, 'Quote'), quote,
      h('div', { class: 'row', style: { gap: '8px' } }, h('div', null, h('label', { class: 'label' }, 'Page'), page), h('div', { style: { flex: 1 } }, h('label', { class: 'label' }, 'Chapter'), chapter)),
      h('label', { class: 'label' }, 'Tags'), tags._widget || tags,
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), save));
    setTimeout(() => title.focus(), 0);
  });
}

function bibSection(d, main) {
  const bib = d.bib || { fields: {}, labels: {}, styles: [] };
  let style = bib.defaultStyle || 'CHICAGO_AUTHOR_DATE';
  const body = h('div');
  const draw = () => clear(body).append(citeBlock(bib, style));
  draw();
  return h('div', { class: 'section' },
    h('h2', null, 'Bibliography', h('span', { class: 'spacer' }),
      h('button', { class: 'btn', onclick: () => editAll(d, 'bib') }, 'Edit details')),
    h('div', { class: 'row', style: { marginBottom: '4px' } }, h('span', { class: 'label' }, 'Style'), styleSelect(bib, v => { style = v; draw(); })),
    body,
    bibFiles(bib, { ris: `doc/${d.id}/export/ris`, bib: `doc/${d.id}/export/bib` }),
    bib.bibtex ? h('details', null, h('summary', { class: 'label', style: { cursor: 'pointer', marginTop: '10px' } }, 'BibTeX and RIS'),
      h('pre', { class: 'bibtex' }, bib.bibtex), bib.ris ? h('pre', { class: 'bibtex' }, bib.ris) : null) : null);
}

// ------------------------------------------------------------------ citations

const TYPE_LABELS = { book: 'Book', article: 'Article', incollection: 'Book section (chapter)', inbook: 'Book section (chapter)', phdthesis: 'Thesis', techreport: 'Report', misc: 'Other' };

/** The citation-style dropdown. The choice becomes the default on the tablet too (app and web). */
function styleSelect(bib, onChange) {
  const sel = h('select', { class: 'stylesel', title: 'Citation style', 'aria-label': 'Citation style' },
    (bib.styles || []).map(s => h('option', { value: s.id }, s.label)));
  sel.value = bib.defaultStyle || 'CHICAGO_AUTHOR_DATE';
  sel.addEventListener('change', async () => {
    bib.defaultStyle = sel.value;
    onChange(sel.value);
    try { await api('citation-style', { method: 'POST', json: { style: sel.value } }); } catch (e) { fail(e); }
  });
  return sel;
}

/** One style's reference, with copy buttons. */
function citeBlock(bib, styleId) {
  const s = (bib.styles || []).find(x => x.id === styleId) || (bib.styles || [])[0];
  if (!s) return h('div', { class: 'muted' }, 'No citation yet.');
  const it = plainRef(s.inText || '');
  return h('div', { class: 'cite' },
    h('div', { class: 'ref', html: refHtml(s.reference) }),
    h('div', { class: 'row', style: { marginTop: '6px' } },
      h('button', { class: 'btn', onclick: () => copyText(plainRef(s.reference), 'Reference copied') }, 'Copy reference'),
      it ? h('button', { class: 'btn', title: it, onclick: () => copyText(it, 'Citation copied') },
        it.length > 28 ? (s.id === 'CHICAGO_NOTES' ? 'Copy footnote' : 'Copy in-text citation') : 'Copy ' + it) : null));
}

/** BibTeX and RIS, to copy or download. [paths] are the export addresses. */
function bibFiles(bib, paths) {
  return h('div', { class: 'row', style: { marginTop: '10px' } },
    bib.ris ? h('button', { class: 'btn quiet', onclick: () => copyText(bib.ris, 'RIS copied') }, 'Copy RIS') : null,
    paths.ris ? h('button', { class: 'btn quiet', onclick: () => download(paths.ris, 'Preparing RIS…') }, 'Download .ris') : null,
    bib.bibtex ? h('button', { class: 'btn quiet', onclick: () => copyText(bib.bibtex, 'BibTeX copied') }, 'Copy BibTeX') : null,
    paths.bib ? h('button', { class: 'btn quiet', onclick: () => download(paths.bib, 'Preparing BibTeX…') }, 'Download .bib') : null);
}

/** A chapter cited on its own — a book section, as in Zotero. */
function citeModal(title, sub, bib, paths, warn) {
  modal((box, close) => {
    box.style.width = '640px';
    let style = bib.defaultStyle || 'CHICAGO_AUTHOR_DATE';
    const body = h('div');
    const draw = () => clear(body).append(citeBlock(bib, style));
    draw();
    box.append(...[
      h('h2', null, title),
      sub ? h('div', { class: 'muted', style: { marginTop: '-6px', marginBottom: '12px' }, html: sub }) : null,
      warn ? h('div', { class: 'warn' }, warn) : null,
      h('div', { class: 'row', style: { marginBottom: '10px' } }, h('span', { class: 'label' }, 'Style'), styleSelect(bib, v => { style = v; draw(); })),
      body,
      bibFiles(bib, paths),
      bib.bibtex ? h('details', null, h('summary', { class: 'label', style: { cursor: 'pointer', marginTop: '12px' } }, 'BibTeX and RIS'),
        h('pre', { class: 'bibtex' }, bib.bibtex), bib.ris ? h('pre', { class: 'bibtex' }, bib.ris) : null) : null,
      h('div', { class: 'foot' }, h('button', { class: 'btn fill', onclick: close }, 'Close'))].filter(Boolean));
  });
}

function escHtml(s) { return (s || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;'); }

async function citeChapter(d, c) {
  try {
    const r = await api(`doc/${d.id}/chapter?index=${c.index}`);
    const eds = (r.editors || '').split(';').map(x => x.trim()).filter(Boolean).join(', ');
    citeModal('Cite this chapter', `Book section in <em>${escHtml(r.bookTitle)}</em>${eds ? ', edited by ' + escHtml(eds) : ''}${r.printedPages ? ', pp. ' + escHtml(r.printedPages) : ''}`,
      r.bib, { ris: `doc/${d.id}/export/chapter?index=${c.index}&format=ris`, bib: `doc/${d.id}/export/chapter?index=${c.index}&format=bib` },
      !r.authors ? 'The chapter’s author is not set yet, so the book’s editors are used. Add the author in the app’s chapter list.' : (!r.printedPages ? 'The chapter’s printed pages are not set; add them in the app’s chapter list for a complete reference.' : ''));
  } catch (e) { fail(e); }
}

async function citePart(folder, p) {
  try {
    const pd = await api(`doc/${p.id}`);
    citeModal('Cite this chapter', `Book section in <em>${escHtml(folder.title)}</em>`, pd.bib,
      { ris: `doc/${p.id}/export/ris`, bib: `doc/${p.id}/export/bib` },
      !p.author || p.author === 'Unknown Author' ? 'The chapter’s author is not set. Open the chapter and use Edit details.' : '');
  } catch (e) { fail(e); }
}

function chapterExportMenu(d, c) {
  const q = `doc/${d.id}/export/chapter?index=${c.index}`;
  return menuButton('Export ▾', [
    ['Chapter PDF', 'Only this chapter’s pages', () => download(q + '&format=pdf', 'Making the chapter PDF…')],
    ['RIS (.ris)', 'Book section for Zotero, EndNote, Mendeley', () => download(q + '&format=ris', 'Preparing RIS…')],
    ['BibTeX (.bib)', '@incollection with the book, editors and pages', () => download(q + '&format=bib', 'Preparing BibTeX…')],
    ['Notes (Markdown)', c.notes ? `${c.notes} note${c.notes === 1 ? '' : 's'} from this chapter` : 'No notes in this chapter yet', () => download(q + '&format=notes', 'Preparing the notes…')],
    ['Everything (.zip)', 'Notes, chapter PDF, BibTeX and cover', () => download(q, 'Exporting the chapter…')],
  ], 'btn quiet');
}

function partExportMenu(p) {
  return menuButton('Export ▾', [
    ['Chapter file', `The ${p.fileType} itself`, () => download(`doc/${p.id}/file?download=1`, 'Preparing the file…')],
    ['RIS (.ris)', 'Book section for Zotero, EndNote, Mendeley', () => download(`doc/${p.id}/export/ris`, 'Preparing RIS…')],
    ['BibTeX (.bib)', '@incollection with the book and editors', () => download(`doc/${p.id}/export/bib`, 'Preparing BibTeX…')],
    ['Notes (Markdown)', p.highlights ? `${p.highlights} note${p.highlights === 1 ? '' : 's'}` : 'No notes yet', () => download(`doc/${p.id}/export/notes`, 'Preparing the notes…')],
    ['Everything (.zip)', 'File, notes, overview, BibTeX and cover', () => download(`doc/${p.id}/export/bundle`, 'Preparing the bundle…')],
  ], 'btn quiet');
}

// ------------------------------------------------------------------ look up details online

/**
 * “Look up details” inside the editor. Runs on the tablet only when pressed, then shows what was
 * found next to what is filled in; nothing changes until Apply (and then Save).
 */
function lookupPanel(ctx) {
  const panel = h('div', { class: 'lookpanel' });
  const status = h('div', { class: 'muted', style: { fontSize: '13px' } });
  const out = h('div');
  const btn = h('button', { class: 'btn fill', type: 'button' }, 'Look up details');
  const byTitle = h('button', { class: 'btn', type: 'button' }, 'Search by title');
  const ident = h('input', { type: 'text', placeholder: 'DOI, ISBN, PMID or arXiv ID', style: { width: '220px' } });
  const byIdent = h('button', { class: 'btn', type: 'button' }, 'Look up this ID');
  const fromZotero = h('button', { class: 'btn', type: 'button', title: 'Compare with the linked Zotero item' }, 'From Zotero');
  byIdent.addEventListener('click', async () => {
    if (!ident.value.trim()) { ident.focus(); return; }
    byIdent.disabled = true; clear(out); status.textContent = 'Looking up…';
    try { const r = await api('zotero/lookup', { method: 'POST', json: { identifier: ident.value.trim() }, timeout: 60000 }); status.textContent = ''; compareView(r.found); }
    catch (e) { status.textContent = e.message || String(e); }
    byIdent.disabled = false;
  });
  ident.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); byIdent.click(); } });
  fromZotero.addEventListener('click', async () => {
    clear(out); status.textContent = 'Reading the Zotero item…';
    try {
      const c = await api(`zotero/doc/${ctx.d.id}`);
      if (!c.connected) { status.textContent = 'Zotero is not connected (Settings ▸ Zotero).'; return; }
      if (!c.linked || !c.item) { status.textContent = 'Not linked to a Zotero item yet — link it in the Info side panel or the Zotero tab.'; return; }
      status.textContent = ''; compareView(c.item.found);
    } catch (e) { status.textContent = e.message || String(e); }
  });
  const hint = () => {
    const ids = ['DOI', 'ISBN', 'ISSN'].filter(k => ctx.inputs[k] && ctx.inputs[k].value.trim());
    return ids.length ? `Uses the ${ids.join(', ')} — Crossref, DataCite, Open Library and Google Books` : 'No DOI, ISBN or ISSN yet: searches by title and author';
  };
  const sub = h('span', { class: 'muted', style: { fontSize: '12px' } }, hint());
  Object.values(ctx.inputs).forEach(i => i.addEventListener('input', () => { sub.textContent = hint(); }));
  const run = async search => {
    btn.disabled = byTitle.disabled = true; clear(out);
    status.textContent = search ? 'Searching by title…' : 'Looking up…';
    try {
      const fields = {}; Object.entries(ctx.inputs).forEach(([k, i]) => { fields[k] = i.value; });
      const r = await api(`doc/${ctx.d.id}/lookup`, { method: 'POST', json: { fields, title: ctx.mainTitle(), author: ctx.a.value, search }, timeout: 60000 });
      status.textContent = r.note || '';
      if (r.found) compareView(r.found);
      else if (r.candidates && r.candidates.length) candidatesView(r.candidates);
      else status.textContent = 'Nothing was found.';
    } catch (e) { status.textContent = e.message || String(e); }
    btn.disabled = byTitle.disabled = false;
  };
  btn.addEventListener('click', () => run(false));
  byTitle.addEventListener('click', () => run(true));

  const candidatesView = list => {
    clear(out).append(h('div', { class: 'cands' }, list.map(c => h('button', { class: 'cand', type: 'button', onclick: () => { status.textContent = `Chosen: ${c.label}`; compareView(c.found); } },
      h('b', null, c.label), h('span', null, c.detail)))));
  };

  const compareView = found => {
    const rows = [];
    const cur = ctx.current();
    const push = (key, label, now, fnd) => { if ((fnd || '').trim()) rows.push({ key, label, now: (now || '').trim(), found: fnd.trim() }); };
    if (found.author) push(ctx.folder ? 'EDITOR' : 'AUTHOR', ctx.folder ? 'Editor(s)' : 'Author(s)', ctx.a.value, found.author.split(';').map(x => x.trim()).filter(Boolean).join('; '));
    Object.entries(found.fields || {}).forEach(([k, v]) => {
      if (k === 'CITEKEY' || (ctx.folder && k === 'EDITOR' && found.author)) return;
      if (k !== 'TITLE' && !ctx.inputs[k] && !(ctx.folder && k === 'EDITOR')) return;
      push(k, ctx.labels[k] || k, cur[k], v);
    });
    if (found.abstract) push('ABSTRACT', 'Abstract', ctx.s.value, found.abstract);
    if (found.entryType) push('TYPE', 'Type', cur.TYPE, found.entryType);
    rows.forEach(r => { r.same = sameValue(r.key, r.now, r.found); r.use = !r.same && !r.now; });
    const diff = rows.filter(r => !r.same), same = rows.filter(r => r.same);
    const show = (k, v) => k === 'TYPE' ? (TYPE_LABELS[v] || v || '—') : (v || '—');
    const table = h('div', { class: 'cmp' },
      h('div', { class: 'cmph' }, h('span', null, 'Field'), h('span', null, 'Now'), h('span', null, 'Found'), h('span', null, '')));
    diff.forEach(r => {
      const keep = h('button', { type: 'button', class: 'chip' }, r.now ? 'Keep' : 'Leave empty');
      const use = h('button', { type: 'button', class: 'chip' }, r.now ? 'Use new' : 'Fill in');
      const paint = () => { keep.classList.toggle('on', !r.use); use.classList.toggle('on', r.use); line.classList.toggle('chosen', r.use); };
      keep.onclick = () => { r.use = false; paint(); };
      use.onclick = () => { r.use = true; paint(); };
      const line = h('div', { class: 'cmpr' + (r.key === 'ABSTRACT' ? ' long' : '') },
        h('span', { class: 'label' }, r.label), h('span', { class: 'now' + (r.now ? '' : ' blank') }, show(r.key, r.now)), h('span', { class: 'fnd' }, show(r.key, r.found)),
        h('span', { class: 'row', style: { gap: '4px', flexWrap: 'nowrap' } }, keep, use));
      paint();
      table.append(line);
    });
    const allNew = () => { diff.forEach(r => { r.use = true; }); compareRedraw(); };
    const onlyEmpty = () => { diff.forEach(r => { r.use = !r.now; }); compareRedraw(); };
    const compareRedraw = () => { table.querySelectorAll('.cmpr').forEach((ln, i) => { const r = diff[i]; ln.classList.toggle('chosen', r.use); const [k, u] = ln.querySelectorAll('.chip'); k.classList.toggle('on', !r.use); u.classList.toggle('on', r.use); }); };
    const apply = () => {
      const chosen = diff.filter(r => r.use);
      ctx.apply(chosen);
      clear(out); status.textContent = chosen.length ? `Filled in ${chosen.length} field${chosen.length === 1 ? '' : 's'} — check them, then Save.` : 'Nothing changed.';
    };
    clear(out).append(
      h('div', { class: 'muted', style: { fontSize: '12px', margin: '4px 0 6px' } },
        `From ${(found.sources || []).join(', ') || 'the lookup'} · ${diff.length} differ${diff.length === 1 ? 's' : ''}${same.length ? ` · ${same.length} already match` : ''}`),
      diff.length ? table : h('div', { class: 'muted' }, 'Everything found already matches what is filled in.'),
      diff.length ? h('div', { class: 'row', style: { marginTop: '8px' } },
        h('button', { class: 'btn quiet', type: 'button', onclick: onlyEmpty }, 'Only fill empty'),
        h('button', { class: 'btn quiet', type: 'button', onclick: allNew }, 'Use all new'),
        h('span', { style: { flex: '1' } }),
        h('button', { class: 'btn', type: 'button', onclick: () => { clear(out); status.textContent = ''; } }, 'Discard'),
        h('button', { class: 'btn fill', type: 'button', onclick: apply }, 'Apply chosen')) : '');
  };

  panel.append(h('div', { class: 'label' }, 'Look up online — DOI, ISBN, ISSN or title'),
    h('div', { class: 'row' }, btn, byTitle, sub),
    h('div', { class: 'row', style: { marginTop: '6px' } }, ident, byIdent, fromZotero), status, out);
  return panel;
}

function normText(s) { return (s || '').normalize('NFD').replace(/\p{M}/gu, '').toLowerCase().replace(/[^\p{L}\p{N}]+/gu, ' ').trim(); }
function isbn13(s) {
  const d = (s || '').replace(/[^0-9Xx]/g, '').toUpperCase();
  if (d.length !== 10) return d;
  const core = '978' + d.slice(0, 9);
  let sum = 0; for (let i = 0; i < 12; i++) sum += (+core[i]) * (i % 2 ? 3 : 1);
  return core + ((10 - sum % 10) % 10);
}
function sameValue(key, a, b) {
  if (['AUTHOR', 'EDITOR', 'TRANSLATOR'].includes(key)) {
    const fams = s => (s || '').split(/;|&| and /).map(n => n.trim()).filter(Boolean)
      .map(n => normText(n.includes(',') ? n.split(',')[0] : n.split(/\s+/).pop())).filter(Boolean).sort().join('|');
    return fams(a) === fams(b);
  }
  if (['EDITION', 'VOLUME', 'ISSUE'].includes(key)) { const n = x => ((x || '').match(/\d+/) || [normText(x)])[0]; return n(a) === n(b); }
  if (key === 'ISBN') return isbn13(a) === isbn13(b);
  if (key === 'DOI') { const c = x => (x || '').trim().toLowerCase().replace(/^(?:https?:\/\/)?(?:dx\.)?doi\.org\//, '').replace(/^doi:\s*/, ''); return c(a) === c(b); }
  if (key === 'ABSTRACT') return normText(a).slice(0, 200) === normText(b).slice(0, 200);
  if (key === 'LANGUAGE') return normText(a).slice(0, 2) === normText(b).slice(0, 2);
  return normText(a) === normText(b);
}

// ------------------------------------------------------------------ all notes

let notesCache = null;
async function showNotes(parts) {
  // The vault view (nview.js), unless the plain list was chosen.
  if ((parts && parts.length > 1) || localGet('ml.notesView', 'vault') !== 'list') return showVault(parts && parts.length ? parts : ['notes']);
  vault = null;
  const app = clear(document.getElementById('app'));
  app.appendChild(header());
  const main = h('main', null, h('div', { id: 'noteslist' }, h('div', { class: 'loading', style: { position: 'static', height: '200px' } }, h('div', { class: 'spin' }))));
  app.appendChild(main);
  try {
    const [lib, all] = await Promise.all([loadLibrary(), api('highlights')]);
    notesCache = { docs: Object.fromEntries(lib.map(d => [d.id, d])), list: all.highlights || [] };
  } catch (e) { fail(e); return; }
  renderNotesList();
}

function renderNotesList() {
  if (vault && document.body.contains(vault.root)) { drawVault(); return; }
  const box = document.getElementById('noteslist'); if (!box || !notesCache) return;
  clear(box);
  const q = norm(state.query.trim().replace(/^#/, ''));
  const terms = q ? q.split(/\s+/) : [];
  const hits = notesCache.list.filter(n => !terms.length || terms.every(t => norm([n.title, n.highlightedText, n.userNotes, n.tags, n.documentTitle, n.documentAuthor, n.chapterTitle].join(' ')).includes(t)));
  box.append(h('div', { class: 'toolbar' }, h('div', { class: 'label' }, `${hits.length} note${hits.length === 1 ? '' : 's'}${terms.length ? ' match' : ''}`), h('span', { style: { flex: 1 } }),
    h('button', { class: 'btn', title: 'Tree, note page and graph', onclick: () => { localSet('ml.notesView', 'vault'); showNotes(['notes']); } }, 'Vault view')));
  if (!hits.length) { box.append(h('div', { class: 'empty' }, h('h2', null, terms.length ? 'No notes match' : 'No notes yet'))); return; }
  const groups = new Map();
  hits.forEach(n => { if (!groups.has(n.documentId)) groups.set(n.documentId, []); groups.get(n.documentId).push(n); });
  const ordered = [...groups.entries()].sort((a, b) => Math.max(...b[1].map(n => n.created)) - Math.max(...a[1].map(n => n.created)));
  ordered.forEach(([docId, notes]) => {
    const d = notesCache.docs[docId];
    notes.sort((a, b) => a.pageNumber - b.pageNumber);
    box.append(h('div', { class: 'notes-book section' },
      h('h3', { onclick: () => { location.hash = `#/book/${docId}`; } }, notes[0].documentTitle),
      h('div', { class: 'muted' }, notes[0].documentAuthor, ` · ${notes.length} note${notes.length === 1 ? '' : 's'}`),
      notes.map(n => noteItem(n, d, () => showNotes()))));
  });
}

// ------------------------------------------------------------------ uploads (drag & drop)

let dragDepth = 0, dragOut = false;
function hasFiles(e) { return e.dataTransfer && [...(e.dataTransfer.types || [])].includes('Files'); }
window.addEventListener('dragenter', e => {
  if (dragOut || !hasFiles(e) || readerOpen || coverTake || state.writing || (typeof wcDropTarget !== 'undefined' && wcDropTarget)) return;
  tagCache = null;
  e.preventDefault(); dragDepth++;
  const image = state.currentDoc && [...(e.dataTransfer.items || [])].some(i => i.kind === 'file' && /^image\//.test(i.type));
  const onItem = state.currentDoc && !state.currentDoc.folder && !state.currentDoc.placeholder && document.querySelector('.book');
  document.querySelector('#drop .drop-title').textContent = image ? `Drop to make this the cover of “${state.currentDoc.title}”` : onItem ? `Drop to add the file to “${state.currentDoc.title}”` : state.uploadFolder ? `Drop to add chapters to “${state.uploadFolder.title}”` : 'Drop to add to the library';
  document.getElementById('drop').classList.toggle('thin', !!document.getElementById('shelf'));
  document.getElementById('drop-sub').textContent = document.getElementById('shelf') ? 'Drop on a book to add the file to it (another edition, notes…), or anywhere else for a new item' : state.uploadFolder ? 'Each file becomes a chapter, in the order dropped' : `Adds as ${state.tab === 'dispatches' || state.category === 'DISPATCH' ? 'dispatches' : state.category === 'ARTICLE' ? 'articles' : 'books'} · PDF · EPUB · DAISY · HTML · Markdown · text`;
  document.getElementById('drop').hidden = false;
});
/** The library card under the pointer (a file dropped there is added to that item). */
function cardUnder(e) {
  if (!document.getElementById('shelf')) return null;
  const el = document.elementsFromPoint(e.clientX, e.clientY).find(x => x.classList && x.classList.contains('card') && x.dataset.pick);
  if (!el) return null;
  const d = state.docs.find(x => String(x.id) === el.dataset.pick);
  return d && !d.folder && !d.placeholder ? { el, d } : null;
}
let dropCard = null;
window.addEventListener('dragover', e => {
  if (!dragOut && hasFiles(e)) {
    e.preventDefault(); e.dataTransfer.dropEffect = 'copy';
    const c = cardUnder(e);
    if ((c && c.el) !== dropCard) {
      if (dropCard) dropCard.classList.remove('dropon');
      dropCard = c ? c.el : null;
      if (dropCard) dropCard.classList.add('dropon');
      const t = document.querySelector('#drop .drop-title');
      if (t && document.getElementById('shelf')) t.textContent = c ? `Add to “${c.d.title}”` : 'Drop to add to the library';
    }
  }
});
window.addEventListener('dragleave', e => { if (!hasFiles(e)) return; dragDepth = Math.max(0, dragDepth - 1); if (!dragDepth) { document.getElementById('drop').hidden = true; if (dropCard) { dropCard.classList.remove('dropon'); dropCard = null; } } });
window.addEventListener('drop', e => {
  if (!hasFiles(e)) return;
  e.preventDefault(); dragDepth = 0; document.getElementById('drop').hidden = true;
  if (dropCard) { dropCard.classList.remove('dropon'); dropCard = null; }
  if (typeof wcDropTarget !== 'undefined' && wcDropTarget) { wcDropTarget([...e.dataTransfer.files]); return; }   // the convert dialog takes them
  if (readerOpen || state.writing) return;
  let files = [...e.dataTransfer.files];
  // Dropped on a book in the library: the files are added to that item.
  const onCard = cardUnder(e);
  if (onCard && files.length) { uploadItemFiles(onCard.d, files, () => {}); return; }
  // An image dropped on a book's page (or into the cover dialog) becomes its cover.
  const image = files.find(isImageFile);
  if (coverTake) { if (image) coverTake(image); else toast('Drop an image file (JPEG, PNG, WebP…)'); return; }
  if (image && state.currentDoc) { changeCover(state.currentDoc, image); files = files.filter(f => !isImageFile(f)); }
  // On a book's page, files are added to that item (another edition, notes…), not imported as new items.
  if (state.currentDoc && !state.currentDoc.folder && !state.currentDoc.placeholder && document.querySelector('.book') && files.length && !files.every(f => /\.ris$/i.test(f.name))) {
    const d0 = state.currentDoc; uploadItemFiles(d0, files.filter(f => !/\.ris$/i.test(f.name)), () => showBook(d0.id)); files = files.filter(f => /\.ris$/i.test(f.name));
  }
  const ris = files.filter(f => /\.ris$/i.test(f.name));
  if (ris.length) {
    files = files.filter(f => !/\.ris$/i.test(f.name));
    if (state.currentBook) ris[0].text().then(async text => {
      try { const r = await api(`doc/${state.currentBook}/ris`, { method: 'POST', json: { text, overwrite: false } }); toast(`Filled ${r.risFilled || 0} fields from ${ris[0].name}`); showBook(state.currentBook); } catch (err) { fail(err); }
    });
    else toast('Open a book first, then drop its .ris file on its page');
  }
  const decks = files.filter(f => isPresentationFile(f) || (state.tab === 'presentations' && /\.pdf$/i.test(f.name)));
  if (decks.length) { files = files.filter(f => !decks.includes(f)); uploadDecks(decks); }
  if (files.length) uploadFiles(files);
});

const uploadQueue = [];
let uploading = false;
function uploadPanel() {
  const p = document.getElementById('uploads');
  if (!p.firstChild) {
    const cat = h('span', { class: 'row', style: { gap: '4px' } });
    const drawCat = () => clear(cat).append(
      h('button', { class: 'chip' + (state.category !== 'ARTICLE' && state.category !== 'DISPATCH' ? ' on' : ''), onclick: () => { state.category = 'BOOK'; localSet('ml.uploadCategory', 'BOOK'); drawCat(); } }, 'Book'),
      h('button', { class: 'chip' + (state.category === 'ARTICLE' ? ' on' : ''), onclick: () => { state.category = 'ARTICLE'; localSet('ml.uploadCategory', 'ARTICLE'); drawCat(); } }, 'Article'),
      h('button', { class: 'chip' + (state.category === 'DISPATCH' ? ' on' : ''), title: 'Dispatches: deleted after 7 days unless you take notes in it', onclick: () => { state.category = 'DISPATCH'; localSet('ml.uploadCategory', 'DISPATCH'); drawCat(); } }, 'Dispatch'));
    drawCat();
    p.append(h('div', { class: 'uh' }, 'Adding to the library', h('span', { class: 'spacer' }), cat,
      h('button', { class: 'btn quiet', style: { padding: '2px 6px', marginLeft: '4px' }, onclick: () => { if (!uploading) { clear(p); p.hidden = true; } } }, '×')),
      h('div', { id: 'uplist' }));
  }
  p.hidden = false;
  return document.getElementById('uplist');
}

/**
 * Dispatches, the temporary reading inbox, laid out as an old-style newspaper front page: a masthead
 * with the date, the newest story with a photo as the lead (its first picture, large), and the rest in
 * ruled columns. Each story says when it goes; Keep moves it to Articles now, Delete removes it.
 */
function renderDispatches(shelf, toolbar, tagbar, docs) {
  const file = h('input', { type: 'file', multiple: true, accept: '.html,.htm,.xhtml,.pdf,.epub', hidden: true });
  file.addEventListener('change', () => { if (file.files.length) uploadFiles([...file.files], 'DISPATCH'); file.value = ''; });
  clear(toolbar).append(
    h('div', { class: 'label' }, `${docs.length} in Dispatches`),
    h('div', { class: 'spacer' }),
    h('button', { class: 'btn', title: 'Web pages (.html, e.g. saved with SingleFile), PDFs or EPUBs', onclick: () => file.click() }, '+ Add to Dispatches'), file);
  clear(tagbar);
  clear(shelf);
  const today = new Date().toLocaleDateString('en-GB', { weekday: 'long', day: 'numeric', month: 'long', year: 'numeric' });
  const paper = h('div', { class: 'paper' },
    h('header', { class: 'masthead' },
      h('div', { class: 'ears' },
        h('span', null, `No. ${docs.length}`),
        h('span', { class: 'motto' }, 'All the news fit to keep for a week'),
        h('span', null, 'Kept 7 days')),
      h('h1', null, 'The Dispatches'),
      h('div', { class: 'dateline' }, h('span', null, today), h('span', null, 'Notes keep a story for good'))));
  shelf.append(paper);
  if (!docs.length) {
    paper.append(h('div', { class: 'press-empty' }, h('h2', null, 'No news today'),
      h('p', null, 'Drop an .html or .pdf file here, use “+ Add to Dispatches”, or share a page to the app on the tablet and choose Dispatch.')));
    return;
  }
  const sorted = docs.slice().sort((a, b) => b.dateAdded - a.dateAdded);
  const lead = sorted.find(d => d.photo) || sorted[0];
  const rest = sorted.filter(d => d !== lead);
  const story = (d, big) => {
    const open = () => { location.hash = canRead(d) ? `#/read/${d.id}` : `#/book/${d.id}`; };
    let confirming = false;
    const del = h('button', { class: 'press-act', onclick: async e => {
      e.stopPropagation();
      if (!confirming) { confirming = true; del.textContent = 'Delete for good?'; del.classList.add('sure'); return; }
      try { await api(`doc/${d.id}`, { method: 'DELETE' }); toast('Deleted'); showLibrary(); } catch (err) { fail(err); }
    } }, 'Delete');
    const by = (d.displayAuthor || d.author) && d.author !== 'Unknown Author' ? (d.displayAuthor || d.author) : '';
    const kicker = d.kicker || `${d.fileType} · saved ${new Date(d.dateAdded).toLocaleDateString('en-GB', { day: 'numeric', month: 'short' })}`;
    const el = h('article', { class: 'story' + (big ? ' lead' : ''), onclick: open },
      h('div', { class: 'kicker' }, kicker),
      h('h2', null, d.title),
      by ? h('div', { class: 'by' }, 'By ' + by) : null,
      (() => {
        const fig = d.photo ? h('figure', null, h('img', { src: coverUrl(d), alt: '', loading: 'lazy' })) : null;
        const ex = d.excerpt ? h('p', { class: 'excerpt' }, d.excerpt) : null;
        // The lead: photo and text side by side, divided by a rule.
        return big ? h('div', { class: 'lead-body' + (fig ? ' with-photo' : '') }, fig, ex) : [fig, ex];
      })(),
      h('div', { class: 'foot' },
        h('span', { class: 'status' + (d.highlights > 0 ? ' kept' : '') }, dispatchStatus(d)),
        h('span', { class: 'acts' },
          h('button', { class: 'press-act', onclick: e => { e.stopPropagation(); open(); } }, 'Read'),
          h('button', { class: 'press-act', title: 'Move it to Articles now, for good', onclick: async e => {
            e.stopPropagation();
            try { await api(`doc/${d.id}`, { method: 'PATCH', json: { category: 'ARTICLE' } }); toast('Kept: now in Articles'); showLibrary(); } catch (err) { fail(err); }
          } }, 'Keep'),
          del)));
    onContext(el, () => docMenu(d, () => showLibrary()));
    return el;
  };
  paper.append(story(lead, true));
  if (rest.length) paper.append(h('div', { class: 'press-cols' }, rest.map(d => story(d, false))));
}

function uploadFiles(files, category) {
  const list = uploadPanel();
  const cat = category || (state.tab === 'dispatches' ? 'DISPATCH' : state.category);
  files.forEach(f => {
    const bar = h('i'), status = h('div', { class: 's' }, 'Waiting · ' + fmtSize(f.size));
    const item = h('div', { class: 'ui' }, h('div', { class: 'n' }, f.name), h('div', { class: 'p' }, bar), status);
    list.prepend(item);
    uploadQueue.push({ f, bar, status, category: cat, folder: state.uploadFolder ? state.uploadFolder.id : null });
  });
  pump();
}

function pump() {
  if (uploading || !uploadQueue.length) return;
  uploading = true;
  const job = uploadQueue.shift();
  const xhr = new XMLHttpRequest();
  xhr.open('POST', `/api/upload?name=${encodeURIComponent(job.f.name)}&category=${job.category || state.category}${job.folder ? '&folder=' + job.folder : ''}`);
  xhr.setRequestHeader('X-Marginalia', '1');
  xhr.setRequestHeader('Content-Type', 'application/octet-stream');
  xhr.upload.onprogress = e => {
    if (!e.lengthComputable) return;
    const p = e.loaded / e.total;
    job.bar.style.width = (p * 100).toFixed(1) + '%';
    job.status.textContent = p < 1 ? `Sending · ${pct(p)}% of ${fmtSize(e.total)}` : 'Reading title, author and cover on the tablet…';
  };
  xhr.onload = () => {
    let data = {}; try { data = JSON.parse(xhr.responseText); } catch (_) {}
    if (xhr.status === 401) { showLogin(); }
    if (xhr.status >= 200 && xhr.status < 300) {
      job.bar.style.width = '100%';
      job.status.textContent = `Added: ${data.title || job.f.name}${data.displayAuthor ? ' — ' + data.displayAuthor : ''}`;
      if (data.lookalike) offerAttach(data, job);
      refreshAfterUpload();
    } else {
      job.bar.style.background = '#fff'; job.status.textContent = 'Failed: ' + (data.error || xhr.status);
    }
    uploading = false; pump(); hideUploadsLater();
  };
  xhr.onerror = () => { job.status.textContent = 'Failed: the tablet did not answer.'; uploading = false; pump(); };
  xhr.send(job.f);
}

let hideTimer = 0;
function hideUploadsLater() {
  clearTimeout(hideTimer);
  hideTimer = setTimeout(() => { if (!uploading && !uploadQueue.length) { const p = document.getElementById('uploads'); clear(p); p.hidden = true; } }, 12000);
}

let refreshTimer = 0;
function refreshAfterUpload() {
  clearTimeout(refreshTimer);
  refreshTimer = setTimeout(async () => {
    if (document.getElementById('shelf')) { try { await loadLibrary(); renderShelf(); } catch (_) {} }
    else if (state.uploadFolder && !uploading && !uploadQueue.length) { showBook(state.uploadFolder.id); }
  }, 400);
}

// ------------------------------------------------------------------ reader (shared)

let readerOpen = null;   // { kind, destroy(), ... }
/** Ctrl/⌘ + scroll wheel (and a trackpad's pinch, which comes as one) in the reader: bigger or smaller text (EPUB), zoom (PDF). */
let readerWheelSum = 0, readerWheelAt = 0;
function readerWheel(e) {
  if (!readerOpen || !(e.ctrlKey || e.metaKey) || !readerOpen.bigger) return;
  e.preventDefault();
  const now = performance.now();   // not e.timeStamp: a book page (iframe) keeps its own clock
  if (now - readerWheelAt > 400) readerWheelSum = 0;
  readerWheelAt = now;
  readerWheelSum += e.deltaMode === 1 ? e.deltaY * 33 : e.deltaY;   // lines → pixels
  if (Math.abs(readerWheelSum) < 60) return;   // one step per wheel notch, not one per tiny trackpad event
  (readerWheelSum < 0 ? readerOpen.bigger : readerOpen.smaller)();
  readerWheelSum = 0;
}
window.addEventListener('wheel', readerWheel, { passive: false });

let rsPoll = 0;
function closeReader() {
  clearInterval(rsPoll); rsPoll = 0;
  rsListeners.clear();
  if (readerOpen) { try { readerOpen.destroy(); } catch (_) {} readerOpen = null; }
  document.removeEventListener('keydown', readerKeys);
}

function readerKeys(e) {
  if (!readerOpen || e.target.closest('input, textarea, .modal, [contenteditable="true"]')) return;
  // + and − (with or without Ctrl/⌘): bigger or smaller text (EPUB), or zoom (PDF), not the browser's zoom
  if (!e.altKey && (e.key === '+' || e.key === '=' || e.key === '-' || e.key === '−') && (!e.shiftKey || e.key === '+')) {
    const fn = e.key === '-' || e.key === '−' ? readerOpen.smaller : readerOpen.bigger;
    if (fn) { e.preventDefault(); fn(); return; }
  }
  if (e.key === 'ArrowRight' || e.key === 'PageDown') { readerOpen.next && readerOpen.next(); e.preventDefault(); }
  if (e.key === 'ArrowLeft' || e.key === 'PageUp') { readerOpen.prev && readerOpen.prev(); e.preventDefault(); }
  if (e.key === 'Escape' && !document.querySelector('.scrim')) history.back();
  if ((e.key === 'p' || e.key === 'P') && !e.ctrlKey && !e.metaKey && !e.altKey && readerOpen.pdfPeek) { e.preventDefault(); readerOpen.pdfPeek(); }
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'f') { e.preventDefault(); if (window.paletteBook && typeof openPalette === 'function') openPalette({ book: true }); else if (readerOpen.openSearch) readerOpen.openSearch(); }
}

async function openReader(id, params) {
  const app = clear(document.getElementById('app'));
  const titleB = h('b', null, '…'), placeS = h('span', null, '');
  const side = h('aside', { class: 'rside', hidden: localGet('ml.side', '1') !== '1' });
  const lside = h('aside', { class: 'lside', hidden: localGet('ml.info', '0') !== '1' });
  const mainArea = h('div', { class: 'rmain' }, h('div', { class: 'loading', id: 'rload' }, h('div', { class: 'spin' }), h('div', { id: 'rloadmsg' }, 'Opening the book…')));
  const status = h('div', { class: 'rstatus' });
  const zoomBox = h('span', { class: 'row', style: { gap: '4px' } });
  const sideTabs = { toc: null, notes: null, search: null };
  let infoBtn = null, infoCtx = null;
  let sideMode = localGet('ml.sideMode', 'notes');
  const bar = h('div', { class: 'rbar' },
    h('button', { class: 'btn', onclick: () => { if (history.length > 1) history.back(); else location.hash = `#/book/${id}`; }, title: 'Back (Esc)' }, '←'),
    infoBtn = h('button', { class: 'btn' + (localGet('ml.info', '0') === '1' ? ' fill' : ''), title: 'Details of this book or article', onclick: () => {
      lside.hidden = !lside.hidden; localSet('ml.info', lside.hidden ? '0' : '1'); infoBtn.classList.toggle('fill', !lside.hidden);
      if (!lside.hidden && !lside.firstChild && infoCtx) lside.append(infoPanel(infoCtx));
    } }, 'Info'),
    h('div', { class: 'rt' }, titleB, placeS),
    // How it looks (text, type, zoom) · about the book · the side panels.
    zoomBox,
    h('span', { class: 'rsep' }),
    h('div', { class: 'rseg', title: 'The panel on the right' },
      sideTabs.search = h('button', { class: 'btn', title: 'Search in this book (Ctrl/⌘-F)', onclick: () => toggleSide('search') }, 'Search'),
      sideTabs.toc = h('button', { class: 'btn', title: 'The table of contents', onclick: () => toggleSide('toc') }, 'Contents'),
      sideTabs.notes = h('button', { class: 'btn', title: 'Your notes in this book', onclick: () => toggleSide('notes') }, 'Notes')));
  zoomBox.classList.add('rgroup');
  const readerRoot = h('div', { class: 'reader' }, bar, h('div', { class: 'rbody' }, lside, mainArea, side), status);
  app.append(readerRoot);
  applyReaderChrome(readerRoot);
  document.addEventListener('keydown', readerKeys);

  let d;
  try { d = await api(`doc/${id}`); } catch (e) {
    fail(e);
    const m = document.getElementById('rloadmsg'); if (m) m.textContent = 'Could not open the book: ' + (e.message || e);
    const sp = document.querySelector('#rload .spin'); if (sp) sp.remove();
    return;
  }
  if (d.folder) { if (d.resumeId) location.replace(`#/read/${d.resumeId}`); else location.replace(`#/book/${d.id}`); return; }
  titleB.textContent = d.title;
  const nav = d.folderNav;
  if (nav) {
    bar.insertBefore(h('span', { class: 'row', style: { gap: '2px' } },
      h('button', { class: 'btn quiet', disabled: !nav.prev, title: nav.prev ? 'Previous chapter: ' + nav.prev.title : '', onclick: () => { location.hash = `#/read/${nav.prev.id}`; } }, '‹ Ch.'),
      h('a', { class: 'mono', href: `#/book/${nav.id}`, style: { fontSize: '11px', textDecoration: 'none' }, title: nav.title }, `${nav.number}/${nav.count}`),
      h('button', { class: 'btn quiet', disabled: !nav.next, title: nav.next ? 'Next chapter: ' + nav.next.title : '', onclick: () => { location.hash = `#/read/${nav.next.id}`; } }, 'Ch. ›')), zoomBox);
  }
  document.title = d.title + ' · Marginalia Lectoris';

  // The book's other edition (its PDF and its EPUB): the notes of both, and a button from one to the other.
  let pageMap = null;
  try { pageMap = await api(`doc/${d.id}/pagemap`); } catch (_) {}
  const ed = sharedEditions(d, pageMap);
  const ctx = {
    d, side, mainArea, status, zoomBox, placeS, nav, pageMap, shared: ed.place, otherEdition: ed.other,
    notes: (d.highlightList || []).slice(),
    tocItems: [],
    sideMode: () => sideMode,
    renderSide: null,
  };
  // "Book": what belongs to the book itself rather than to how it is shown.
  const bookItems = [
    isPdf(d) ? ['Page numbers…', 'Say which printed page a PDF page is; the rest follows', () => { if (ctx.pageNumbers) ctx.pageNumbers(); else toast('The book is still opening'); }] : null,
    isPdf(d) ? ['Make an EPUB of it…', 'In the book workshop: the PDF beside the EPUB made from it, to check, edit and save as another edition', () => { location.hash = `#/workshop?doc=${d.id}`; }] : null,
    ['Book page', 'Details, chapters and authors, files, citation', () => { location.hash = `#/book/${nav ? nav.id : d.id}`; }],
    ['Its notes', 'This book in the Notes view: overview page, links, export', () => { location.hash = `#/notes/b/${d.id}`; }],
    EMBEDDED ? ['Notes view to the side', 'Open this book’s notes in the other pane', () => parent.postMessage({ ml: 'open', hash: `#/notes/b/${d.id}`, side: true }, location.origin)] : null,
    EMBEDDED ? ['Writing to the side', 'Open the writing documents in the other pane', () => parent.postMessage({ ml: 'open', hash: '#/writing', side: true }, location.origin)] : null,
  ].filter(Boolean);
  const bookMenu = menuButton('Book ▾', bookItems, 'btn');
  bookMenu.classList.add('right');
  bar.insertBefore(bookMenu, bar.querySelector('.rsep'));
  window.paletteContext = [
    ['Search in this text', 'Reader', () => { if (window.paletteTextMode) window.paletteTextMode(); }, 'find ctrl+f words', true],
    ['Search panel (this book)', 'Reader', () => toggleSide('search'), 'find matches list'], ['Contents of this book', 'Reader', () => toggleSide('toc'), 'toc chapters'], ['Notes in this book', 'Reader', () => toggleSide('notes'), 'panel highlights'],
  ].concat(bookItems.map(([t, sub, fn]) => [t.replace('…', '') + (t.startsWith('Page') ? ' of this book' : ' (this book)'), 'Reader', fn, sub]));

  function toggleSide(mode) {
    if (!side.hidden && sideMode === mode) { side.hidden = true; localSet('ml.side', '0'); }
    else { side.hidden = false; sideMode = mode; localSet('ml.side', '1'); localSet('ml.sideMode', mode); }
    drawSide();
  }
  function drawSide() {
    sideTabs.toc.classList.toggle('fill', !side.hidden && sideMode === 'toc');
    sideTabs.notes.classList.toggle('fill', !side.hidden && sideMode === 'notes');
    sideTabs.search.classList.toggle('fill', !side.hidden && sideMode === 'search');
    if (side.hidden) return;
    clear(side);
    if (sideMode === 'search') {
      ctx.searchUi = readerSearchPanel(ctx, side);
    } else if (sideMode === 'toc') {
      side.append(h('h3', null, 'Contents'));
      const toc = h('div', { class: 'toc' });
      if (!ctx.tocItems.length) toc.append(h('div', { class: 'muted' }, 'This book has no table of contents.'));
      const volAuthor = tocAuthorLookup(d);
      const rows = ctx.tocItems.map(t => {
        const a = volAuthor(t.title);
        return h('a', { class: 'l' + Math.min(2, t.level) + (t.current ? ' cur' : ''), onclick: () => t.go() }, h('span', { class: 'tt' }, t.title),
          a === null ? null : h('span', { class: 'tca' + (a ? '' : ' unknown') }, a || 'Unknown author'));
      });
      toc.append(...rows);
      if (rows.length) side.append(foldableContents('toc:' + d.id, ctx.tocItems, i => ctx.tocItems[i].level, rows, {
        text: t => t.title, noun: (i, k) => k === 1 ? 'entry' : 'entries' }));
      side.append(toc);
      const cur = toc.querySelector('a.cur'); if (cur && !cur.hidden) setTimeout(() => cur.scrollIntoView({ block: 'center' }), 0);
    } else {
      side.append(h('h3', null, 'Notes', h('span', { class: 'mono muted', style: { fontSize: '12px', fontWeight: 400, marginLeft: '6px' } }, ctx.notes.length)));
      if (!ctx.notes.length) side.append(h('div', { class: 'muted' }, 'Select text in the book to highlight it or add a note.'));
      // Jump to a note: its title or words, a page ("p. 183") or a tag ("#restraint"), as on the tablet.
      const jump = h('input', { class: 'njump', type: 'search', placeholder: 'Jump to a note, a page or a tag…', value: ctx.noteJump || '' });
      if (ctx.notes.length) side.append(jump);
      const matches = n => {
        const q = (ctx.noteJump || '').trim().toLowerCase();
        if (!q) return true;
        if (q.startsWith('#')) return String(n.tags || '').toLowerCase().split(',').some(t => t.trim().replace(/^#/, '').startsWith(q.slice(1)));
        if (/^(p|s)\.\s*/.test(q)) return noteLocus(n, d).toLowerCase().includes(q.replace(/^(p|s)\.\s*/, ''));
        return [n.title, n.highlightedText, n.userNotes, n.tags].some(v => String(v || '').toLowerCase().includes(q));
      };
      jump.oninput = () => { ctx.noteJump = jump.value; side.querySelectorAll('.nitem').forEach(el => { el.hidden = !matches(el._note); }); };
      ctx.notes.slice().sort((a, b) => a.pageNumber - b.pageNumber).forEach(n => {
        const away = n.file && !ctx.shared(n);   // made in another file that is not an edition of this one
        const ni = h('div', { class: 'nitem' + (away ? ' otherfile' : ''), draggable: 'true', title: away ? `Made in ${n.file}: opens that file` : 'Click to go there · drag into a writing document to quote or cite it', onclick: () => away ? openNoteInFile(d, n) : readerOpen && readerOpen.goToNote(n) },
          n.title ? h('div', { class: 'ntitle' }, n.title) : null,
          h('div', { class: 'q', style: { borderLeftColor: n.colorHex || '#E4E4E7' } }, n.highlightedText),
          n.userNotes ? h('div', { style: { fontSize: '13px', marginTop: '3px', whiteSpace: 'pre-wrap' } }, n.userNotes.length > 220 ? n.userNotes.slice(0, 220) + '…' : n.userNotes) : null,
          h('div', { class: 'w' }, noteLocus(n, d), n.file ? h('span', { class: 'nfile' }, away ? ' · in ' + n.file : ' · made in the ' + (/\.pdf$/i.test(n.file) ? 'PDF' : 'EPUB')) : null, ' · ', h('a', { href: 'javascript:void 0', onclick: e => { e.stopPropagation(); editNote(n, () => { ctx.refreshNotes(); }); } }, 'edit')));
        onContext(ni, () => noteMenu(n, d, () => ctx.refreshNotes(), () => readerOpen && readerOpen.goToNote(n)));
        noteDragData(ni, n);
        ni._note = n; ni.hidden = !matches(n);
        side.append(ni);
      });
    }
  }
  ctx.renderSide = drawSide;
  infoCtx = ctx;
  if (!lside.hidden) lside.append(infoPanel(ctx));
  ctx.refreshNotes = async () => {
    try { ctx.notes = await api(`doc/${id}/highlights`); } catch (e) { fail(e); }
    if (readerOpen && readerOpen.notesChanged) readerOpen.notesChanged();
    drawSide();
  };
  drawSide();

  await loadReaderSettings();
  applyReaderChrome(readerRoot);
  rsListeners.add(() => applyReaderChrome(readerRoot));
  clearInterval(rsPoll); rsPoll = setInterval(pollReaderSettings, 10000);
  if (isPdf(d) || isEpub(d)) zoomBox.append(readerSettingsButton(isPdf(d) ? 'pdf' : 'epub'));
  try {
    if (isPdf(d)) readerOpen = await openPdf(ctx, params);
    else if (isEpub(d)) readerOpen = await openEpub(ctx, params);
    else { document.getElementById('rloadmsg').textContent = 'This kind of file can only be read on the tablet.'; return; }
  } catch (e) {
    console.error(e);
    const msg = document.getElementById('rloadmsg'); if (msg) msg.textContent = 'Could not open the book: ' + (e.message || e);
    return;
  }
  // Opened from a course: notes get the course's tag, and the reading's progress follows.
  if (params.get('course') && typeof courseReaderContext === 'function') courseReaderContext(ctx, d, params.get('course'), params.get('reading')).catch(console.warn);
  const ld = document.getElementById('rload'); if (ld) ld.remove();
  // The audiobook (when the book has one): a player under the bar, the sentence followed in the text.
  if (readerOpen && readerOpen.audioMark && typeof abReaderAttach === 'function') abReaderAttach(ctx, readerOpen, d, bar, readerRoot).catch(console.warn);
  drawSide();
  const hl = +params.get('hl');
  if (hl) { const n = ctx.notes.find(x => x.id === hl); if (n && (!n.file || ctx.shared(n))) setTimeout(() => readerOpen && readerOpen.goToNote(n), 300); }
  // the other edition, at the same page
  if (ctx.otherEdition && readerOpen && readerOpen.place) {
    const sw = h('button', { class: 'btn', title: `Read this page in the book's ${ctx.otherEdition.kind} (the other edition; your notes are in both)`, onclick: () => switchEdition(ctx, readerOpen.place()) }, '→ ' + ctx.otherEdition.kind);
    bar.insertBefore(sw, bar.querySelector('.rsep'));
    window.paletteContext = (window.paletteContext || []).concat([[`Switch to the ${ctx.otherEdition.kind}`, 'Reader', () => switchEdition(ctx, readerOpen.place()), 'edition pdf epub other switch']]);
  }
  if (readerOpen && ctx.pdfPeek) readerOpen.pdfPeek = ctx.pdfPeek;
  if (readerOpen) readerOpen.openSearch = () => { if (side.hidden || sideMode !== 'search') toggleSide('search'); else if (ctx.searchUi) ctx.searchUi.input.focus(); };
  // The palette searches this book; a chosen match opens the search panel with the same search, at that match.
  const findDefaults = () => ({ q: '', whole: localGet('ml.findWhole', '0') === '1', exact: localGet('ml.findExact', '0') === '1', typos: localGet('ml.findTypos', '0') === '1', hits: [], notes: [], i: -1 });
  window.paletteBook = {
    d, q: () => (ctx.find && ctx.find.q) || '',
    search: q => api(`doc/${d.id}/search?q=${encodeURIComponent(q)}${modeParam(ctx.find || findDefaults())}`, { timeout: 60000 }),
    open: async (q, hit) => {
      if (!readerOpen) return;
      ctx.find = Object.assign(ctx.find || findDefaults(), { q });
      if (side.hidden || sideMode !== 'search') toggleSide('search'); else ctx.searchUi.input.value = q;
      await ctx.searchUi.run();
      const hits = ctx.find.hits || [];
      let k = hit ? hits.findIndex(x => x.loc === hit.loc && (x.href || '') === (hit.href || '') && (x.occurrence || 0) === (hit.occurrence || 0) && x.start === hit.start) : 0;
      if (k < 0 && hit) k = hits.findIndex(x => x.loc === hit.loc && (x.href || '') === (hit.href || ''));
      if (hits.length) ctx.searchUi.go(Math.max(0, k));
    },
    goToNote: id => { const n = ctx.notes.find(x => x.id === id); if (n && readerOpen) readerOpen.goToNote(n); },
  };
  // From the library's search: open the search here, run it, and show the chosen match.
  const find = params.get('find');
  if (find && readerOpen) {
    ctx.find = { q: find, whole: params.get('whole') === '1', exact: params.get('mode') === 'exact', typos: params.get('typos') === '1', hits: [], notes: [], i: -1 };
    if (side.hidden || sideMode !== 'search') toggleSide('search');
    await ctx.searchUi.run();
    const page = +params.get('page'), href = params.get('href'), occ = +params.get('occ') || 0;
    let k = ctx.find.hits.findIndex(x => href ? (x.href === href && x.occurrence === occ) : x.loc === page);
    if (k < 0) k = ctx.find.hits.findIndex(x => href ? x.href === href : x.loc >= page);
    if (k >= 0) ctx.searchUi.go(k);
  }
}

/** At the end of a chapter of a folder book: the next chapter. */
function endOfChapterCard(ctx) {
  const nav = ctx.nav;
  if (!nav) return null;
  return h('div', { class: 'section', style: { background: 'var(--card)', maxWidth: '560px', margin: '0 auto', width: 'calc(100% - 32px)' } },
    h('div', { class: 'label' }, `End of chapter ${nav.number} of ${nav.count} · ${nav.title}`),
    nav.next
      ? h('div', null, h('h2', { class: 'serif', style: { margin: '6px 0 2px' } }, nav.next.title), nav.next.author ? h('div', { class: 'serif', style: { fontStyle: 'italic' } }, nav.next.author) : null,
          h('div', { class: 'row', style: { marginTop: '10px' } }, h('button', { class: 'btn fill', onclick: () => { location.hash = `#/read/${nav.next.id}`; } }, 'Next chapter →'),
            h('a', { class: 'btn', href: `#/book/${nav.id}` }, 'All chapters')))
      : h('div', null, h('h2', { class: 'serif', style: { margin: '6px 0 8px' } }, 'That was the last chapter.'), h('a', { class: 'btn', href: `#/book/${nav.id}` }, 'Back to the book')));
}

// ------------------------------------------------------------------ reading settings (shared with the tablet)

const RS_DEFAULTS = { theme: 'WHITE', fontSizeSp: 18, fontFamily: 'SERIF', textAlign: 'JUSTIFY', lineSpacing: 1.6, marginDp: 24, topMarginDp: 16, bottomMarginDp: 16, paragraphStyle: 'BOTH', viewMode: 'PAGINATED', columns: 1, publisherStyles: true, pageNumbers: true, pageNumbersBook: false };
/** EPUB page numbers: 'off', 'inline' (labels in the text) or 'book' (like the printed book). */
function rsPageNumbers() { return !RS.pageNumbers ? 'off' : RS.pageNumbersBook ? 'book' : 'inline'; }
const RS_THEMES = {
  WHITE: { bg: '#ffffff', fg: '#18181b', hl: 'multiply' },
  CREAM: { bg: '#fbf0d9', fg: '#26211c', hl: 'multiply' },
  DARK: { bg: '#000000', fg: '#ffffff', hl: 'screen' },
};
const RS_FONTS = {
  SERIF: '"Iowan Old Style", "Palatino Linotype", Palatino, "Book Antiqua", Georgia, serif',
  SANS: 'system-ui, -apple-system, "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif',
  MONO: 'ui-monospace, "Cascadia Mono", Consolas, Menlo, monospace',
};
let RS = Object.assign({}, RS_DEFAULTS);
/** One page, two pages side by side like an open book, or vertical scrolling (EPUBs). */
const RS_VIEWS = [
  ['ONE', 'One page', '<svg viewBox="0 0 20 16" width="20" height="16"><rect x="5.5" y="1.5" width="9" height="13" fill="none" stroke="currentColor" stroke-width="1.5"/></svg>', { viewMode: 'PAGINATED', columns: 1 }],
  ['TWO', 'Two pages', '<svg viewBox="0 0 20 16" width="20" height="16"><rect x="1.5" y="1.5" width="8" height="13" fill="none" stroke="currentColor" stroke-width="1.5"/><rect x="10.5" y="1.5" width="8" height="13" fill="none" stroke="currentColor" stroke-width="1.5"/></svg>', { viewMode: 'PAGINATED', columns: 2 }],
  ['SCROLL', 'Scroll', '<svg viewBox="0 0 20 16" width="20" height="16"><path d="M4 3h9M4 6.5h9M4 10h9M4 13.5h6" stroke="currentColor" stroke-width="1.5"/><path d="M16.5 2v11.5M14.5 11.5l2 2.5 2-2.5" fill="none" stroke="currentColor" stroke-width="1.5"/></svg>', { viewMode: 'VERTICAL_SCROLL' }],
];
function rsView() { return RS.viewMode === 'VERTICAL_SCROLL' ? 'SCROLL' : +RS.columns === 2 ? 'TWO' : 'ONE'; }
/** The quick switch in the reader bar. */
function viewSwitch() {
  const box = h('span', { class: 'vswitch', role: 'group', 'aria-label': 'Page view' });
  const draw = () => clear(box).append(...RS_VIEWS.map(([id, label, icon, patch]) =>
    h('button', { class: 'btn' + (rsView() === id ? ' fill' : ''), title: label, 'aria-label': label, 'aria-pressed': rsView() === id ? 'true' : 'false', onclick: () => setReaderSettings(patch) }, h('span', { class: 'vi', html: icon }))));
  draw();
  rsListeners.add(draw);
  return box;
}
let rsSaveTimer = null, rsChangedAt = 0;
// The colour of the book page belongs to this browser, not to the tablet (an e-ink screen wants its own).
// 'AUTO' follows light/dark of the app; the tablet's own theme is kept aside and sent back untouched.
let rsTabletTheme = 'WHITE';
const PAGE_THEMES = [['AUTO', 'Follows light / dark'], ['WHITE', 'White'], ['CREAM', 'Cream'], ['DARK', 'Black']];
function pageThemeChoice() { const v = localGet('ml.pageTheme', 'AUTO'); return PAGE_THEMES.some(t => t[0] === v) ? v : 'AUTO'; }
function pageThemeNow() { const v = pageThemeChoice(); return v === 'AUTO' ? (document.documentElement.dataset.theme === 'dark' ? 'DARK' : 'WHITE') : v; }
function pageThemeSync() {
  const now = pageThemeNow(); if (RS.theme === now) return;
  const before = Object.assign({}, RS); RS.theme = now;
  rsListeners.forEach(fn => fn(RS, before));
}
function setPageTheme(v) { localSet('ml.pageTheme', v); pageThemeSync(); }
window.addEventListener('storage', e => { if (e.key === 'ml.pageTheme') { try { pageThemeSync(); } catch (_) {} } });
function rsFromTablet(o) { rsTabletTheme = o.theme || 'WHITE'; o.theme = pageThemeNow(); return o; }
const rsListeners = new Set();

async function loadReaderSettings() {
  try { RS = rsFromTablet(Object.assign({}, RS_DEFAULTS, await api('reader-settings'))); } catch (_) { RS.theme = pageThemeNow(); }
  return RS;
}
/** Changes settings here, applies them at once, and saves them on the tablet shortly after. */
function setReaderSettings(patch) {
  const before = Object.assign({}, RS);
  Object.assign(RS, patch);
  rsChangedAt = Date.now();
  rsListeners.forEach(fn => fn(RS, before));
  clearTimeout(rsSaveTimer);
  rsSaveTimer = setTimeout(() => api('reader-settings', { method: 'PUT', json: Object.assign({}, RS, { theme: rsTabletTheme }) }).catch(fail), 450);
}
/** Picks up a change made on the tablet while the book is open here. */
async function pollReaderSettings() {
  if (Date.now() - rsChangedAt < 4000) return;
  try {
    const fresh = rsFromTablet(Object.assign({}, RS_DEFAULTS, await api('reader-settings')));
    if (JSON.stringify(fresh) === JSON.stringify(RS) || Date.now() - rsChangedAt < 4000) return;
    const before = RS; RS = fresh;
    rsListeners.forEach(fn => fn(RS, before));
  } catch (_) {}
}
function applyReaderChrome(root) {
  if (!root) return;
  root.classList.remove('rt-white', 'rt-cream', 'rt-dark');
  root.classList.add('rt-' + (RS.theme || 'WHITE').toLowerCase());
}

/** The “Aa” panel in the reader. [kind] is 'epub' or 'pdf' (PDFs only take the colour theme). */
function readerSettingsButton(kind) {
  const wrap = h('div', { class: 'menu' });
  const pop = h('div', { class: 'rspop', hidden: true });
  const btn = h('button', { class: 'btn', title: 'Reading settings (shared with the tablet)', onclick: e => { e.stopPropagation(); pop.hidden = !pop.hidden; if (!pop.hidden) draw(); } }, 'Aa');
  pop.addEventListener('click', e => e.stopPropagation());
  document.addEventListener('click', () => { pop.hidden = true; });
  const chips = (key, opts, disabled) => h('div', { class: 'row', style: { gap: '4px' } }, opts.map(([v, label]) =>
    h('button', { class: 'chip' + (String(RS[key]) === String(v) ? ' on' : ''), disabled: !!disabled, onclick: () => { setReaderSettings({ [key]: v }); draw(); } }, label)));
  const line = (label, el, note) => h('div', { class: 'rsline' }, h('span', { class: 'label' }, label), el, note ? h('div', { class: 'muted rsnote' }, note) : null);
  function draw() {
    clear(pop);
    const own = !!RS.publisherStyles;
    const scroll = RS.viewMode === 'VERTICAL_SCROLL';
    pop.append(h('div', { class: 'rshead' }, h('b', null, 'Reading settings'), h('span', { class: 'muted' }, 'Shared with the tablet')));
    pop.append(line('Page colour', h('div', { class: 'row', style: { gap: '4px' } }, PAGE_THEMES.map(([v, label]) => h('button', { class: 'chip' + (pageThemeChoice() === v ? ' on' : ''), title: v === 'AUTO' ? 'Black when the app is dark, white when it is light' : '', onclick: () => { setPageTheme(v); draw(); } }, v === 'AUTO' ? 'Auto' : label))), 'For this browser only; the tablet keeps its own.'));
    if (kind !== 'epub') {
      pop.append(h('div', { class: 'muted rsnote' }, 'PDFs keep their own pages; Black turns them dark (pictures keep roughly their colours). Text settings apply to EPUBs.'));
      return;
    }
    const size = h('span', { class: 'mono', style: { minWidth: '44px', textAlign: 'center' } }, Math.round(RS.fontSizeSp) + ' pt');
    pop.append(line('Text size', h('div', { class: 'row', style: { gap: '4px' } },
      h('button', { class: 'btn', onclick: () => { setReaderSettings({ fontSizeSp: Math.max(10, Math.round(RS.fontSizeSp) - 1) }); draw(); } }, 'A−'), size,
      h('button', { class: 'btn', onclick: () => { setReaderSettings({ fontSizeSp: Math.min(40, Math.round(RS.fontSizeSp) + 1) }); draw(); } }, 'A+'))));
    pop.append(line('View', h('div', { class: 'row', style: { gap: '4px' } }, RS_VIEWS.map(([id, label, icon, patch]) =>
      h('button', { class: 'chip vchip' + (rsView() === id ? ' on' : ''), onclick: () => { setReaderSettings(patch); draw(); } }, h('span', { class: 'vi', html: icon }), label))),
      rsView() === 'TWO' ? 'Two pages side by side, like an open book. A narrow window shows one page.' : rsView() === 'SCROLL' ? 'Scroll down through each chapter.' : ''));
    // page numbers: off, in the text, or like the printed book (the same two switches as on the tablet)
    const sw = (label, on, fn, off) => {
      const input = h('input', { type: 'checkbox', checked: on, disabled: !!off, onchange: e => { fn(e.target.checked); draw(); } });
      return h('label', { class: 'rsswitch' + (off ? ' off' : '') }, input, h('span', { class: 'knob' }), h('span', null, label));
    };
    const pn = rsPageNumbers();
    pop.append(line('Page numbers', h('div', { class: 'rsswitches' },
      sw('Show page numbers', !!RS.pageNumbers, v => setReaderSettings({ pageNumbers: v, pageNumbersBook: v && RS.pageNumbersBook })),
      h('div', { class: 'sub' }, sw('Like the printed book', !!(RS.pageNumbers && RS.pageNumbersBook), v => setReaderSettings({ pageNumbersBook: v }), !RS.pageNumbers))),
      pn === 'off' ? 'No page numbers in the text. The status line still says which printed page you are on.'
        : pn === 'inline' ? 'The printed page numbers are small labels in the text, where each printed page begins.'
        : scroll ? 'A line across the text where each printed page begins, labelled with its number.'
        : 'Each printed page starts on a new screen, with the chapter and author at the top and the page number at the foot. A long page runs on to the next screen.'));
    pop.append(line('Margins', chips('marginDp', [[12, 'Narrow'], [24, 'Normal'], [36, 'Wide'], [48, 'Widest']])));
    pop.append(line('Book’s own styles', chips('publisherStyles', [[true, 'On'], [false, 'Off']]),
      own ? 'The book’s fonts and spacing are kept. Turn off to use your font, alignment, line spacing and paragraphs.' : ''));
    pop.append(line('Font', chips('fontFamily', [['SERIF', 'Serif'], ['SANS', 'Sans'], ['MONO', 'Mono']], own)));
    pop.append(line('Line spacing', chips('lineSpacing', [[1.3, 'Tight'], [1.6, 'Normal'], [1.9, 'Loose']], own)));
    pop.append(line('Alignment', chips('textAlign', [['JUSTIFY', 'Justified'], ['LEFT', 'Left']], own)));
    pop.append(line('Paragraphs', chips('paragraphStyle', [['INDENT', 'Indent'], ['SPACED', 'Spaced'], ['BOTH', 'Both'], ['NONE', 'Plain']], own)));
  }
  wrap.append(btn, pop);
  return wrap;
}

/** The CSS put into every chapter of an EPUB, the way the tablet's reader sets it. */
function epubCss() {
  const th = RS_THEMES[RS.theme] || RS_THEMES.WHITE;
  let css = `html, body { background: ${th.bg} !important; color: ${th.fg} !important; }
    ::selection { background: ${RS.theme === 'DARK' ? 'rgba(120, 160, 255, .45)' : 'rgba(0, 60, 255, .25)'}; }`;
  if (RS.theme === 'DARK') css += ` a { color: #9ec1ff !important; } img, svg { background: #fff; }`;
  if (!RS.publisherStyles) {
    const [ind, sp] = { INDENT: [1.25, 0], SPACED: [0, 0.65], BOTH: [1.25, 0.5], NONE: [0, 0] }[RS.paragraphStyle] || [1.25, 0.5];
    css += `
      body, p, div, li, blockquote, dd, dt, td, th, span, a, em, i, b, strong, h1, h2, h3, h4, h5, h6 { font-family: ${RS_FONTS[RS.fontFamily] || RS_FONTS.SERIF} !important; }
      body, p, li, blockquote, dd, td { line-height: ${RS.lineSpacing} !important; }
      p, li, blockquote, dd { text-align: ${RS.textAlign === 'LEFT' ? 'left' : 'justify'} !important; hyphens: auto; -webkit-hyphens: auto; }
      p { text-indent: ${ind}em !important; margin-top: 0 !important; margin-bottom: ${sp}em !important; }
      h1 + p, h2 + p, h3 + p, h4 + p, h5 + p, h6 + p, hr + p, blockquote + p, p:first-child { text-indent: 0 !important; }`;
  }
  return css;
}

// ------------------------------------------------------------------ Set as …

/**
 * “Set as ▾” on the selection bar: the selected text becomes a chapter's title, author, abstract
 * or tags, the book's editor or tags, or one of its bibliographic details — as on the tablet.
 */
function setAsButton(ctx, sel, onDone) {
  const wrap = h('div', { class: 'menu' });
  const pop = h('div', { class: 'setpop', hidden: true });
  const btn = h('button', { class: 'btn', onmousedown: e => e.preventDefault(), onclick: e => { e.stopPropagation(); if (pop.hidden) open(); else pop.hidden = true; } }, 'Set as ▾');
  pop.addEventListener('mousedown', e => e.preventDefault());
  pop.addEventListener('click', e => e.stopPropagation());
  document.addEventListener('click', () => { pop.hidden = true; });
  let pv = null;
  async function open() {
    pop.hidden = false;
    clear(pop).append(h('div', { class: 'muted', style: { padding: '12px' } }, 'Reading the selection…'));
    try { pv = await api(`doc/${ctx.d.id}/set-as/preview`, { method: 'POST', json: Object.assign({ text: sel.text }, sel.loc || {}) }); }
    catch (e) { clear(pop).append(h('div', { class: 'muted', style: { padding: '12px' } }, e.message || String(e))); return; }
    draw();
  }
  const item = (label, value, onPick, hint) => h('button', { class: 'setitem' + (value ? '' : ' none'), onclick: onPick },
    h('b', null, label), h('span', null, value ? value.slice(0, 70) + (value.length > 70 ? '…' : '') : (hint || 'type it in')));
  function draw() {
    clear(pop);
    const f = Object.fromEntries((pv.fields || []).map(x => [x.key, x]));
    const ch = pv.chapter;
    const g = pv.guess || {};
    const pick = (target, label, value, current, opts = {}) => () => { pop.hidden = true; setAsConfirm(ctx, sel, pv, Object.assign({ target, label, value, current }, opts), onDone); };
    if (pv.isBook) {
      pop.append(h('div', { class: 'sethead' }, h('span', { class: 'label' }, 'This chapter'),
        h('span', { class: 'muted' }, ch ? [ch.label, ch.title].filter(Boolean).join('. ') + (ch.authors ? ' · ' + ch.authors.split(';').map(x => x.trim()).join(', ') : ' · author not set')
          : (pv.chapterHint ? `“${pv.chapterHint}” is not in the chapter list yet` : 'No chapter list yet — one is made'))));
      pop.append(h('div', { class: 'setgrid' },
        item('Chapter title', g.title, pick('chapter:title', 'Chapter title', g.title, ch && ch.title)),
        item('Chapter author', g.author, pick('chapter:author', 'Chapter author(s)', g.author, ch && ch.authors, { adds: ch && ch.authorsAdd })),
        item('Chapter abstract', g.abstract, pick('chapter:abstract', 'Chapter abstract', g.abstract, ch && ch.abstract, { long: true })),
        item('Chapter tags', (pv.tags || []).join(', '), pick('chapter:tags', 'Chapter tags', (pv.tags || []).join(', '), ch && ch.tags, { tags: true })),
        item('Book editor', f.EDITOR && f.EDITOR.value, pick('EDITOR', 'Book editor(s)', f.EDITOR && f.EDITOR.value, f.EDITOR && f.EDITOR.current, { adds: true }))));
    }
    pop.append(h('div', { class: 'sethead' }, h('span', { class: 'label' }, pv.isBook ? 'The book' : 'This article')));
    const order = ['TITLE', 'SUBTITLE', 'YEAR', 'DOI', 'ISBN', 'ISSN', 'PUBLISHER', 'PLACE', 'EDITION', 'JOURNAL', 'BOOKTITLE', 'VOLUME', 'ISSUE', 'PAGES', 'SERIES', 'URL', 'LANGUAGE', 'TRANSLATOR'].concat(pv.isBook ? [] : ['EDITOR']);
    pop.append(h('div', { class: 'setgrid' },
      item('Tags', (pv.tags || []).join(', '), pick('tags', 'Tags of the book', (pv.tags || []).join(', '), pv.bookTags, { tags: true })),
      order.filter(k => f[k]).map(k => item(f[k].label, f[k].value, pick(k, f[k].label, f[k].value, f[k].current, { long: k === 'TITLE' }), 'not found in the selection'))));
  }
  wrap.append(btn, pop);
  return wrap;
}

function setAsConfirm(ctx, sel, pv, opt, onDone) {
  modal((box, close) => {
    const input = opt.long ? h('textarea', { rows: 4 }, opt.value || '') : h('input', { value: opt.value || '' });
    let off = new Set();
    const tagBox = h('div', { class: 'row', style: { gap: '4px' } });
    const tagList = () => input.value.split(/[,;·•|]/).map(x => x.trim()).filter(Boolean);
    const drawTags = () => {
      clear(tagBox);
      tagList().forEach(t => tagBox.append(h('button', { class: 'chip' + (off.has(t) ? '' : ' on'), type: 'button', title: off.has(t) ? 'Left out' : 'Click to leave out',
        onclick: () => { if (off.has(t)) off.delete(t); else off.add(t); drawTags(); } }, '#' + t)));
    };
    if (opt.tags) { input.addEventListener('input', drawTags); drawTags(); }
    const cur = (opt.current || '').trim();
    const people = opt.target === 'author';
    let addMode = people && !!cur;
    const modeBox = h('div', { class: 'row', style: { gap: '4px', marginTop: '8px' } });
    const noteEl = h('div', { class: 'muted', style: { fontSize: '12px', marginTop: '6px' } });
    const drawMode = () => {
      clear(modeBox).append(
        h('button', { class: 'chip' + (addMode ? ' on' : ''), type: 'button', onclick: () => { addMode = true; drawMode(); } }, '+ Add to the authors'),
        h('button', { class: 'chip' + (addMode ? '' : ' on'), type: 'button', onclick: () => { addMode = false; drawMode(); } }, 'Replace the authors'));
      noteEl.textContent = `${addMode ? 'Adds to' : 'Replaces'}: ${splitPeople(cur).join(', ')}`;
    };
    if (people && cur) drawMode();
    const note = people ? '' : opt.tags ? (cur ? `Already: ${cur}` : '') : cur ? `${opt.adds ? 'Adds to' : 'Replaces'}: ${cur.split(';').map(x => x.trim()).join(', ')}` : '';
    const save = async () => {
      const value = opt.tags ? tagList().filter(t => !off.has(t)).join(', ') : input.value.trim();
      if (!value) { input.focus(); return; }
      try {
        const r = await api(`doc/${ctx.d.id}/set-as`, { method: 'POST', json: Object.assign({ target: opt.target, value, text: sel.text, mode: addMode ? 'add' : 'replace' }, sel.loc || {}) });
        close(); toast(r.message || 'Saved'); tagCache = null; onDone(true);
      } catch (e) { fail(e); }
    };
    input.addEventListener('keydown', e => { if (e.key === 'Enter' && (!opt.long || e.ctrlKey || e.metaKey)) { e.preventDefault(); save(); } });
    box.append(...[
      h('h2', null, 'Set as ' + opt.label.toLowerCase()),
      h('div', { class: 'quote' }, sel.text.length > 300 ? sel.text.slice(0, 300) + '…' : sel.text),
      h('label', { class: 'fields', style: { marginTop: '10px' } }, h('span', { class: 'label' }, opt.label), input),
      opt.tags ? h('div', { style: { marginTop: '8px' } }, h('div', { class: 'muted', style: { fontSize: '12px', marginBottom: '4px' } }, 'Click a tag to leave it out'), tagBox) : null,
      note ? h('div', { class: 'muted', style: { fontSize: '12px', marginTop: '6px' } }, note) : null,
      people && cur ? modeBox : null, people && cur ? noteEl : null,
      !opt.value && !opt.tags ? h('div', { class: 'muted', style: { fontSize: '12px', marginTop: '6px' } }, 'Could not find it in the selection — type it here.') : null,
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: save }, 'Save'))].filter(Boolean));
  });
}

/** The bar shown while text is selected: highlight in a colour, or write a note. */
function selectionBar(ctx, sel, onDone) {
  const old = ctx.mainArea.querySelector('.selbar'); if (old) old.remove();
  ctx.sel = sel || null; ctx.selDone = sel ? onDone : null;
  if (!sel) return;
  let color = localGet('ml.color', '#FFEB3B');
  const quick = async c => {
    color = c; localSet('ml.color', c);
    try { await sel.save({ colorHex: c }); toast('Highlighted'); onDone(); } catch (e) { fail(e); }
  };
  const bar = h('div', { class: 'selbar' },
    h('span', { class: 'sq' }, '“' + sel.text.slice(0, 80) + (sel.text.length > 80 ? '…' : '') + '”'),
    h('div', { class: 'swatches', title: 'Highlight in this colour' }, COLORS.slice(0, 7).map(([name, hex]) => h('button', { title: 'Highlight · ' + name, style: { background: hex }, onmousedown: e => e.preventDefault(), onclick: () => quick(hex) }))),
    h('button', { class: 'btn fill', onmousedown: e => e.preventDefault(), onclick: () => noteDialog(ctx, sel, color, onDone) }, 'Note…'),
    sel.pdf && ctx.goToPage ? h('button', { class: 'btn', title: 'The quotation continues on the next page: turn the page and select the rest there', onmousedown: e => e.preventDefault(), onclick: () => continueOnNextPage(ctx, sel, color, onDone, sel.text, sel.draft || {}) }, 'Continue on next page ›') : null,
    h('button', { class: 'btn', onmousedown: e => e.preventDefault(), onclick: () => copyText(sel.text, 'Copied') }, 'Copy'),
    ctx.audio ? h('button', { class: 'btn', title: 'Play the audiobook from this passage', onmousedown: e => e.preventDefault(), onclick: () => { ctx.audio.playFromText(sel.text, sel.loc && sel.loc.page); onDone(true); } }, '▶ Listen') : null,
    sel.text.trim().split(/\s+/).length <= 6 ? h('button', { class: 'btn', title: 'Keep this word in your lexicon, with the sentence it stands in', onmousedown: e => e.preventDefault(), onclick: () => lexAddFromReader(ctx, sel) }, 'Lexicon +') : null,
    setAsButton(ctx, sel, onDone),
    h('button', { class: 'btn', title: 'Highlight this and add it to a person or concept note', onmousedown: e => e.preventDefault(), onclick: async () => {
      try { const r = await sel.save({ colorHex: color }); onDone(); if (r && r.id) addToDialog(Object.assign({ documentId: ctx.d.id, highlightedText: sel.text }, r)); } catch (e) { fail(e); }
    } }, 'Add to…'),
    h('button', { class: 'btn quiet', onmousedown: e => e.preventDefault(), onclick: () => { onDone(true); } }, '×'));
  ctx.mainArea.append(bar);
}

function noteDialog(ctx, sel, color, onDone) {
  modal((box, close) => {
    const dr = sel.draft || {};
    const t = h('input', { placeholder: 'Leave empty for an automatic title', value: dr.title || '' }), body = h('textarea', { rows: 7, placeholder: 'Your thoughts…' }), g = tagInput(dr.tags || (ctx.course ? ctx.course.tag : ''), true);
    body.value = dr.userNotes || '';
    // The quotation can be tidied before it is saved (a stray page number, a running header).
    const quote = h('textarea', { class: 'quote quoteedit', rows: Math.min(10, Math.max(3, Math.ceil(sel.text.length / 90))), title: 'The quotation — you can edit it' }); quote.value = sel.text;
    const pg = sel.pdf ? h('input', { value: dr.printed != null ? dr.printed : (sel.printed || ''), placeholder: 'e.g. 183 or 183–184', title: 'The page number printed in the book. Correct it here if it is wrong.', style: { maxWidth: '150px' } }) : null;
    const save = async () => {
      if (!quote.value.trim()) { toast('The quotation is empty'); return; }
      try {
        const r = await sel.save({ text: quote.value.trim(), title: t.value, userNotes: body.value, tags: g.value, colorHex: color });
        // A printed page you corrected here is kept as yours (it is not renumbered later).
        if (pg && r && r.id && pg.value.trim() !== (sel.printed || '').trim()) { try { Object.assign(r, await api(`highlight/${r.id}`, { method: 'PATCH', json: { printedPageLabel: pg.value.trim() } })); } catch (e) { fail(e); } }
        tagCache = null; close(); toast('Note saved'); onDone();
      }
      catch (e) { fail(e); }
    };
    // PDF: the quotation runs on to the next page. The note is put aside; you select the rest there.
    const onward = sel.pdf && ctx.goToPage ? h('button', { class: 'btn', title: 'The quotation continues on the next page: turn the page and select the rest. What you wrote here is kept.', onclick: () => {
      close(); continueOnNextPage(ctx, sel, color, onDone, quote.value.trim(), { title: t.value, userNotes: body.value, tags: g.value });   // the printed pages are worked out anew for both pages
    } }, 'Continue on next page ›') : null;
    body.addEventListener('keydown', e => { if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) save(); });
    linkComplete(body);
    // Writing by hand (a pen or touch screen): a pad under the text, read on the tablet (ink.js).
    let inkp = null;
    const inkBox = h('div');
    const inkBtn = typeof inkPad === 'function' ? h('button', { class: 'btn quiet', type: 'button', title: 'Write with a pen, a finger or the mouse; each line is read (Norwegian and English) and put in at the cursor', onclick: () => {
      if (inkp) { inkBox.hidden = !inkBox.hidden; return; }
      inkp = inkPad(body); inkBox.append(inkp.el);
    } }, '✎ Write by hand') : null;
    box.append(h('h2', null, 'New note'), h('div', { class: 'fields' },
      quote,
      h('div', { class: 'label' }, sel.where || ''),
      pg ? h('div', { class: 'row', style: { flexDirection: 'row', gap: '8px', alignItems: 'center' } }, h('span', { class: 'label' }, 'Printed page'), pg, h('span', { class: 'muted', style: { fontSize: '12px' } }, sel.printed ? 'Correct it if it is wrong.' : 'Not known — write it in if you like.')) : null,
      h('div', { class: 'dfield' }, h('span', { class: 'label' }, 'Title'), withMic(t, { oneLine: true })),
      h('div', { class: 'dfield' }, h('span', { class: 'label' }, 'Note'), withMic(body)), inkBtn, inkBox,
      h('div', { class: 'tagwrap' }, h('span', { class: 'label' }, 'Tags'), g._widget),
      h('div', null, h('div', { class: 'label', style: { marginBottom: '4px' } }, 'Colour'), swatches(color, c => { color = c; localSet('ml.color', c); }))),
      h('div', { class: 'foot' }, ...[h('span', { class: 'muted', style: { marginRight: 'auto', fontSize: '12px' } }, 'Ctrl+Enter saves'),
        onward, h('button', { class: 'btn', onclick: () => { contBanner(ctx, null); close(); } }, 'Cancel'), h('button', { class: 'btn fill', onclick: save }, 'Save note')].filter(Boolean)));
  });
}
/** Puts the quotation so far aside (with what was written about it), turns to the next page and waits for the rest. */
function continueOnNextPage(ctx, sel, color, onDone, text, draft) {
  ctx.cont = { text, page: sel.loc.page, draft };
  window.getSelection().removeAllRanges(); selectionBar(ctx, null);
  ctx.goToPage((sel.lastPage || sel.loc.page) + 1);
  contBanner(ctx, () => { const c = ctx.cont; contBanner(ctx, null); noteDialog(ctx, Object.assign({}, sel, { text: c.text, draft: c.draft }), color, onDone); });
}
/** Two halves of a quotation, one from each page. A word hyphenated across the page break is put together again. */
function joinQuote(a, b) {
  a = String(a || '').trimEnd(); b = String(b || '').trimStart();
  if (!a) return b; if (!b) return a;
  return /\p{L}[-­]$/u.test(a) && /^\p{Ll}/u.test(b) ? a.slice(0, -1) + b : a + ' ' + b;
}
/** The strip shown while a quotation waits for its second half; [back] reopens the note as it was. null removes it. */
function contBanner(ctx, back) {
  const old = ctx.mainArea.querySelector('.contbar'); if (old) old.remove();
  if (!back) { ctx.cont = null; return; }
  ctx.mainArea.append(h('div', { class: 'contbar' }, h('span', null, 'Continuing the quotation: select the rest on this page, then press Note…'),
    h('button', { class: 'btn', onclick: back }, 'Back to the note'), h('button', { class: 'btn quiet', onclick: () => contBanner(ctx, null) }, 'Give up')));
}

const LETTER = /[\p{L}\p{N}]/u;
/** Finds [quote] in [flat] (both reduced to lower-case letters and digits), allowing small differences
 *  in the middle; [continued] also accepts a note that began on the previous page. */
function findLoose(flat, quote, continued) {
  let q = ''; for (const ch of (quote || '').toLowerCase()) if (LETTER.test(ch)) q += ch;
  if (q.length < 3 || !flat) return null;
  let start = flat.indexOf(q);
  if (start >= 0) return [start, start + q.length];
  const head = q.slice(0, Math.min(36, q.length)), tail = q.slice(-Math.min(28, q.length));
  start = flat.indexOf(head);
  if (start >= 0) {
    const t = flat.indexOf(tail, start + head.length);
    const end = t >= 0 && t - start < q.length * 1.3 + 40 ? t + tail.length : Math.min(flat.length, start + q.length);
    return [start, end];
  }
  if (continued) {
    // The end of the quotation is on this page: from where it picks up (not from the running header above it) to its last word.
    let t = flat.indexOf(tail);
    if (t >= 0 && t < q.length * 1.3 + 400) {
      const end = t + tail.length; let i = q.length - tail.length;
      while (t > 0 && i > 0 && flat[t - 1] === q[i - 1]) { t--; i--; }
      return [t, end];
    }
  }
  return null;
}

function cleanSelected(text) {
  return text.replace(/­/g, '').replace(/(\p{Ll})-\s*\n\s*(\p{Ll})/gu, '$1$2').replace(/\s+/g, ' ').trim();
}

// ------------------------------------------------------------------ PDF reader

async function openPdf(ctx, params) {
  const d = ctx.d;
  pdfjsLib.GlobalWorkerOptions.workerSrc = 'lib/pdf.worker.min.js';
  // Only the pieces of the file that are needed are fetched (small ranges, no full download), so a
  // large book opens at its page quickly. The tablet serves a reordered copy of large PDFs when ready.
  const task = pdfjsLib.getDocument({
    url: `/api/doc/${d.id}/file${d.webCopy ? '?web=1' : ''}`, withCredentials: true,
    rangeChunkSize: 65536, disableAutoFetch: true, disableStream: true
  });
  const pdf = await task.promise;
  let labels = await pdf.getPageLabels().catch(() => null);
  const n = pdf.numPages;
  // Page numbers laid down by hand for this document come before those in the file.
  let pageSections = [];
  try { pageSections = (await api(`doc/${d.id}/page-numbers`)).sections || []; } catch (_) {}
  if (pageSections.length) labels = Array.from({ length: n }, (_, i) => pageLabelFor(pageSections, i + 1));
  const scroll = h('div', { class: 'pdfscroll' }), pagesEl = h('div', { class: 'pdfpages' });
  scroll.append(pagesEl);
  ctx.mainArea.append(scroll);

  let zoom = parseFloat(localGet('ml.zoom', '0')) || 0; // 0 = fit width
  const first = await pdf.getPage(1);
  const baseVp = first.getViewport({ scale: 1 });
  const fitScale = () => Math.min(3, Math.max(0.4, (scroll.clientWidth - 40) / baseVp.width));
  const scale = () => zoom || Math.min(fitScale(), 1.8);

  // Text mode, per-page fixes and OCR language (shared with the tablet). Pages that use OCR or a
  // repair get their text from the tablet, so they can be selected and highlighted here too.
  let tcfg = await api(`doc/${d.id}/text-config`).catch(() => null);
  let cfgVersion = 0;
  const tCache = new Map(); // page -> the tablet's text for it
  const needsTablet = i => { if (!tcfg) return false; const o = (tcfg.overrides || {})[i]; if (o) return o !== 'ORIGINAL'; return tcfg.mode !== 'ORIGINAL'; };
  const badge = (el, text, busy) => {
    let b = el.querySelector('.tsrc');
    if (!text) { if (b) b.remove(); return; }
    if (!b) { b = h('span', { class: 'tsrc' }); el.append(b); }
    b.textContent = text; b.classList.toggle('busy', !!busy);
  };
  /** Replaces the page's text layer with the words the tablet read (OCR or repaired), placed on the page. */
  async function applyTabletText(i, el, textDiv) {
    const ver = cfgVersion;
    let r = tCache.get(i);
    if (!r) {
      badge(el, 'Reading the text on the tablet…', true);
      try { r = await api(`doc/${d.id}/page-text?page=${i}`, { timeout: 180000 }); }
      catch (e) { badge(el, 'Text: ' + (e.message || 'failed')); return; }
      if (ver !== cfgVersion) return;
      tCache.set(i, r);
    }
    if (!textDiv.isConnected) return;
    if (r.same) { badge(el, null); return; }
    const W = el.clientWidth, H = el.clientHeight;
    clear(textDiv);
    const divs = [], strs = [];
    (r.words || []).forEach(([t, l, tp, rr, b]) => {
      if (!t) return;
      const sp = document.createElement('span');
      sp.textContent = t;
      const hh = Math.max(3, (b - tp) * H);
      sp.style.left = (l * W) + 'px'; sp.style.top = (tp * H) + 'px';
      sp.style.fontSize = (hh * 0.9) + 'px'; sp.style.fontFamily = 'sans-serif';
      sp._w = Math.max(1, (rr - l) * W);
      textDiv.append(sp); divs.push(sp);
    });
    const widths = divs.map(sp => sp.getBoundingClientRect().width);
    divs.forEach((sp, k) => {
      if (widths[k] > 0) sp.style.transform = `scaleX(${sp._w / widths[k]})`;
      sp.textContent = sp.textContent + ' ';
      strs.push(sp.textContent);
    });
    textDiv.classList.add('tablet');
    el._text = { divs, strs };
    paintHighlights(i);
    badge(el, r.source);
  }

  const pages = [];
  const rendered = new Map(); // index -> { scale, task }
  for (let i = 1; i <= n; i++) {
    const el = h('div', { class: 'ppage', 'data-page': i }, h('span', { class: 'pl' }, labels && labels[i - 1] && labels[i - 1] !== String(i) ? `${labels[i - 1]} · PDF ${i}` : `${i}`));
    pages.push(el);
    pagesEl.append(el);
  }
  const endCard = endOfChapterCard(ctx);
  if (endCard) pagesEl.append(endCard);
  const sizeAll = () => {
    const s = scale();
    pages.forEach(el => { el.style.width = Math.floor(baseVp.width * s) + 'px'; el.style.height = Math.floor(baseVp.height * s) + 'px'; });
  };
  sizeAll();

  async function renderPage(i) {
    const el = pages[i - 1];
    const s = scale();
    const have = rendered.get(i);
    if (have && have.scale === s) return;
    rendered.set(i, { scale: s });
    const page = await pdf.getPage(i);
    const vp = page.getViewport({ scale: s });
    el.style.width = Math.floor(vp.width) + 'px'; el.style.height = Math.floor(vp.height) + 'px';
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const canvas = h('canvas');
    canvas.width = Math.floor(vp.width * dpr); canvas.height = Math.floor(vp.height * dpr);
    canvas.style.width = Math.floor(vp.width) + 'px'; canvas.style.height = Math.floor(vp.height) + 'px';
    const textDiv = h('div', { class: 'textLayer' });
    textDiv.style.setProperty('--scale-factor', vp.scale);
    const hlDiv = h('div', { class: 'hl-layer' });
    await page.render({ canvasContext: canvas.getContext('2d'), viewport: vp, transform: dpr !== 1 ? [dpr, 0, 0, dpr, 0, 0] : null }).promise;
    if (rendered.get(i)?.scale !== s) return;
    [...el.querySelectorAll('canvas, .textLayer, .hl-layer')].forEach(x => x.remove());
    el.append(canvas, hlDiv, textDiv);
    const tc = await page.getTextContent();
    const textDivs = [], strs = [];
    await pdfjsLib.renderTextLayer({ textContentSource: tc, container: textDiv, viewport: vp, textDivs, textContentItemsStr: strs }).promise;
    el._text = { divs: textDivs, strs };
    el._textDiv = textDiv;
    paintHighlights(i);
    if (ctx.find && ctx.find.q) markFindInTextLayer(textDiv, ctx.find.q, optsOf(ctx.find));
    if (audioSent && audioSent.l.p === i) markAudioInTextLayer(textDiv, audioSent.x);
    if (needsTablet(i)) applyTabletText(i, el, textDiv).catch(console.error); else badge(el, null);
  }

  function unrender(i) {
    const el = pages[i - 1];
    if (!rendered.has(i)) return;
    rendered.delete(i);
    [...el.querySelectorAll('canvas, .textLayer, .hl-layer')].forEach(x => x.remove());
    el._text = null;
  }

  /** Marks a note's words on the page by finding its text in the page's text layer. */
  function paintHighlights(i) {
    const el = pages[i - 1];
    const layer = el.querySelector('.hl-layer');
    if (!layer || !el._text) return;
    clear(layer);
    // (Notes made in another file of the item are not drawn here.)
    // A quotation that runs over a page break is drawn on every page it reaches.
    const lastPage = x => { const m = /[–-]\s*(\d+)\s*$/.exec(x.pdfPages || ''); return m ? +m[1] : (x.printedPageLabel && /[–-]/.test(x.printedPageLabel) ? x.pageNumber + 1 : x.pageNumber); };
    const pageOf = x => x.file ? ((ctx.shared(x) || {}).pdfPage || 0) : x.pageNumber;   // a note of the EPUB: on the PDF page of its printed page
    const notes = ctx.notes.filter(x => { const p0 = pageOf(x); if (!p0) return false; const last = x.file ? p0 + (x.highlightedText.length > 24 ? 1 : 0) : lastPage(x); return p0 === i || (p0 < i && i <= last); });
    if (!notes.length) return;
    let flat = ''; const owner = [];
    el._text.strs.forEach((str, k) => { for (const ch of str.toLowerCase()) { if (LETTER.test(ch)) { flat += ch; owner.push(k); } } });
    const base = el.getBoundingClientRect();
    notes.forEach(note => {
      const span = findLoose(flat, note.highlightedText, pageOf(note) !== i);
      if (!span) return;
      const [start, end] = span;
      const ks = new Set(); for (let p = start; p < end && p < owner.length; p++) ks.add(owner[p]);
      ks.forEach(k => {
        const div = el._text.divs[k]; if (!div || !div.textContent.trim()) return;
        const r = div.getBoundingClientRect();
        layer.append(h('div', { 'data-note': note.id, style: { left: (r.left - base.left) + 'px', top: (r.top - base.top) + 'px', width: r.width + 'px', height: r.height + 'px', background: note.colorHex || '#FFEB3B' }, title: note.title }));
      });
    });
    if (focusNote) flashNote(el);
  }
  /** The note asked for (from a link to it): brought into view and marked for a moment. */
  let focusNote = null;
  function flashNote(el) {
    const marks = [...el.querySelectorAll(`.hl-layer [data-note="${focusNote}"]`)];
    if (!marks.length) return;
    focusNote = null;
    const top = Math.min(...marks.map(m => m.offsetTop));
    scroll.scrollTo({ top: Math.max(0, el.offsetTop + top - scroll.clientHeight / 3), behavior: 'smooth' });
    marks.forEach(m => { m.classList.remove('hl-flash'); void m.offsetWidth; m.classList.add('hl-flash'); });
    setTimeout(() => marks.forEach(m => m.classList.remove('hl-flash')), 3200);
  }

  const visible = new Set();
  const io = new IntersectionObserver(entries => {
    entries.forEach(en => { const i = +en.target.dataset.page; if (en.isIntersecting) visible.add(i); else visible.delete(i); });
    schedule();
  }, { root: scroll, rootMargin: '600px 0px' });
  let pending = 0;
  function schedule() {
    clearTimeout(pending);
    pending = setTimeout(() => {
      const want = [...visible].sort((a, b) => a - b);
      want.forEach(i => renderPage(i).catch(console.error));
      [...rendered.keys()].forEach(i => { if (!visible.has(i) && Math.abs(i - current) > 6) unrender(i); });
    }, 60);
  }

  let current = 1, audioSent = null;
  const slider = h('input', { type: 'range', min: 1, max: n, value: 1 });
  ctx.pageNumbers = () => pageNumbersDialog(d, current, n, labels && labels[current - 1], () => route());
  const where = h('span', { class: 'pagenos', title: 'Page numbers: say which printed page this is, and the rest follows', onclick: () => pageNumbersDialog(d, current, n, labels && labels[current - 1], () => route()) }, '');
  const chapterOf = p => { let t = ''; ctx.tocItems.forEach(x => { if (x.page <= p) t = x.title; }); return t; };
  function updatePlace() {
    const mid = scroll.scrollTop + scroll.clientHeight * 0.35;
    let p = 1;
    for (const el of pages) { if (el.offsetTop <= mid) p = +el.dataset.page; else break; }
    if (p !== current) { current = p; slider.value = p; saveProgress(); if (ctx.course && ctx.course.onPage) ctx.course.onPage(p); }
    const lab = labels && labels[p - 1];
    where.textContent = `${lab && lab !== String(p) ? 'p. ' + lab + ' · ' : ''}PDF ${p} / ${n}`;
    ctx.placeS.textContent = [chapterOf(p), `PDF page ${p} of ${n}`].filter(Boolean).join(' · ');
    ctx.tocItems.forEach(t => { t.current = false; });
    const cur = ctx.tocItems.filter(t => t.page <= p).pop(); if (cur) cur.current = true;
  }
  let progTimer = 0;
  function saveProgress() {
    clearTimeout(progTimer);
    progTimer = setTimeout(() => { api(`doc/${d.id}/progress`, { method: 'POST', json: { page: current, total: n } }).catch(() => {}); }, 2500);
  }
  scroll.addEventListener('scroll', () => { updatePlace(); }, { passive: true });
  slider.addEventListener('change', () => goPage(+slider.value));
  function goPage(p, smooth) { const el = pages[Math.max(1, Math.min(n, p)) - 1]; scroll.scrollTo({ top: el.offsetTop - 10, behavior: smooth ? 'smooth' : 'auto' }); }

  const zl = h('span', { class: 'mono', style: { fontSize: '11px', minWidth: '44px', textAlign: 'center' } });
  const setZoom = z => {
    const keep = current;
    zoom = z; localSet('ml.zoom', String(z));
    zl.textContent = Math.round(scale() * 100) + '%';
    sizeAll(); rendered.clear();
    pages.forEach((el, k) => { [...el.querySelectorAll('canvas, .textLayer, .hl-layer')].forEach(x => x.remove()); el._text = null; });
    goPage(keep); schedule();
  };
  ctx.zoomBox.append(
    h('button', { class: 'btn quiet', title: 'Smaller', onclick: () => setZoom(Math.max(0.4, +(scale() - 0.15).toFixed(2))) }, '−'), zl,
    h('button', { class: 'btn quiet', title: 'Larger', onclick: () => setZoom(Math.min(3, +(scale() + 0.15).toFixed(2))) }, '+'),
    h('button', { class: 'btn quiet', title: 'Fit the width', onclick: () => setZoom(0) }, 'Fit'));
  zl.textContent = Math.round(scale() * 100) + '%';
  // The hit map (where the search's matches are) sits on the slider.
  const hmEl = h('span', { class: 'hitmap', hidden: true });
  ctx.hitMap = { el: hmEl, total: n };
  ctx.status.append(where, h('span', { class: 'hmwrap' }, slider, hmEl), h('span', null, d.fileType));
  // "This chapter only" in the search: the chapter (or part) from the bookmarks around the page being read.
  ctx.chapterRange = () => {
    const items = ctx.tocItems; if (!items.length) return null;
    const c = items.filter(t => t.level <= 1 && t.page <= current).pop(); if (!c) return null;
    const next = items.find(t => t.page > c.page && t.level <= c.level);
    const end = next ? next.page - 1 : n;
    return { label: c.title, test: hit => hit.loc >= c.page && hit.loc <= end };
  };
  if (tcfg) ctx.zoomBox.prepend(pdfTextButton());

  /** “Text & OCR”: the book's text mode, OCR language, a fix for this page, a page check and exports. */
  function pdfTextButton() {
    const wrap = h('div', { class: 'menu' });
    const pop = h('div', { class: 'rspop tpop', hidden: true });
    const btn = h('button', { class: 'btn', title: 'Text & OCR (shared with the tablet)', onclick: e => { e.stopPropagation(); pop.hidden = !pop.hidden; if (!pop.hidden) { report = null; draw(); } } }, 'Text');
    pop.addEventListener('click', e => e.stopPropagation());
    document.addEventListener('click', () => { pop.hidden = true; });
    let report = null, checking = false, saving = false;
    const save = async patch => {
      saving = true; draw();
      try { tcfg = await api(`doc/${d.id}/text-config`, { method: 'PUT', json: patch }); cfgVersion++; tCache.clear(); setZoom(zoom); toast('Text setting saved — the tablet uses it too'); }
      catch (e) { fail(e); }
      saving = false; draw();
    };
    const line = (label, el, note) => h('div', { class: 'rsline' }, h('span', { class: 'label' }, label), el, note ? h('div', { class: 'muted rsnote' }, note) : null);
    function draw() {
      clear(pop);
      const page = current;
      const mode = (tcfg.modes || []).find(m => m.id === tcfg.mode) || {};
      const pageOpt = (tcfg.overrides || {})[page] || 'FOLLOW_DOCUMENT';
      const opt = (tcfg.pageOptions || []).find(o => o.id === pageOpt) || {};
      pop.append(h('div', { class: 'rshead' }, h('b', null, 'Text & OCR'), h('span', { class: 'muted' }, 'Shared with the tablet')));
      pop.append(line('Text of this book', h('div', { class: 'row', style: { gap: '4px' } }, (tcfg.modes || []).map(m =>
        h('button', { class: 'chip' + (m.id === tcfg.mode ? ' on' : ''), disabled: saving, title: m.description, onclick: () => save({ mode: m.id }) }, m.label))), mode.description));
      const lang = h('select', { disabled: saving }, (tcfg.languages || []).map(l => h('option', { value: l.code }, l.label)));
      lang.value = tcfg.ocrLanguage || 'AUTO';
      lang.addEventListener('change', () => save({ ocrLanguage: lang.value }));
      pop.append(line('OCR language', lang));
      const sel = h('select', { disabled: saving }, (tcfg.pageOptions || []).map(o => h('option', { value: o.id }, o.id === 'FOLLOW_DOCUMENT' ? 'Same as the book' : o.title)));
      sel.value = pageOpt;
      sel.addEventListener('change', () => save({ page, override: sel.value }));
      const fixed = Object.keys(tcfg.overrides || {}).length;
      pop.append(line(`This page · PDF ${page}`, sel, pageOpt !== 'FOLLOW_DOCUMENT' ? opt.description : (fixed ? `${fixed} page${fixed === 1 ? ' has' : 's have'} its own fix.` : '')));
      const checkBtn = h('button', { class: 'btn', disabled: checking, onclick: async () => {
        checking = true; report = null; draw();
        try { report = await api(`doc/${d.id}/page-check?page=${page}`, { timeout: 120000 }); } catch (e) { report = { error: e.message || String(e) }; }
        checking = false; draw();
      } }, checking ? 'Checking…' : 'Check this page');
      pop.append(h('div', { class: 'row' }, checkBtn, h('span', { class: 'muted', style: { fontSize: '12px' } }, 'The tablet looks at the page and its text.')));
      if (report && report.error) pop.append(h('div', { class: 'warn' }, report.error));
      else if (report) {
        const rec = report.recommended || {};
        pop.append(h('div', { class: 'tcheck' },
          h('div', { class: 'tclass tc-' + ((report.classification || {}).id || '').toLowerCase() }, (report.classification || {}).title || ''),
          h('div', { class: 'rsnote' }, report.summary || (report.classification || {}).advice || ''),
          h('div', { class: 'muted rsnote' }, `${report.words} word${report.words === 1 ? '' : 's'} in the PDF's own text · now using: ${report.activeSource || '—'}`),
          (report.issues || []).length ? h('ul', { class: 'tissues' }, report.issues.map(x => h('li', null, h('b', null, x.title), h('div', { class: 'muted' }, x.explanation)))) : null,
          report.sampleOriginal || report.sampleRepaired ? h('details', null, h('summary', { class: 'label', style: { cursor: 'pointer' } }, 'Sample text'),
            report.sampleOriginal ? h('div', null, h('div', { class: 'label' }, 'As in the PDF'), h('pre', { class: 'bibtex' }, report.sampleOriginal)) : null,
            report.sampleRepaired && report.sampleRepaired !== report.sampleOriginal ? h('div', null, h('div', { class: 'label' }, 'Repaired'), h('pre', { class: 'bibtex' }, report.sampleRepaired)) : null) : null,
          rec.id && rec.id !== 'FOLLOW_DOCUMENT' && rec.id !== pageOpt ? h('div', { class: 'row' }, h('span', { class: 'rsnote' }, 'Recommended: ', h('b', null, rec.title || rec.label)),
            h('button', { class: 'btn fill', disabled: saving, onclick: () => save({ page, override: rec.id }) }, 'Use it for this page')) : null));
      }
      pop.append(line('Export the text', h('div', { class: 'row', style: { gap: '4px' } },
        h('button', { class: 'btn', onclick: () => download(`doc/${d.id}/export/clean-text`, 'Reading every page on the tablet…') }, 'Clean text (.txt)'),
        h('button', { class: 'btn', onclick: () => download(`doc/${d.id}/export/searchable-pdf`, 'Making a searchable PDF on the tablet…') }, 'Searchable PDF')),
        'Uses the settings above. OCR runs on the tablet, so a scanned book can take a few minutes.'));
    }
    wrap.append(btn, pop);
    return wrap;
  }
  let resizeT = 0;
  const onResize = () => { clearTimeout(resizeT); resizeT = setTimeout(() => { if (!zoom) setZoom(0); }, 250); };
  window.addEventListener('resize', onResize);

  // Contents from the PDF's bookmarks (read in the background, so opening does not wait for it)
  (async () => { try {
    const outline = await pdf.getOutline();
    const items = [];
    const walk = async (list, level) => {
      for (const it of list || []) {
        let page = null;
        try {
          const dest = typeof it.dest === 'string' ? await pdf.getDestination(it.dest) : it.dest;
          if (dest && dest[0]) page = (await pdf.getPageIndex(dest[0])) + 1;
        } catch (_) {}
        if (page) items.push({ title: it.title, level, page, go: () => goPage(page) });
        if (it.items && it.items.length && level < 3) await walk(it.items, level + 1);
      }
    };
    await walk(outline, 0);
    ctx.tocItems = items;
    updatePlace(); ctx.renderSide();
  } catch (_) {} })();

  // Selection → bar
  let selTimer = 0;
  const onSel = () => {
    clearTimeout(selTimer);
    selTimer = setTimeout(() => {
      const s = window.getSelection();
      if (!s || s.isCollapsed || !scroll.contains(s.anchorNode)) { if (!document.querySelector('.scrim')) selectionBar(ctx, null); return; }
      const text = cleanSelected(s.toString());
      if (text.length < 2) return;
      const pageOf = node => { const el = (node.nodeType === 1 ? node : node.parentElement).closest('.ppage'); return el ? +el.dataset.page : current; };
      let a = pageOf(s.anchorNode), b = pageOf(s.focusNode); if (a > b) [a, b] = [b, a];
      // The second half of a quotation continued from an earlier page: joined to the first, under its page.
      const cont = ctx.cont && b >= ctx.cont.page ? ctx.cont : null;
      const newPages = [a, b];
      const fullText = cont ? joinQuote(cont.text, text) : text;
      if (cont) a = cont.page;
      const lab = labels && labels[a - 1];
      const labB = labels && labels[b - 1];
      const printedOk = x => x && /\d|^[ivxlc]+$/i.test(x);
      selectionBar(ctx, {
        text: fullText, draft: cont ? cont.draft : null, pdf: true, lastPage: b,
        pageRef: printedOk(lab) && lab !== String(a) ? (b > a && printedOk(labB) ? `${lab}–${labB}` : lab) : (b > a ? `${a}–${b}` : String(a)),
        where: `${chapterOf(a) ? chapterOf(a) + ' · ' : ''}PDF page ${a}${b > a ? '–' + b : ''}`,
        printed: printedOk(lab) ? (b > a && printedOk(labB) ? `${lab}–${labB}` : lab) : '',
        loc: { page: a, chapter: chapterOf(a) },
        save: async extra => {
          extra = courseTags(ctx, extra);
          const r = await api(`doc/${d.id}/highlights`, { method: 'POST', json: Object.assign({ text: fullText, page: a, endPage: b, chapter: chapterOf(a), printedLabel: lab && /\d|^[ivxlc]+$/i.test(lab) && lab !== String(a) ? lab : '' }, extra) });
          ctx.notes.push(r);
          return r;
        }
      }, cancelled => { window.getSelection().removeAllRanges(); selectionBar(ctx, null); if (!cancelled) { contBanner(ctx, null); [a, b].concat(newPages).forEach(paintHighlights); ctx.renderSide(); } });
    }, 250);
  };
  document.addEventListener('selectionchange', onSel);

  ctx.pageCount = n;
  ctx.goToPage = p => goPage(p);
  let menuPage = 0;
  ctx.place = () => {
    const p = menuPage || current;
    const lab = labels && labels[p - 1];
    return { page: p, label: lab && lab !== String(p) && /\d|^[ivxlc]+$/i.test(lab) ? lab : '', chapter: chapterOf(p), loc: { page: p, chapter: chapterOf(p) } };
  };
  onContext(scroll, e => {
    const pg = e.target.closest && e.target.closest('.ppage');
    menuPage = pg ? +pg.dataset.page : current;
    const s = window.getSelection();
    let inSel = false;
    if (s && !s.isCollapsed && ctx.sel) {
      for (let i = 0; i < s.rangeCount; i++) {
        for (const r of s.getRangeAt(i).getClientRects()) if (e.clientX >= r.left - 2 && e.clientX <= r.right + 2 && e.clientY >= r.top - 2 && e.clientY <= r.bottom + 2) inSel = true;
      }
    }
    return readerContext(ctx, e, inSel);
  });

  /** The PDF page that carries a printed page number (when the PDF knows its page numbers). */
  const pdfOfPrinted = pr => { if (!labels || pr == null || pr === '') return null; const i = labels.findIndex(l => String(l) === String(pr)); return i >= 0 ? i + 1 : null; };
  ctx.pdfOfPrinted = pdfOfPrinted;
  const startPage = pdfOfPrinted(params.get('pp')) || +params.get('page') || d.currentPage || 1;
  requestAnimationFrame(() => { goPage(startPage); updatePlace(); pages.forEach(p => io.observe(p)); });

  return {
    kind: 'pdf',
    bigger: () => setZoom(Math.min(3, +(scale() + 0.15).toFixed(2))),
    smaller: () => setZoom(Math.max(0.4, +(scale() - 0.15).toFixed(2))),
    next: () => goPage(current + 1, true),
    prev: () => goPage(current - 1, true),
    place: () => ({ pdfPage: current, printed: (labels && labels[current - 1]) || '' }),
    goToNote: note => {
      focusNote = note.id;
      const pn = note.file ? ((ctx.shared(note) || {}).pdfPage || note.pageNumber) : note.pageNumber;
      goPage(pn, true);
      // Already drawn: mark it now; otherwise when the page is drawn.
      const el = pages[pn - 1];
      setTimeout(() => { if (focusNote === note.id && el) { paintHighlights(pn); } }, 500);
      setTimeout(() => { if (focusNote === note.id) focusNote = null; }, 8000);
    },
    goToHit: (hit, q, whole) => {
      goPage(hit.loc, true);
      pages.forEach(el => { if (el._textDiv) markFindInTextLayer(el._textDiv, q, whole); });
      setTimeout(() => { const m = pages[hit.loc - 1] && pages[hit.loc - 1].querySelector('.find-hit'); if (m) m.scrollIntoView({ block: 'center' }); }, 450);
    },
    markFind: (q, whole) => pages.forEach(el => { if (el._textDiv) markFindInTextLayer(el._textDiv, q, whole); }),
    // The audiobook's sentence: marked in its page's text, and the page shown when following.
    audioMark: (sn, follow) => {
      audioSent = sn;
      pages.forEach(el => { if (el._textDiv) markAudioInTextLayer(el._textDiv, null); });
      if (!sn) return;
      if (follow && sn.l.p !== current) goPage(sn.l.p, true);
      const el = pages[sn.l.p - 1]; if (el && el._textDiv) markAudioInTextLayer(el._textDiv, sn.x);
    },
    audioHere: () => ({ page: current }),
    clearFind: () => pages.forEach(el => { if (el._textDiv) markFindInTextLayer(el._textDiv, '', false); }),
    notesChanged: () => { [...rendered.keys()].forEach(paintHighlights); },
    destroy: () => {
      document.removeEventListener('selectionchange', onSel);
      window.removeEventListener('resize', onResize);
      io.disconnect();
      clearTimeout(progTimer);
      api(`doc/${d.id}/progress`, { method: 'POST', json: { page: current, total: n } }).catch(() => {});
      pdf.destroy();
    }
  };
}

// ------------------------------------------------------------------ EPUB reader

async function openEpub(ctx, params) {
  const d = ctx.d;
  const msg = document.getElementById('rloadmsg');
  const [buf, index] = await Promise.all([
    fetch(`/api/doc/${d.id}/file`, { credentials: 'same-origin' }).then(r => { if (!r.ok) throw new Error('Could not load the book file.'); return r.arrayBuffer(); }),
    api(`doc/${d.id}/epub-index`).catch(() => null)
  ]);
  if (msg) msg.textContent = 'Laying out pages…';
  const book = ePub();
  await book.open(buf, 'binary');
  await book.ready;

  const wrap = h('div', { class: 'epubwrap' });
  const view = h('div', { class: 'epubview' });
  const prevEl = h('div', { class: 'side', title: 'Previous page (←)' }, '‹'), nextEl = h('div', { class: 'side', title: 'Next page (→)' }, '›');
  wrap.append(prevEl, view, nextEl);
  ctx.mainArea.append(wrap);

  // Laid out with the tablet's reading settings (theme, size, margins, columns, fonts …).
  const isScroll = () => RS.viewMode === 'VERTICAL_SCROLL';
  const spreadFor = () => (!isScroll() && +RS.columns === 2 ? 'auto' : 'none');
  const SPREAD_MIN = 640;
  const frame = () => {
    const two = !isScroll() && +RS.columns === 2;
    // like the printed book, the top and bottom margins hold the running head and the page number
    const bookMin = rsPageNumbers() === 'book' ? 44 : 0;
    view.style.padding = isScroll() ? `0 ${RS.marginDp}px` : `${Math.max(RS.topMarginDp, bookMin)}px ${RS.marginDp}px ${Math.max(RS.bottomMarginDp, bookMin)}px`;
    view.style.setProperty('--ep-pad-x', RS.marginDp + 'px');
    view.style.maxWidth = (two ? 1440 : 820) + RS.marginDp * 2 + 'px';
    wrap.classList.toggle('book', !isScroll());
    wrap.classList.toggle('scrollv', isScroll());
  };
  /** The spine down the middle, shown only while two pages are actually side by side. */
  const markSpread = () => {
    let on = false;
    try { on = !isScroll() && rendition.manager && rendition.manager.layout && rendition.manager.layout.divisor > 1; } catch (_) {}
    view.classList.toggle('spread', !!on);
  };
  frame();
  const rendition = book.renderTo(view, { width: '100%', height: '100%', flow: isScroll() ? 'scrolled-doc' : 'paginated', spread: spreadFor(), minSpreadWidth: SPREAD_MIN, allowScriptedContent: false });
  const styleInto = contents => {
    const doc = contents && contents.document; if (!doc || !doc.head) return;
    let st = doc.getElementById('ml-reader-style');
    if (!st) { st = doc.createElement('style'); st.id = 'ml-reader-style'; doc.head.appendChild(st); }
    st.textContent = epubCss();
  };
  rendition.hooks.content.register(styleInto);
  // Pages must always start on a page boundary. Dragging a selection to the edge (or a link
  // taking focus) can scroll the page strip by any amount, and page turns then keep that offset —
  // so the strip is snapped back to the nearest whole page / spread when it comes to rest.
  let snapT = 0, dragging = false;
  const snap = () => {
    if (isScroll() || dragging) return;
    const m = rendition.manager; if (!m || !m.container || !m.layout) return;
    const c = m.container, dl = m.layout.delta; if (!dl) return;
    const sl = c.scrollLeft, target = Math.round(sl / dl) * dl;
    if (Math.abs(sl - target) > 1) { c.scrollLeft = target; try { rendition.reportLocation(); } catch (_) {} }
  };
  const watchStrip = () => {
    const c = rendition.manager && rendition.manager.container;
    if (!c || c._mlSnap) return;
    c._mlSnap = true;
    c.addEventListener('scroll', () => { clearTimeout(snapT); snapT = setTimeout(snap, 160); }, { passive: true });
  };
  rendition.on('rendered', watchStrip);
  rendition.on('relocated', () => { watchStrip(); clearTimeout(snapT); snapT = setTimeout(snap, 160); });
  // Pictures: a click on one opens it larger, with the book's other pictures a step away.
  let picList = null, picLoading = null;
  const picPath = (src, secPath) => { try { return decodeURIComponent(new URL(src, 'http://epub' + (secPath.startsWith('/') ? '' : '/') + secPath).pathname); } catch (_) { return null; } };
  const picCaption = el => {
    const fig = el.closest('figure');
    const fc = fig && fig.querySelector('figcaption');
    const t = (fc && fc.textContent) || el.getAttribute('alt') || el.getAttribute('title') || '';
    return t.replace(/\s+/g, ' ').trim();
  };
  const bookPictures = () => picLoading || (picLoading = (async () => {
    const out = [];
    for (const sec of (book.spine.spineItems || [])) {
      let doc; try { doc = await sec.load(book.load.bind(book)); } catch (_) { continue; }
      const secPath = sec.url || book.resolve(sec.href) || sec.href;
      [...doc.querySelectorAll('img, image')].forEach((el, n) => {
        const src = el.getAttribute('src') || el.getAttribute('href') || el.getAttributeNS('http://www.w3.org/1999/xlink', 'href') || '';
        const path = src && !/^data:/.test(src) ? picPath(src, String(secPath).replace(/^\w+:\/\/[^/]+/, '')) : null;
        if (!path && !/^data:/.test(src)) return;
        out.push({ key: sec.index + ':' + n, caption: picCaption(el), name: (d.title || 'Picture').slice(0, 50) + ' - ' + (path ? path.split('/').pop() : 'picture ' + (out.length + 1)),
          url: path ? () => book.archive.createUrl(path) : src });
      });
      try { sec.unload(); } catch (_) {}
    }
    picList = out; return out;
  })());
  rendition.hooks.content.register(contents => {
    const doc = contents.document; if (!doc) return;
    try { const st = doc.createElement('style'); st.textContent = 'img, svg image { cursor: zoom-in; }'; doc.head && doc.head.append(st); } catch (_) {}
    // Where a picture lives in the book's file (for pictures whose address the reader did not rewrite, e.g. names with spaces).
    const secOf = () => { try { const sec = book.spine.get(contents.sectionIndex); return String((sec && (sec.url || book.resolve(sec.href))) || '').replace(/^\w+:\/\/[^/]+/, ''); } catch (_) { return ''; } };
    const archivePath = el => { const src = el.getAttribute('src') || el.getAttribute('href') || el.getAttributeNS('http://www.w3.org/1999/xlink', 'href') || ''; return src && !/^(blob|data):/.test(src) ? picPath(src, secOf()) : null; };
    const mend = el => { if (el.tagName.toLowerCase() !== 'img' || el._mended || (el.complete && el.naturalWidth)) return; const path = archivePath(el); if (!path) return; el._mended = true; book.archive.createUrl(path).then(u => { el.src = u; }).catch(() => {}); };
    doc.querySelectorAll('img').forEach(el => { if (el.complete && !el.naturalWidth) mend(el); else el.addEventListener('error', () => mend(el), { once: true }); });
    doc.addEventListener('click', e => {
      const el = e.target && e.target.closest && e.target.closest('img, image'); if (!el) return;
      const sel = doc.getSelection && doc.getSelection(); if (sel && !sel.isCollapsed && sel.toString().trim()) return;
      e.preventDefault(); e.stopPropagation();
      const key = contents.sectionIndex + ':' + [...doc.querySelectorAll('img, image')].indexOf(el);
      const ap = archivePath(el), shown = el.currentSrc || el.getAttribute('src') || '';
      const here = { key, caption: picCaption(el), name: (d.title || 'Picture').slice(0, 50) + (ap ? ' - ' + ap.split('/').pop() : ''), url: /^(blob|data):/.test(shown) ? shown : ap ? () => book.archive.createUrl(ap) : shown };
      if (picList) { const i = picList.findIndex(p => p.key === key); return openImageViewer(i >= 0 ? picList : [here], Math.max(0, i)); }
      const v = openImageViewer([here], 0);
      bookPictures().then(list => { if (v && list.some(p => p.key === key)) v.update(list); }).catch(() => {});
    }, true);
    doc.addEventListener('mousedown', () => { dragging = true; });
    doc.addEventListener('mouseup', () => { dragging = false; clearTimeout(snapT); snapT = setTimeout(snap, 120); });
  });
  window.addEventListener('mouseup', () => { if (dragging) { dragging = false; clearTimeout(snapT); snapT = setTimeout(snap, 120); } });
  let lastSize = '', sizeT = 0;
  const ro = typeof ResizeObserver !== 'undefined' ? new ResizeObserver(() => {
    const r = view.getBoundingClientRect(); const key = Math.round(r.width) + 'x' + Math.round(r.height);
    if (key === lastSize) return; const first = !lastSize; lastSize = key; if (first) return;
    clearTimeout(sizeT);
    sizeT = setTimeout(async () => {
      const cfi = lastLoc && lastLoc.start ? lastLoc.start.cfi : null;
      try { rendition.resize(); } catch (_) {}
      if (cfi) { try { await rendition.display(cfi); } catch (_) {} }
      markSpread();
      painted.forEach(c => { try { rendition.annotations.remove(c, 'highlight'); } catch (_) {} }); painted.clear();
      setTimeout(() => (rendition.getContents() || []).forEach(c => paintIn(c)), 120);
    }, 200);
  }) : null;
  if (ro) ro.observe(view);
  rendition.themes.fontSize(Math.round(RS.fontSizeSp / 18 * 100) + '%');
  const hlStyle = color => ({ fill: color || '#FFEB3B', 'fill-opacity': RS.theme === 'DARK' ? '0.35' : '0.4', 'mix-blend-mode': (RS_THEMES[RS.theme] || RS_THEMES.WHITE).hl });
  rsListeners.add(async (now, before) => {
    const cfi = lastLoc && lastLoc.start ? lastLoc.start.cfi : null;
    frame();
    (rendition.getContents() || []).forEach(styleInto);
    if (now.fontSizeSp !== before.fontSizeSp) rendition.themes.fontSize(Math.round(now.fontSizeSp / 18 * 100) + '%');
    if (now.viewMode !== before.viewMode) rendition.flow(isScroll() ? 'scrolled-doc' : 'paginated');
    if (now.viewMode !== before.viewMode || +now.columns !== +before.columns) rendition.spread(spreadFor(), SPREAD_MIN);
    try { rendition.resize(); } catch (_) {}
    // Highlights are drawn for one layout; draw them again for the new one.
    const repaint = () => { painted.forEach(c => { try { rendition.annotations.remove(c, 'highlight'); } catch (_) {} }); painted.clear(); (rendition.getContents() || []).forEach(c => paintIn(c)); };
    setTimeout(async () => { if (cfi) { try { await rendition.display(cfi); } catch (_) {} } markSpread(); setTimeout(repaint, 120); }, 60);
  });

  prevEl.onclick = () => rendition.prev();
  nextEl.onclick = () => rendition.next();

  // Contents
  const flatToc = [];
  const walk = (items, level) => (items || []).forEach(it => { flatToc.push({ title: (it.label || '').trim(), href: it.href, level, go: () => rendition.display(it.href) }); walk(it.subitems, level + 1); });
  walk(book.navigation && book.navigation.toc, 0);
  ctx.tocItems = flatToc;
  const fileOf = href => (href || '').split('#')[0].replace(/^\.?\//, '');
  const tocFor = href => { const f = fileOf(href); let t = null; flatToc.forEach(x => { if (fileOf(x.href) === f || f.endsWith('/' + fileOf(x.href)) || fileOf(x.href).endsWith('/' + f)) t = t || x; }); return t; };

  // App positions <-> places in the book
  const resourceFor = href => {
    if (!index) return null;
    const c = fileOf(href);
    return index.resources.find(r => r.href === c) || index.resources.find(r => r.href.endsWith('/' + c)) || index.resources.find(r => c.endsWith('/' + r.href)) || index.resources.find(r => r.href.split('/').pop() === c.split('/').pop());
  };
  const spineHrefFor = res => { const items = book.spine.spineItems || []; const it = items.find(s => res.href === s.href || res.href.endsWith('/' + s.href) || s.href.endsWith('/' + res.href) || res.href.split('/').pop() === s.href.split('/').pop()); return it ? it.href : null; };
  const locatePos = pos => {
    if (!index) return null;
    let r = null; index.resources.forEach(x => { if (x.first <= pos) r = x; });
    r = r || index.resources[0];
    return r ? { href: spineHrefFor(r), progression: Math.max(0, Math.min(1, (pos - r.first) / Math.max(1, r.count))) } : null;
  };

  // Text-offset helpers inside a chapter document
  const bodyText = doc => (doc.body ? doc.body.textContent : '') || '';
  function offsetOf(doc, node, off) {
    const r = doc.createRange(); r.setStart(doc.body, 0);
    try { r.setEnd(node, off); } catch (_) { return 0; }
    return r.toString().length;
  }
  // (the page itself is never a marker: an EPUB made here had body class "no-pagenums")
  const PAGE_MARKS = '[epub\\:type~="pagebreak"], [role="doc-pagebreak"], span[id^="page"], a[id^="page"], span[id^="pg"], :not(html):not(body)[class*="pagebreak"], :not(html):not(body)[class*="pagenum"]';
  const markLabel = m => {
    const t = (m.getAttribute('title') || m.getAttribute('aria-label') || m.textContent || m.id || '').trim();
    const v = t.replace(/^(page|side|pg|p\.?|s\.?)\s*/i, '').trim();
    return v && v.length < 12 ? v : '';
  };
  function pageLabelAt(doc, range) {
    const marks = [...doc.querySelectorAll(PAGE_MARKS)];
    let label = '';
    for (const m of marks) {
      const rel = m.compareDocumentPosition(range.startContainer);
      if (rel & Node.DOCUMENT_POSITION_FOLLOWING || m.contains(range.startContainer)) {
        const v = markLabel(m);
        if (v) label = v;
      } else break;
    }
    return label;
  }
  /** The printed page(s) a selection is on: "25", or "25–26" when it runs over a page break. */
  function pageSpanAt(doc, range) {
    const first = pageLabelAt(doc, range);
    let last = first;
    for (const m of doc.querySelectorAll(PAGE_MARKS)) {
      let inside = false; try { inside = range.intersectsNode(m) && !m.contains(range.startContainer); } catch (_) {}
      if (inside) { const v = markLabel(m); if (v) last = v; }
    }
    return first && last && last !== first ? `${first}–${last}` : (last || first);
  }
  /** The selected text without the page markers inside it ("anachronistic p. 26conceptual" → "anachronistic conceptual"). */
  function textWithoutMarks(range) {
    const frag = range.cloneContents();
    frag.querySelectorAll(PAGE_MARKS).forEach(m => m.remove());
    return frag.textContent;
  }
  function rangeForText(doc, quote) {
    const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
    let flat = ''; const map = [];
    let n;
    while ((n = walker.nextNode())) {
      if (n.parentElement && n.parentElement.closest(PAGE_MARKS)) continue;   // a page marker is not part of the quotation
      const v = n.nodeValue.toLowerCase();
      for (let k = 0; k < v.length; k++) if (LETTER.test(v[k])) { flat += v[k]; map.push([n, k]); }
    }
    const span = findLoose(flat, quote, false);
    if (!span) return null;
    const a = map[span[0]], b = map[Math.min(span[1], map.length) - 1];
    if (!a || !b) return null;
    const r = doc.createRange(); r.setStart(a[0], a[1]); r.setEnd(b[0], b[1] + 1);
    return r;
  }

  // Show the book's notes as highlights
  const painted = new Map(); // noteId -> cfi
  function paintIn(contents) {
    const doc = contents.document; if (!doc || !doc.body) return;
    const sectionHref = contents.section ? contents.section.href : '';
    const res = resourceFor(sectionHref);
    ctx.notes.forEach(note => {
      const sh = note.file ? ctx.shared(note) : null;
      if (note.file && !sh) return;   // made in another file of the item (not an edition of this one)
      if (sh) {   // made in the PDF: in the chapter file its page begins in, found by its words
        if (painted.has(note.id)) return;
        let file = sectionHref; if (!file) { try { const sp = book.spine.get(contents.sectionIndex); file = sp ? sp.href : ''; } catch (_) {} }
        if (String(file).split('#')[0].split('/').pop() !== sh.file) return;
        const range = rangeForText(doc, note.highlightedText); if (!range) return;
        let cfi = null; try { cfi = contents.cfiFromRange(range); } catch (_) {}
        if (!cfi) return;
        painted.set(note.id, cfi);
        rendition.annotations.highlight(cfi, { id: note.id }, () => { const nn = ctx.notes.find(x => x.id === note.id); if (nn) editNote(nn, () => ctx.refreshNotes()); }, 'ml-hl', hlStyle(note.colorHex));
        return;
      }
      if (painted.has(note.id)) return;
      if (res && (note.pageNumber < res.first || note.pageNumber >= res.first + res.count)) {
        // Not in this chapter by position; still try the text when the chapter title matches.
        const t = tocFor(sectionHref);
        if (!(t && note.chapterTitle && t.title.toLowerCase() === note.chapterTitle.toLowerCase())) return;
      }
      const range = rangeForText(doc, note.highlightedText);
      if (!range) return;
      let cfi = null;
      try { cfi = contents.cfiFromRange(range); } catch (_) {}
      if (!cfi) return;
      painted.set(note.id, cfi);
      rendition.annotations.highlight(cfi, { id: note.id }, () => { const nn = ctx.notes.find(x => x.id === note.id); if (nn) editNote(nn, () => ctx.refreshNotes()); }, 'ml-hl', hlStyle(note.colorHex));
    });
  }
  rendition.hooks.content.register(contents => { setTimeout(() => paintIn(contents), 50); });

  // Place, progress and the status line
  let lastLoc = null, audioCfi = null;
  const where = h('span', null, '');
  const fontBox = h('span', { class: 'row', style: { gap: '4px' } });
  const fl = h('span', { class: 'mono', style: { fontSize: '11px', minWidth: '40px', textAlign: 'center' }, title: 'Text size (as on the tablet)' }, Math.round(RS.fontSizeSp) + ' pt');
  rsListeners.add(now => { fl.textContent = Math.round(now.fontSizeSp) + ' pt'; });
  const setFont = sp => setReaderSettings({ fontSizeSp: Math.max(10, Math.min(40, Math.round(sp))) });
  ctx.zoomBox.append(viewSwitch(), h('button', { class: 'btn quiet', title: 'Smaller text', onclick: () => setFont(RS.fontSizeSp - 1) }, 'A−'), fl, h('button', { class: 'btn quiet', title: 'Larger text', onclick: () => setFont(RS.fontSizeSp + 1) }, 'A+'));
  const hmEl = h('span', { class: 'hitmap', hidden: true });
  ctx.hitMap = { el: hmEl, total: index && index.total ? index.total : 0 };
  ctx.status.append(where, h('span', { class: 'hmwrap spacer' }, hmEl), h('span', null, 'EPUB'), fontBox);
  // "This chapter only" in the search: the file (chapter) being read.
  ctx.chapterRange = () => {
    const href = lastLoc && lastLoc.start && lastLoc.start.href; if (!href) return null;
    const f = fileOf(href); const t = tocFor(href);
    const same = x => { const g = fileOf(x); return g === f || g.endsWith('/' + f) || f.endsWith('/' + g); };
    return { label: t ? t.title : '', test: hit => !!hit.href && same(hit.href) };
  };
  const endCard = endOfChapterCard(ctx);
  if (endCard) { endCard.style.position = 'absolute'; endCard.style.left = '50%'; endCard.style.bottom = '18px'; endCard.style.transform = 'translateX(-50%)'; endCard.style.zIndex = '25'; endCard.hidden = true; ctx.mainArea.append(endCard); }
  rendition.on('relocated', loc => {
    lastLoc = loc;
    markSpread();
    if (endCard) endCard.hidden = !loc.atEnd;
    const st = loc.start || {};
    const t = tocFor(st.href);
    const res = resourceFor(st.href);
    const disp = st.displayed || {};
    let pos = '';
    if (res && disp.total) pos = `pos. ${res.first + Math.floor((Math.max(0, disp.page - 1) / disp.total) * res.count)} of ${index.total}`;
    where.textContent = [t ? t.title : '', disp.total ? `page ${disp.page} of ${disp.total} in this chapter` : '', pos].filter(Boolean).join(' · ');
    ctx.placeS.textContent = t ? t.title : '';
    flatToc.forEach(x => { x.current = x === t; });
    try { localSet('ml.epubLoc.' + d.id, st.cfi || ''); } catch (_) {}
  });

  // Page numbers (Aa → Page numbers, the same two switches as on the tablet):
  // - off: none in the text;
  // - in the text: a small label where each printed page begins;
  // - like the printed book, pages: each printed page begins a new screen page (a column break at its marker),
  //   with the chapter at the top left, the author at the top right and the page number at the foot;
  // - like the printed book, scroll: a line across the text where each printed page begins, with its number.
  const isFolio = v => /^(\d{1,4}|[ivxlcdm]{1,7})$/i.test(v);
  const MONO = 'ui-monospace, "Roboto Mono", Menlo, Consolas, monospace';
  const markStyles = {
    // (a book may hide its markers with display: none; they are kept in the flow so "go to page" can find them)
    off: `.ml-pm { font-size: 0 !important; display: inline !important; }`,
    inline: `.ml-pm { font-size: 0 !important; display: inline !important; }
      .ml-pm::before { content: attr(data-ml-p); display: inline-block; font: 600 max(10px, .62rem)/1.3 ${MONO}; text-indent: 0; font-style: normal;
        padding: 0 .3em; margin: 0 .45em; border: 1px solid currentColor; border-radius: .3em; opacity: .55; vertical-align: .15em; white-space: nowrap; }`,
    book: `.ml-pm { font-size: 0 !important; line-height: 0 !important; padding: 0 !important; margin: 0 !important; border: 0 !important; }
      .ml-pb { display: block !important; height: 0 !important; overflow: hidden !important; break-before: column !important; -webkit-column-break-before: always !important; }
      .ml-pm.ml-blank { display: block !important; height: 1px !important; }`,
    scroll: `.ml-pm { display: flex !important; align-items: center; margin: 1.3rem 0 1rem !important; text-indent: 0 !important; font-size: 0 !important; line-height: 1 !important; }
      .ml-pm::before { content: attr(data-ml-cap); flex: none; font: 600 max(10px, .7rem)/1 ${MONO}; opacity: .6; margin-right: .7rem; }
      .ml-pm::after { content: ""; flex: 1; border-top: 1px solid currentColor; opacity: .25; }`,
  };
  const markBreaks = contents => {
    const doc = contents && contents.document; if (!doc || !doc.body || !doc.head) return;
    let st = doc.getElementById('ml-pagebreak-style');
    if (!st) { st = doc.createElement('style'); st.id = 'ml-pagebreak-style'; doc.head.appendChild(st); }
    const pn = rsPageNumbers();
    st.textContent = markStyles[pn === 'book' && isScroll() ? 'scroll' : pn];
    // a marker with nothing before it in the file (the chapter's first page) begins the first screen page as it is
    // a blank page (the next marker follows with nothing between) is given a pixel of height, or its page is skipped
    let before = false;
    const r = doc.createRange();
    const hasContent = () => !!r.toString().trim() || !!r.cloneContents().querySelector('img, svg, image, table, hr');
    const ms = [...doc.querySelectorAll(PAGE_MARKS)].filter(m => isFolio(markLabel(m)));
    ms.forEach((m, k) => {
      if (!before) { r.setStart(doc.body, 0); try { r.setEndBefore(m); before = k > 0 || hasContent(); } catch (_) {} }
      let blank = false;
      if (ms[k + 1]) { try { r.setStartAfter(m); r.setEndBefore(ms[k + 1]); blank = !hasContent(); } catch (_) {} }
      m.classList.add('ml-pm'); m.classList.toggle('ml-pb', before); m.classList.toggle('ml-blank', blank);
      const label = markLabel(m); m.setAttribute('data-ml-p', label); m.setAttribute('data-ml-cap', 'Page ' + label + (blank ? ' · blank page' : ''));
    });
  };
  rendition.hooks.content.register(markBreaks);
  rendition.hooks.content.register(contents => { try { contents.document.addEventListener('wheel', readerWheel, { passive: false }); } catch (_) {} });
  const runHead = h('div', { class: 'ep-head', hidden: true }, h('span', { class: 'ep-ch' }), h('span', { class: 'ep-au' }));
  const folioBox = h('div', { class: 'ep-folios', hidden: true });
  view.append(runHead, folioBox);
  const author = (d.displayAuthor || d.author || '').split(/\s*;\s*/)[0];
  // the last printed page before each file of the book (for a file whose first screen page has no marker at its top)
  const spineIdx = href => { try { const s = book.spine.get(href); return s ? s.index : -1; } catch (_) { return -1; } };
  const bookPages = ((book.navigation && book.navigation.pageList) || []).map(p => ({ label: String(p.label || p.pageLabel || p.page || '').trim(), si: spineIdx(String(p.href || '').split('#')[0]) })).filter(p => p.si >= 0);
  const carryInto = si => { let l = ''; for (const p of bookPages) if (p.si < si && isFolio(p.label)) l = p.label; return l; };
  const printedEl = h('span', { class: 'muted' });
  where.after(printedEl);
  // An EPUB made from the book's PDF (or given its printed pages): the page being read, as it looks in the PDF, a click away.
  let pageMap = null;
  const pdfBtn = h('button', { class: 'btn quiet rpdf', hidden: true, title: 'This page as it looks in the PDF (P)', onclick: () => pdfPeek() }, 'PDF page');
  printedEl.after(pdfBtn);
  api(`doc/${d.id}/pagemap`).then(m => {
    const mine = !m.epub || !d.fileName || m.epub.name === d.fileName || m.epub.rel === d.fileName || String(m.epub.rel || '').split('/').pop() === d.fileName;
    if (m && m.pdf && m.pdf.rel && Array.isArray(m.pages) && m.pages.some(p => p.pdfPage) && mine) { pageMap = m; pdfBtn.hidden = false; }
  }).catch(() => {});
  let peekPdf = null;
  const pdfPeek = async () => {
    if (!pageMap || document.querySelector('.pdfpeek')) return;
    let label = '';
    try { const st0 = (lastLoc && lastLoc.start) || {}, rg = st0.cfi ? rendition.getRange(st0.cfi) : null; label = rg ? pageLabelAt(rg.startContainer.ownerDocument, rg) : ''; } catch (_) {}
    const withPdf = pageMap.pages.filter(p => p.pdfPage);
    const at = withPdf.find(p => p.label === label) || withPdf[0];
    let n = at.pdfPage;
    const canvas = h('canvas'), info = h('span', { class: 'mono' }, '…');
    const body = h('div', { class: 'pdfpeek-body' }, canvas);
    const labelOf = k => { const p = withPdf.find(q => q.pdfPage === k); return p ? p.label : ''; };
    let doc = null, busy = 0;
    const draw = async () => {
      const mine = ++busy;
      info.textContent = `PDF page ${n}` + (labelOf(n) ? ` · printed page ${labelOf(n)}` : '') + (doc ? ` of ${doc.numPages}` : '');
      if (!doc) return;
      const page = await doc.getPage(n); if (mine !== busy) return;
      const vp0 = page.getViewport({ scale: 1 }), dpr = window.devicePixelRatio || 1;
      const fit = Math.min((body.clientWidth - 24) / vp0.width, (body.clientHeight - 24) / vp0.height);
      const vp = page.getViewport({ scale: fit * dpr });
      canvas.width = Math.round(vp.width); canvas.height = Math.round(vp.height); canvas.style.width = Math.round(vp.width / dpr) + 'px';
      const g = canvas.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, canvas.width, canvas.height);
      await page.render({ canvasContext: g, viewport: vp }).promise;
    };
    const go = k => { if (doc) { n = Math.max(1, Math.min(doc.numPages, k)); draw().catch(e => console.warn(e)); } };
    const close = () => { box.remove(); window.removeEventListener('keydown', keys, true); };
    // the place in the text where the PDF page shown begins
    const toText = () => {
      const p = withPdf.find(q => q.pdfPage === n) || withPdf.filter(q => q.pdfPage <= n).pop();
      close();
      if (!p || p === at || !p.href) return;
      const dir = String((book.path && book.path.directory) || '/').replace(/^\//, '');
      const href = dir && p.href.startsWith(dir) ? p.href.slice(dir.length) : p.href;
      rendition.display(href).catch(e => console.warn(e));
    };
    const keys = e => {
      if (e.key === 'Escape' || e.key === 'p' || e.key === 'P') { e.preventDefault(); e.stopImmediatePropagation(); close(); }
      else if (e.key === 'ArrowRight' || e.key === 'PageDown') { e.preventDefault(); e.stopImmediatePropagation(); go(n + 1); }
      else if (e.key === 'ArrowLeft' || e.key === 'PageUp') { e.preventDefault(); e.stopImmediatePropagation(); go(n - 1); }
    };
    const box = h('div', { class: 'pdfpeek' },
      h('div', { class: 'pdfpeek-bar' },
        h('button', { class: 'btn', title: 'Back to the text where you were (Esc)', onclick: close }, '← Back to the text'),
        h('button', { class: 'btn quiet', title: 'Previous PDF page (←)', onclick: () => go(n - 1) }, '‹'), info,
        h('button', { class: 'btn quiet', title: 'Next PDF page (→)', onclick: () => go(n + 1) }, '›'),
        h('span', { class: 'spacer' }),
        h('button', { class: 'btn quiet', title: 'Go on reading the text from the PDF page shown', onclick: toText }, 'Read from here in the text')),
      body);
    ctx.mainArea.append(box);
    window.addEventListener('keydown', keys, true);
    draw();
    try {
      if (!peekPdf) peekPdf = (async () => {
        const r = await fetch(`/api/doc/${d.id}/files?rel=${encodeURIComponent(pageMap.pdf.rel)}`, { credentials: 'same-origin' });
        if (!r.ok) throw new Error(`Could not fetch the PDF “${pageMap.pdf.name || pageMap.pdf.rel}” (${r.status}).`);
        pdfjsLib.GlobalWorkerOptions.workerSrc = 'lib/pdf.worker.min.js';
        return pdfjsLib.getDocument({ data: new Uint8Array(await r.arrayBuffer()) }).promise;
      })();
      doc = await peekPdf;
      if (document.body.contains(box)) draw();
    } catch (e) { peekPdf = null; info.textContent = e.message || String(e); }
  };
  ctx.pdfPeek = () => pdfPeek();
  const updateFolio = () => {
    // the printed page in the status line, whichever way the page numbers are shown
    try {
      const st0 = (lastLoc && lastLoc.start) || {}, c0 = (rendition.getContents() || [])[0];
      const rg = st0.cfi ? rendition.getRange(st0.cfi) : null;
      let pp = rg ? pageLabelAt(rg.startContainer.ownerDocument, rg) : '';
      if (!pp && c0) pp = carryInto(c0.sectionIndex);
      printedEl.textContent = pp && isFolio(pp) ? ' · printed page ' + pp : '';
    } catch (_) { printedEl.textContent = ''; }
    const on = !isScroll() && rsPageNumbers() === 'book';
    runHead.hidden = folioBox.hidden = !on;
    if (!on) return;
    const m = rendition.manager, lay = m && m.layout, c = m && m.container;
    const contents = (rendition.getContents() || [])[0];
    const doc = contents && contents.document;
    if (!lay || !c || !doc || !doc.body || !lay.delta) return;
    const div = lay.divisor > 1 ? lay.divisor : 1, period = lay.delta / div;
    const first = Math.round(c.scrollLeft / period);
    const st = (lastLoc && lastLoc.start) || {};
    // markers by screen page, and whether each stands at the top of its page
    const cs = contents.window.getComputedStyle(doc.body);
    const topRef = doc.body.getBoundingClientRect().top + (parseFloat(cs.paddingTop) || 0);
    const lh = parseFloat(cs.lineHeight) || parseFloat(cs.fontSize) * 1.4 || 24;
    const marks = [...doc.querySelectorAll(PAGE_MARKS)].map(el => ({ el, label: markLabel(el) })).filter(x => isFolio(x.label))
      .map(x => { const b = x.el.getBoundingClientRect(); return { label: x.label, col: Math.floor((b.left + 1) / period), top: b.top - topRef < lh * 0.8, blank: x.el.classList.contains('ml-blank') }; });
    // the chapter's first page: the file's first screen page, or the one after blank pages at its start
    let lead = 0; while (marks[lead] && marks[lead].blank && marks[lead].col === lead) lead++;
    const opening = lead && marks[lead] ? marks[lead].col : 0;
    const si = contents.sectionIndex != null ? contents.sectionIndex : spineIdx(st.href);
    const any = marks.length || bookPages.length;
    // the last screen page with something on it (a two-page view may end on an empty page)
    let lastCol = Infinity;
    try {
      const tw = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT); let n, lastText = null;
      while ((n = tw.nextNode())) if (n.nodeValue.trim()) lastText = n;
      const els = [...doc.body.querySelectorAll('img, svg, table, hr')], lastEl = els[els.length - 1];
      const rr = doc.createRange(); let x = -Infinity;
      if (lastText) { rr.selectNodeContents(lastText); const rs = rr.getClientRects(); if (rs.length) x = Math.max(x, rs[rs.length - 1].left); }
      if (lastEl) x = Math.max(x, lastEl.getBoundingClientRect().left);
      marks.forEach(m => { if (m.blank) x = Math.max(x, m.col * period); });
      if (x > -Infinity) lastCol = Math.floor((x + 1) / period);
    } catch (_) {}
    const folioOf = col => {
      if (!any || col > lastCol) return '';
      let carry = carryInto(si); marks.forEach(x => { if (x.col < col) carry = x.label; });
      const here = marks.filter(x => x.col === col);
      const start = here.length && here[0].top ? here[0].label : carry;
      const end = here.length ? here[here.length - 1].label : start;
      return start && end && start !== end ? `${start}–${end}` : (start || end);
    };
    clear(folioBox);
    for (let k = 0; k < div; k++) folioBox.append(h('span', { style: { left: ((k + 0.5) / div * 100) + '%' } }, folioOf(first + k)));
    const t = tocFor(st.href);
    // the chapter's name, as a printed head has it: "One :Putting It Mildly" → "Putting It Mildly"
    const NUM = /^(?:(?:chapter|kapittel|part|del)\s+)?(?:\d+|[ivxlc]+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|\w+teen|twenty(?:[\s-]\w+)?|thirty(?:[\s-]\w+)?)\s*[:.–—-]\s*(.+)$/i;
    const title = t ? t.title.replace(/\s+:\s*/g, ': ').trim() : (d.title || '');
    runHead.firstChild.textContent = (NUM.exec(title) || [null, title])[1];
    runHead.lastChild.textContent = author;
    // no running head on a chapter's first page or a blank page, as in print
    runHead.classList.toggle('opening', first <= opening || (div === 1 && marks.some(x => x.col === first && x.blank)));
  };
  let folioT = 0;
  const folioSoon = () => { clearTimeout(folioT); folioT = setTimeout(updateFolio, 220); };
  rendition.on('relocated', folioSoon);
  rendition.on('rendered', folioSoon);
  rsListeners.add(() => { (rendition.getContents() || []).forEach(markBreaks); folioSoon(); });
  if (typeof ResizeObserver !== 'undefined') new ResizeObserver(folioSoon).observe(view);

  // Selection → bar
  rendition.on('selected', (cfiRange, contents) => {
    const range = contents.range(cfiRange);
    const text = cleanSelected(range ? textWithoutMarks(range) : '');
    if (text.length < 2) return;
    const doc = contents.document;
    const href = contents.section ? contents.section.href : (lastLoc && lastLoc.start.href) || '';
    const total = bodyText(doc).length || 1;
    const progression = range ? offsetOf(doc, range.startContainer, range.startOffset) / total : 0;
    const label = range ? pageSpanAt(doc, range) : '';
    const t = tocFor(href);
    selectionBar(ctx, {
      text,
      pageRef: label || '',
      where: [t ? t.title : '', label ? (/[–-]/.test(label) ? 'pp. ' : 'p. ') + label : ''].filter(Boolean).join(' · '),
      loc: { href, progression, chapter: t ? t.title : '' },
      save: async extra => {
        extra = courseTags(ctx, extra);
        const r = await api(`doc/${d.id}/highlights`, { method: 'POST', json: Object.assign({ text, href, progression, cfi: cfiRange, pageLabel: label, chapter: t ? t.title : '' }, extra) });
        ctx.notes.push(r);
        painted.set(r.id, cfiRange);
        rendition.annotations.highlight(cfiRange, { id: r.id }, () => { const nn = ctx.notes.find(x => x.id === r.id); if (nn) editNote(nn, () => ctx.refreshNotes()); }, 'ml-hl', hlStyle(r.colorHex));
        return r;
      }
    }, cancelled => {
      try { contents.window.getSelection().removeAllRanges(); } catch (_) {}
      selectionBar(ctx, null);
      if (!cancelled) ctx.renderSide();
    });
  });
  rendition.on('keydown', e => readerKeys(e));

  ctx.pageCount = index && index.total ? index.total : 0;
  ctx.goToPage = async n => { try { await goTo(locatePos(n)); } catch (e) { fail(e); } };
  ctx.place = () => {
    const st = (lastLoc && lastLoc.start) || {};
    const disp = st.displayed || {};
    const res = resourceFor(st.href);
    const progression = disp.total ? Math.max(0, disp.page - 1) / disp.total : 0;
    const pos = res && disp.total ? res.first + Math.floor(progression * res.count) : (d.currentPage || 1);
    const t = tocFor(st.href);
    return { pos, chapter: t ? t.title : '', loc: { href: st.href || '', progression, chapter: t ? t.title : '' } };
  };
  rendition.hooks.content.register(contents => {
    const doc = contents.document; if (!doc) return;
    doc.addEventListener('contextmenu', e => {
      const fr = contents.window.frameElement;
      const r = fr ? fr.getBoundingClientRect() : { left: 0, top: 0 };
      const s = contents.window.getSelection();
      let inSel = false;
      if (s && !s.isCollapsed && ctx.sel) {
        for (let i = 0; i < s.rangeCount; i++) for (const q of s.getRangeAt(i).getClientRects()) if (e.clientX >= q.left - 2 && e.clientX <= q.right + 2 && e.clientY >= q.top - 2 && e.clientY <= q.bottom + 2) inSel = true;
      }
      e.preventDefault();
      openCtxMenu(r.left + e.clientX, r.top + e.clientY, readerContext(ctx, e, inSel));
    });
  });
  onContext(view, e => readerContext(ctx, e, false));

  let findCfi = null;   // the search match shown now
  // Where to start: a note, a chapter, the app's own position, or where this browser left off
  const target = async () => {
    const pos = +params.get('pos');
    const hrefParam = params.get('href');
    // a printed page (coming from the book's PDF): its page marker
    const pp = params.get('pp');
    if (pp) {
      const m = ctx.pageMap && (ctx.pageMap.pages || []).find(x => String(x.label) === pp && x.href);
      const [file, frag] = m ? m.href.split('#') : [];
      const sp = file && (book.spine.spineItems || []).find(x => x.href.split('/').pop() === file.split('/').pop());
      if (sp) return { href: sp.href + (frag ? '#' + frag : '') };
      const pl = ((book.navigation && book.navigation.pageList) || []).find(x => String(x.label || x.pageLabel || x.page || '').trim() === pp);
      if (pl && pl.href) return { href: pl.href };
    }
    if (hrefParam) { const r = resourceFor(hrefParam); const sh = r && spineHrefFor(r); return { href: sh || hrefParam, progression: 0 }; }
    if (pos) return locatePos(pos);
    const saved = localGet('ml.epubLoc.' + d.id, '');
    if (saved) return { cfi: saved };
    if (d.currentPage > 1) return locatePos(d.currentPage);
    return null;
  };
  async function goTo(t) {
    if (!t) return rendition.display();
    if (t.cfi) { try { return await rendition.display(t.cfi); } catch (_) { return rendition.display(); } }
    if (!t.href) return rendition.display();
    await rendition.display(t.href);
    if (t.progression > 0.02) {
      const loc = rendition.currentLocation();
      const total = loc && loc.start && loc.start.displayed ? loc.start.displayed.total : 0;
      const steps = Math.min(60, Math.floor(t.progression * total));
      for (let k = 0; k < steps; k++) await rendition.next();
    }
  }
  await goTo(await target());

  return {
    kind: 'epub',
    bigger: () => setFont(RS.fontSizeSp + 1),
    smaller: () => setFont(RS.fontSizeSp - 1),
    next: () => rendition.next(),
    prev: () => rendition.prev(),
    goToHit: async (hit, q, whole) => {
      const r = resourceFor(hit.href); const sh = (r && spineHrefFor(r)) || hit.href;
      try { await rendition.display(sh); } catch (_) { await goTo(locatePos(hit.loc)); }
      let ranges = [], contents = null;
      for (const c of (rendition.getContents() || [])) { const rs = findRangesIn(c.document, q, whole); if (rs.length) { ranges = rs; contents = c; break; } }
      if (!ranges.length) return;
      const range = ranges[Math.min(hit.occurrence || 0, ranges.length - 1)];
      let cfi; try { cfi = contents.cfiFromRange(range); } catch (_) { return; }
      if (findCfi) { try { rendition.annotations.remove(findCfi, 'highlight'); } catch (_) {} }
      findCfi = cfi;
      try { await rendition.display(cfi); } catch (_) {}
      try { rendition.annotations.highlight(cfi, {}, () => {}, 'ml-find', { fill: '#facc15', 'fill-opacity': '0.45', 'mix-blend-mode': 'multiply' }); } catch (_) {}
    },
    markFind: () => {},
    audioMark: async (sn, follow) => {
      if (audioCfi) { try { rendition.annotations.remove(audioCfi, 'underline'); } catch (_) {} audioCfi = null; }
      if (!sn) return;
      const name = String(sn.l.h || '').split('/').pop();
      const item = name ? (book.spine.spineItems || []).find(x => String(x.href || '').split('/').pop() === name) : null;
      const cur = lastLoc && lastLoc.start && String(lastLoc.start.href || '').split('/').pop();
      if (follow && item && cur !== name) { try { await rendition.display(item.href); } catch (_) {} }
      for (const c of (rendition.getContents() || [])) {
        const range = audioRangeIn(c.document, sn.x);
        if (!range) continue;
        let cfi; try { cfi = c.cfiFromRange(range); } catch (_) { continue; }
        audioCfi = cfi;
        try { rendition.annotations.underline(cfi, {}, null, 'ml-audio', { stroke: '#111', 'stroke-width': '2.5', 'stroke-opacity': '0.9' }); } catch (_) {}
        if (follow) { try { await rendition.display(cfi); } catch (_) {} }
        break;
      }
    },
    audioHere: () => { const st = (lastLoc && lastLoc.start) || {}; const disp = st.displayed || {}; return { href: String(st.href || '').split('/').pop(), progression: disp.total ? Math.max(0, disp.page - 1) / disp.total : 0 }; },
    clearFind: () => { if (findCfi) { try { rendition.annotations.remove(findCfi, 'highlight'); } catch (_) {} findCfi = null; } },
    place: () => {
      let printed = '';
      try { const st0 = (lastLoc && lastLoc.start) || {}, rg = st0.cfi ? rendition.getRange(st0.cfi) : null; printed = rg ? pageLabelAt(rg.startContainer.ownerDocument, rg) : ''; } catch (_) {}
      return { printed, pdfPage: 0 };
    },
    goToNote: async note => {
      let cfi = painted.get(note.id);
      const sh = note.file ? ctx.shared(note) : null;
      if (!cfi && sh) { const sp = (book.spine.spineItems || []).find(x => x.href.split('/').pop() === sh.file); if (sp) { await rendition.display(sp.href); await new Promise(r => setTimeout(r, 400)); cfi = painted.get(note.id); } if (!cfi) return; }
      if (!cfi) {
        await goTo(locatePos(note.pageNumber));
        // Drawn once its chapter is shown.
        await new Promise(r => setTimeout(r, 400));
        cfi = painted.get(note.id);
        if (!cfi) return;
      }
      await rendition.display(cfi);
      // Marked for a moment (a second mark over the highlight, taken away again).
      try {
        rendition.annotations.underline(cfi, { id: note.id }, null, 'ml-flash', { stroke: '#e65100', 'stroke-width': '3', 'stroke-opacity': '0.9' });
        setTimeout(() => { try { rendition.annotations.remove(cfi, 'underline'); } catch (_) {} }, 3200);
      } catch (_) {}
    },
    notesChanged: () => {
      painted.forEach((cfi) => { try { rendition.annotations.remove(cfi, 'highlight'); } catch (_) {} });
      painted.clear();
      (rendition.getContents() || []).forEach(c => paintIn(c));
    },
    destroy: () => { try { ro && ro.disconnect(); } catch (_) {} try { rendition.destroy(); } catch (_) {} try { book.destroy(); } catch (_) {} }
  };
}

// ------------------------------------------------------------------ start

(async function start() {
  try {
    const s = await api('session');
    state.device = s.device || '';
    if (!s.signedIn) return showLogin();
    if (tabsOn()) return showWorkspace(location.hash);
    route();
    setTimeout(() => { try { sessionStorage.removeItem('ml.reloadedFor'); } catch (_) {} }, 3000);
  } catch (e) {
    // A part of the page that did not arrive from the tablet (busy, or the connection dropped): load it again, once.
    if (e instanceof ReferenceError) {
      let tried = false; try { tried = sessionStorage.getItem('ml.reloadedFor') === location.href; sessionStorage.setItem('ml.reloadedFor', location.href); } catch (_) {}
      if (!tried) { location.reload(); return; }
    }
    clear(document.getElementById('app')).append(h('div', { class: 'login' }, h('div', { class: 'box' }, h('h1', null, 'Marginalia Lectoris'),
      h('p', null, e instanceof ReferenceError ? 'Part of the page did not load from the tablet (' + e.message + ').' : e.message),
      h('button', { class: 'btn', onclick: () => location.reload() }, 'Load again'))));
  }
})();
