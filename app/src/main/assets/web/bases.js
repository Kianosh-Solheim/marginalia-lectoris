/* Marginalia Lectoris — Obsidian bases, drawn in the app.
 *
 * A base (a ```base block in a note, or a .base file in Pages/) filters the vault's notes by their
 * properties and shows them as a table, cards or a list. The rows are the app's own notes in the vault
 * (people, concepts, freehand notes, books and articles, passage notes, courses and lectures), read by
 * the tablet with their front matter (VaultIndex.kt, /api/knowledge/vault). The base text is never
 * changed here: views are edited in Obsidian.
 *
 * Supported: views of type table, cards and list; filters (and / or / not, and expressions with
 * file.name, file.folder, file.path, file.tags, file.mtime, file.hasTag(), file.inFolder(),
 * file.hasProperty(), note["…"] and bare property names, this, link(), list(), contains(),
 * containsAny(), containsAll(), isEmpty(), startsWith(), endsWith(), ==, !=, <, >, &&, ||, !);
 * order, sort, groupBy, limit, columnSize and properties.displayName.
 */

// ------------------------------------------------------------------ YAML (the part bases use)

function baseYaml(text) {
  const lines = [];
  String(text || '').replace(/\r\n?/g, '\n').split('\n').forEach(raw => {
    if (!raw.trim() || /^\s*#/.test(raw)) return;
    let ind = raw.match(/^ */)[0].length, t = raw.slice(ind).replace(/\s+$/, '');
    // "- key: value" → "-" and "key: value" one level in, so the item's map continues on the next lines.
    while (t && /^-(\s|$)/.test(t)) {
      lines.push({ ind, t: '-' });
      const rest = t.slice(1).replace(/^\s+/, '');
      ind += t.length - rest.length; t = rest;
    }
    if (t) lines.push({ ind, t });
  });
  const isKey = t => !/^['"]/.test(t) && /^([^:]+?):(\s|$)/.test(t);
  const scalar = v => {
    v = v.trim();
    if (v === '' || v === '~' || v === 'null') return null;
    if (v === '[]') return []; if (v === '{}') return {};
    if (/^'.*'$/.test(v)) return v.slice(1, -1).replace(/''/g, "'");
    if (/^".*"$/.test(v)) { try { return JSON.parse(v); } catch (_) { return v.slice(1, -1); } }
    if (/^\[.*\]$/.test(v)) return v.slice(1, -1).split(',').map(x => scalar(x)).filter(x => x !== null);
    if (v === 'true') return true; if (v === 'false') return false;
    if (/^-?\d+(\.\d+)?$/.test(v)) return +v;
    return v;
  };
  const node = (i, ind) => {
    const L = lines[i];
    if (!L) return [null, i];
    if (L.t === '-') {
      const arr = [];
      while (lines[i] && lines[i].ind === ind && lines[i].t === '-') {
        i++;
        if (lines[i] && lines[i].ind > ind) { const [v, j] = node(i, lines[i].ind); arr.push(v); i = j; } else arr.push(null);
      }
      return [arr, i];
    }
    if (isKey(L.t)) {
      const obj = {};
      while (lines[i] && lines[i].ind === ind && isKey(lines[i].t)) {
        const m = lines[i].t.match(/^([^:]+?):(\s|$)(.*)$/), key = scalar(m[1]), rest = m[3];
        i++;
        if (rest.trim()) obj[key] = scalar(rest);
        else if (lines[i] && (lines[i].ind > ind || (lines[i].ind === ind && lines[i].t === '-'))) { const [v, j] = node(i, lines[i].ind); obj[key] = v; i = j; }
        else obj[key] = null;
      }
      return [obj, i];
    }
    return [scalar(L.t), i + 1];
  };
  return lines.length ? node(0, lines[0].ind)[0] : null;
}

// ------------------------------------------------------------------ values

const BLink = function (target, alias) { this.target = String(target || ''); this.alias = alias || ''; };
const BFile = function (row) { this.row = row; };
/** The note a link or a link-like text points at: "Folder/Note#Heading|Alias" → "note". */
const bLinkKey = s => String(s || '').replace(/^\[\[|\]\]$/g, '').split('|')[0].split('#')[0].split('/').pop().replace(/\.md$/i, '').trim().toLowerCase();
const bLooksLink = s => typeof s === 'string' && /^\[\[.*\]\]$/.test(s.trim());
function bKey(v) {
  if (v instanceof BFile) return v.row ? String(v.row.name).toLowerCase() : '';
  if (v instanceof BLink) return bLinkKey(v.target);
  return bLinkKey(v);
}
function bEq(a, b) {
  if (a == null || b == null) return a == b;
  if (Array.isArray(a) && !Array.isArray(b)) return a.length === 1 && bEq(a[0], b);
  if (a instanceof BFile || a instanceof BLink || b instanceof BFile || b instanceof BLink || bLooksLink(a) || bLooksLink(b)) return bKey(a) === bKey(b);
  if (typeof a === 'number' || typeof b === 'number') return +a === +b;
  return String(a) === String(b);
}
const bList = v => v == null ? [] : Array.isArray(v) ? v : (v === '[]' ? [] : [v]);
function bPropOf(row, name) {
  if (!row) return null;
  const p = row.props || {};
  if (name in p) return p[name] === '[]' ? [] : p[name];
  const k = Object.keys(p).find(x => x.toLowerCase() === String(name).toLowerCase());
  return k ? (p[k] === '[]' ? [] : p[k]) : null;
}
function bFileMember(row, m) {
  if (!row) return null;
  switch (m) {
    case 'name': case 'basename': return row.name;
    case 'path': return row.path + '.md';
    case 'folder': return row.folder;
    case 'ext': return 'md';
    case 'tags': return (row.tags || []).map(t => String(t).replace(/^#/, ''));
    case 'mtime': case 'ctime': return row.mtime || 0;
    case 'properties': return row.props || {};
    case 'file': return new BFile(row);
  }
  return undefined;
}

// ------------------------------------------------------------------ expressions

function bTokens(s) {
  const out = []; let i = 0;
  while (i < s.length) {
    const c = s[i];
    if (/\s/.test(c)) { i++; continue; }
    if (c === '"' || c === "'") {
      let j = i + 1, v = '';
      while (j < s.length && s[j] !== c) { if (s[j] === '\\' && j + 1 < s.length) { v += s[j + 1]; j += 2; } else v += s[j++]; }
      if (j >= s.length) throw new Error('A quote is not closed');
      out.push({ t: 'str', v }); i = j + 1; continue;
    }
    const two = s.slice(i, i + 2);
    if (['==', '!=', '>=', '<=', '&&', '||'].includes(two)) { out.push({ t: 'op', v: two }); i += 2; continue; }
    if ('()[],.!<>+-*/%'.includes(c)) { out.push({ t: 'op', v: c }); i++; continue; }
    const num = s.slice(i).match(/^\d+(\.\d+)?/);
    if (num) { out.push({ t: 'num', v: +num[0] }); i += num[0].length; continue; }
    const id = s.slice(i).match(/^[\p{L}_$][\p{L}\p{N}_$]*/u);
    if (id) { out.push({ t: 'id', v: id[0] }); i += id[0].length; continue; }
    throw new Error(`Unexpected “${c}”`);
  }
  return out;
}

/** Parses one filter expression into a function (row, thisRow) → value. Throws on what it cannot read. */
function bCompile(src) {
  const T = bTokens(String(src)); let p = 0;
  const peek = v => T[p] && T[p].t === 'op' && T[p].v === v;
  const take = v => { if (!peek(v)) throw new Error(`Expected “${v}”`); p++; };
  const args = () => { const a = []; take('('); if (!peek(')')) { a.push(or()); while (peek(',')) { p++; a.push(or()); } } take(')'); return a; };
  const or = () => { let l = and(); while (peek('||')) { p++; const a = l, b = and(); l = (r, t) => bTruthy(a(r, t)) || bTruthy(b(r, t)); } return l; };
  const and = () => { let l = not(); while (peek('&&')) { p++; const a = l, b = not(); l = (r, t) => bTruthy(a(r, t)) && bTruthy(b(r, t)); } return l; };
  const not = () => { if (peek('!')) { p++; const a = not(); return (r, t) => !bTruthy(a(r, t)); } return cmp(); };
  const cmp = () => {
    const l = add();
    const op = T[p] && T[p].t === 'op' && ['==', '!=', '>', '<', '>=', '<='].includes(T[p].v) ? T[p++].v : null;
    if (!op) return l;
    const r = add();
    return (row, t) => {
      const a = l(row, t), b = r(row, t);
      if (op === '==') return bEq(a, b); if (op === '!=') return !bEq(a, b);
      const x = typeof a === 'number' || typeof b === 'number' ? +a : String(a ?? ''), y = typeof a === 'number' || typeof b === 'number' ? +b : String(b ?? '');
      return op === '>' ? x > y : op === '<' ? x < y : op === '>=' ? x >= y : x <= y;
    };
  };
  const add = () => {
    let l = post();
    while (peek('+') || peek('-')) { const op = T[p++].v, a = l, b = post(); l = (r, t) => { const x = a(r, t), y = b(r, t); return op === '+' ? (typeof x === 'number' && typeof y === 'number' ? x + y : String(x ?? '') + String(y ?? '')) : +x - +y; }; }
    return l;
  };
  const post = () => {
    let l = prim();
    for (;;) {
      if (peek('.')) {
        p++; const tk = T[p++]; if (!tk || tk.t !== 'id') throw new Error('Expected a name after “.”');
        const name = tk.v, obj = l;
        if (peek('(')) { const as = args(); l = (r, t) => bMethod(obj(r, t), name, as.map(f => f(r, t))); }
        else l = (r, t) => bMember(obj(r, t), name);
      } else if (peek('[')) {
        p++; const k = or(); take(']'); const obj = l;
        l = (r, t) => { const o = obj(r, t), key = k(r, t); return o && o.__note ? bPropOf(o.__note, key) : Array.isArray(o) ? o.at(+key) : o && typeof o === 'object' ? o[key] : null; };
      } else return l;
    }
  };
  const prim = () => {
    const tk = T[p++]; if (!tk) throw new Error('The expression ends too soon');
    if (tk.t === 'str' || tk.t === 'num') return () => tk.v;
    if (tk.t === 'op' && tk.v === '(') { const e = or(); take(')'); return e; }
    if (tk.t === 'op' && tk.v === '-') { const e = prim(); return (r, t) => -e(r, t); }
    if (tk.t === 'op' && tk.v === '[') { const items = []; if (!peek(']')) { items.push(or()); while (peek(',')) { p++; items.push(or()); } } take(']'); return (r, t) => items.map(f => f(r, t)); }
    if (tk.t !== 'id') throw new Error(`Unexpected “${tk.v}”`);
    const id = tk.v;
    if (peek('(')) { const as = args(); return (r, t) => bFunc(id, as.map(f => f(r, t))); }
    if (id === 'true') return () => true; if (id === 'false') return () => false; if (id === 'null') return () => null;
    if (id === 'file') return r => new BFile(r);
    if (id === 'this') return (r, t) => t ? new BFile(t) : null;
    if (id === 'note') return r => ({ __note: r });
    if (id === 'formula') throw new Error('Formulas are not drawn in the app yet');
    return r => bPropOf(r, id);
  };
  const f = or();
  if (p < T.length) throw new Error(`Unexpected “${T[p].v}”`);
  return f;
}
function bTruthy(v) { return Array.isArray(v) ? v.length > 0 : !!v; }
function bMember(o, name) {
  if (o instanceof BFile) { const v = bFileMember(o.row, name); if (v !== undefined) return v; return null; }
  if (o && o.__note) return bPropOf(o.__note, name);
  if (name === 'length') return Array.isArray(o) || typeof o === 'string' ? o.length : 0;
  if (o && typeof o === 'object' && !(o instanceof BLink)) return o[name] ?? null;
  return null;
}
function bFunc(id, a) {
  switch (id) {
    case 'link': return new BLink(a[0] instanceof BFile ? (a[0].row ? a[0].row.name : '') : a[0], a[1]);
    case 'list': return bList(a[0]);
    case 'if': return bTruthy(a[0]) ? a[1] : a[2];
    case 'number': return +a[0];
    case 'now': return Date.now();
    case 'today': { const d = new Date(); d.setHours(0, 0, 0, 0); return d.getTime(); }
    case 'date': return Date.parse(a[0]) || null;
    case 'max': return Math.max(...a.map(Number)); case 'min': return Math.min(...a.map(Number));
  }
  throw new Error(`The function ${id}() is not drawn in the app yet`);
}
function bMethod(o, name, a) {
  if (o instanceof BFile) {
    const row = o.row, tags = (row && row.tags || []).map(t => String(t).replace(/^#/, '').toLowerCase());
    switch (name) {
      case 'hasTag': return a.some(x => { const k = String(x).replace(/^#/, '').toLowerCase(); return tags.some(t => t === k || t.startsWith(k + '/')); });
      case 'inFolder': return a.some(x => { const f = String(x).replace(/^\/|\/$/g, '').toLowerCase(), have = String(row && row.folder || '').toLowerCase(); return have === f || have.startsWith(f + '/') || have.endsWith('/' + f) || have.includes('/' + f + '/'); });
      case 'hasProperty': return bPropOf(row, a[0]) != null;
      case 'asLink': return new BLink(row ? row.name : '');
      case 'hasLink': return false;
    }
    throw new Error(`file.${name}() is not drawn in the app yet`);
  }
  if (Array.isArray(o) || (o != null && name.startsWith('contains') && typeof o !== 'string')) {
    const arr = bList(o);
    switch (name) {
      case 'contains': return arr.some(x => bEq(x, a[0]));
      case 'containsAny': return a.some(y => arr.some(x => bEq(x, y)));
      case 'containsAll': return a.every(y => arr.some(x => bEq(x, y)));
      case 'isEmpty': return arr.length === 0;
      case 'join': return arr.map(bText).join(a[0] ?? ', ');
      case 'unique': return [...new Set(arr)];
    }
  }
  if (o == null) return name === 'isEmpty' ? true : false;
  const s = String(o instanceof BLink ? o.target : o);
  switch (name) {
    case 'contains': return bLooksLink(a[0]) || a[0] instanceof BLink || a[0] instanceof BFile ? bEq(o, a[0]) : s.includes(String(a[0]));
    case 'containsAny': return a.some(y => y instanceof BLink || y instanceof BFile ? bEq(o, y) : s.includes(String(y)));
    case 'containsAll': return a.every(y => y instanceof BLink || y instanceof BFile ? bEq(o, y) : s.includes(String(y)));
    case 'startsWith': return s.startsWith(String(a[0]));
    case 'endsWith': return s.endsWith(String(a[0]));
    case 'isEmpty': return !s;
    case 'lower': return s.toLowerCase();
    case 'upper': return s.toUpperCase();
    case 'trim': return s.trim();
    case 'toString': return s;
    case 'linksTo': return bEq(o, a[0]);
  }
  throw new Error(`.${name}() is not drawn in the app yet`);
}
function bText(v) {
  if (v == null) return '';
  if (Array.isArray(v)) return v.map(bText).filter(Boolean).join(', ');
  if (v instanceof BLink) return v.alias || v.target.split('|').pop().split('/').pop();
  if (v instanceof BFile) return v.row ? v.row.name : '';
  return String(v).replace(/^\[\[|\]\]$/g, '').split('|').pop();
}

/** Filters ({and: […]}, {or: […]}, {not: […]} or an expression) → a test (row, thisRow) → boolean. */
function bFilter(f) {
  if (f == null) return () => true;
  if (typeof f === 'string') { const e = bCompile(f); return (r, t) => bTruthy(e(r, t)); }
  if (typeof f === 'object' && !Array.isArray(f)) {
    if (Array.isArray(f.and)) { const fs = f.and.map(bFilter); return (r, t) => fs.every(x => x(r, t)); }
    if (Array.isArray(f.or)) { const fs = f.or.map(bFilter); return (r, t) => fs.some(x => x(r, t)); }
    if (Array.isArray(f.not)) { const fs = f.not.map(bFilter); return (r, t) => !fs.some(x => x(r, t)); }
  }
  throw new Error('This filter is not drawn in the app yet');
}

/** A property's value on a row: "file.name", "note.Author(s)", "Author(s)". */
function bValue(row, prop) {
  const s = String(prop);
  if (s.startsWith('file.')) { const v = bFileMember(row, s.slice(5)); return v === undefined ? null : v; }
  if (s.startsWith('formula.')) return null;
  return bPropOf(row, s.startsWith('note.') ? s.slice(5) : s);
}
function bLabel(base, prop) {
  const p = (base && base.properties) || {}, s = String(prop);
  const d = p[s] || p['note.' + s] || p[s.replace(/^note\./, '')];
  if (d && d.displayName) return d.displayName;
  return s === 'file.name' ? 'Name' : s.replace(/^(note|file)\./, '');
}

// ------------------------------------------------------------------ the rows

let vaultIdx = null;   // { rows, pages, at }
async function loadVaultIndex(force) {
  if (vaultIdx && !force && Date.now() - vaultIdx.at < 60_000) return vaultIdx;
  const r = await api('knowledge/vault');
  vaultIdx = { rows: r.rows || [], pages: r.pages || {}, at: Date.now() };
  return vaultIdx;
}

/** Where a row opens in the app (or null). */
function bHref(row) {
  if (!row) return null;
  if (row.note) return `#/notes/n/${row.note}`;
  if (row.doc) return `#/notes/b/${row.doc}`;
  const top = String(row.folder || '').split('/')[0];
  if (top === 'Authors') return `#/notes/p/${encodeURIComponent(row.name)}`;
  if (top === 'Concepts') return `#/notes/k/${encodeURIComponent(row.name)}`;
  if (top === 'Notes') return `#/notes/f/${encodeURIComponent(row.name)}`;
  const course = bPropOf(row, 'marginalia-course'), moc = bPropOf(row, 'marginalia-moc');
  if (course) return `#/course/${encodeURIComponent(course)}`;
  if (moc && typeof courses !== 'undefined' && courses && courses.data) {
    let out = null;
    (courses.data.programmes || []).forEach(p => (p.semesters || []).forEach(s => (s.courses || []).forEach(c => (c.sessions || []).forEach(x => {
      if (x.id === moc) out = `#/course/${encodeURIComponent(c.id)}/session/${encodeURIComponent(x.id)}`; }))));
    if (out) return out;
  }
  return null;
}

/** The row of the note a base sits in: by passage id, book id, or name (and folder). */
function bThisRow(match) {
  if (!vaultIdx || !match) return null;
  return vaultIdx.rows.find(r => (match.note && r.note === match.note) || (match.doc && r.doc === match.doc && !r.note) ||
    (match.name && r.name.toLowerCase() === String(match.name).toLowerCase() && (!match.folder || String(r.folder).split('/')[0] === match.folder))) || null;
}

/** The rows a view shows, filtered, sorted and grouped: { groups: [{ key, rows }], total }. */
function bRun(base, view, rows, thisRow) {
  const test = bFilter(base.filters), vtest = bFilter(view.filters);
  let out = rows.filter(r => r !== thisRow && test(r, thisRow) && vtest(r, thisRow));
  const sorts = bList(view.sort).filter(s => s && s.property);
  if (sorts.length) out = out.slice().sort((a, b) => {
    for (const s of sorts) {
      const x = bValue(a, s.property), y = bValue(b, s.property), dir = String(s.direction || 'ASC').toUpperCase() === 'DESC' ? -1 : 1;
      const xa = x == null || x === '' ? null : bText(x), ya = y == null || y === '' ? null : bText(y);
      if (xa === ya) continue; if (xa == null) return 1; if (ya == null) return -1;
      const nx = +xa, ny = +ya, c = !isNaN(nx) && !isNaN(ny) ? nx - ny : xa.localeCompare(ya, undefined, { numeric: true, sensitivity: 'base' });
      if (c) return c * dir;
    }
    return 0;
  });
  if (view.limit) out = out.slice(0, +view.limit);
  const total = out.length;
  if (view.groupBy && view.groupBy.property) {
    const m = new Map(), dir = String(view.groupBy.direction || 'ASC').toUpperCase() === 'DESC' ? -1 : 1;
    out.forEach(r => { const k = bText(bValue(r, view.groupBy.property)) || '—'; if (!m.has(k)) m.set(k, []); m.get(k).push(r); });
    return { groups: [...m.entries()].sort((a, b) => a[0].localeCompare(b[0], undefined, { numeric: true }) * dir).map(([key, rows]) => ({ key, rows })), total };
  }
  return { groups: [{ key: null, rows: out }], total };
}

// ------------------------------------------------------------------ drawing

/** One cell: links and link-like texts clickable (to the note in the app, when it is one). */
function bCell(v, go) {
  const items = bList(v).filter(x => x != null && x !== '');
  if (!items.length) return '';
  return items.map((x, i) => {
    const text = bText(x), key = bKey(x);
    const target = (x instanceof BLink || bLooksLink(x) || (typeof x === 'string' && /[|/]/.test(x))) && vaultIdx ? vaultIdx.rows.find(r => r.name.toLowerCase() === key) : null;
    const href = target && bHref(target);
    const el = href ? h('a', { class: 'nlink', href, onclick: e => { e.preventDefault(); go(href); } }, text)
      : typeof x === 'number' && x > 1e11 ? new Date(x).toISOString().slice(0, 10) : text;
    return i ? [', ', el] : el;
  });
}
function bNameEl(row, go) {
  const href = bHref(row);
  const label = row.doc && !row.note ? (bPropOf(row, 'book-title') || row.name) : row.name;
  return href ? h('a', { class: 'nlink', href, onclick: e => { e.preventDefault(); go(href); } }, label) : h('span', null, label);
}

/**
 * A base, drawn: tabs for its views, then the chosen view as a table, cards or a list.
 * opts: { go, thisMatch, cards(row) → element (the page's own card), filter(row) → boolean (a search box), remember (key) }
 */
function drawBase(text, opts) {
  const box = h('div', { class: 'bbase' });
  const go = opts.go || (href => { location.hash = href; });
  const fail = msg => put2(box, h('div', { class: 'muted bbaseerr' }, msg));
  let base;
  try { base = typeof text === 'string' ? baseYaml(text) : text; } catch (e) { fail('This base could not be read: ' + e.message); return box; }
  const views = bList(base && base.views).filter(v => v && typeof v === 'object');
  if (!views.length) { fail('This base has no views.'); return box; }
  const key = opts.remember ? 'ml.base.' + opts.remember : null;
  let cur = Math.min(views.length - 1, +(key && localStorage.getItem(key)) || 0);
  const tabs = h('div', { class: 'bbasetabs' }), body = h('div', { class: 'bbasebody' });
  const draw = () => {
    while (tabs.firstChild) tabs.removeChild(tabs.firstChild);
    if (views.length > 1) views.forEach((v, i) => tabs.append(h('button', { class: 'bbasetab' + (i === cur ? ' on' : ''), onclick: () => { cur = i; if (key) localStorage.setItem(key, i); draw(); } }, v.name || v.type || 'View ' + (i + 1))));
    while (body.firstChild) body.removeChild(body.firstChild);
    body.append(h('div', { class: 'muted' }, 'Loading…'));
    loadVaultIndex().then(ix => {
      while (body.firstChild) body.removeChild(body.firstChild);
      const v = views[cur], thisRow = bThisRow(opts.thisMatch);
      let res;
      try { res = bRun(base, v, ix.rows, thisRow); } catch (e) { body.append(h('div', { class: 'muted bbaseerr' }, (e.message || String(e)) + '. Open it in Obsidian to see this view.')); return; }
      const order = bList(v.order).length ? bList(v.order) : ['file.name'];
      const keep = r => !opts.filter || opts.filter(r);
      const groups = res.groups.map(g => ({ key: g.key, rows: g.rows.filter(keep) })).filter(g => g.rows.length);
      const shown = groups.reduce((k, g) => k + g.rows.length, 0);
      if (!shown) { body.append(h('div', { class: 'muted' }, res.total ? 'None match.' : 'Nothing here yet.')); return; }
      groups.forEach(g => {
        if (g.key != null) body.append(h('div', { class: 'label bbasegroup' }, `${g.key} · ${g.rows.length}`));
        const type = String(v.type || 'table');
        if (type === 'cards' || type === 'list') {
          const wrap = h('div', { class: type === 'cards' ? (opts.cards ? 'kpeople' : 'bcards') : 'blist' });
          g.rows.slice(0, 800).forEach(r => {
            if (opts.cards && type === 'cards') { wrap.append(opts.cards(r)); return; }
            const rest = order.filter(p => p !== 'file.name' && p !== 'note.book-title' && p !== 'book-title').map(p => bText(bValue(r, p))).filter(Boolean).join(' · ');
            const docId = r.doc && notesCache && notesCache.docs[r.doc] ? r.doc : null;
            wrap.append(type === 'cards'
              ? h('div', { class: 'bcard' }, docId ? h('img', { src: coverUrl(notesCache.docs[docId]), alt: '', loading: 'lazy' }) : null, h('div', { class: 'bcardname' }, bNameEl(r, go)), rest ? h('div', { class: 'muted bcardrest' }, rest) : null)
              : h('div', { class: 'nvitem' }, bNameEl(r, go), rest ? h('span', { class: 'muted' }, ' · ' + rest) : null));
          });
          body.append(wrap);
        } else {
          const sizes = v.columnSize || {};
          const table = h('table', { class: 'btable' },
            h('thead', null, h('tr', null, order.map(p => h('th', { style: sizes[p] || sizes['note.' + p] ? { width: (sizes[p] || sizes['note.' + p]) + 'px' } : null }, bLabel(base, p))))),
            h('tbody', null, g.rows.slice(0, 800).map(r => h('tr', null, order.map(p => h('td', null, p === 'file.name' ? bNameEl(r, go) : bCell(bValue(r, p), go)))))));
          body.append(h('div', { class: 'btablewrap' }, table));
        }
      });
      if (shown > 800) body.append(h('div', { class: 'muted' }, `Showing the first 800 of ${shown}.`));
    }).catch(e => { while (body.firstChild) body.removeChild(body.firstChild); body.append(h('div', { class: 'muted bbaseerr' }, 'The notes could not be read: ' + (e.message || e))); });
  };
  box.append(tabs, body);
  draw();
  return box;
}
function put2(el, ...k) { k.forEach(x => el.append(x)); return el; }
