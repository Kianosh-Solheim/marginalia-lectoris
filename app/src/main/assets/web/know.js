/* Marginalia Lectoris — people, concepts and freehand notes in the notes view.
 *
 * They are Markdown files on the tablet, beside the Books and Articles folders:
 *   Authors/<Full Name>.md   one per person (every author gets one; so can anyone you read about)
 *   Concepts/<Concept>.md    one per idea
 *   Notes/<Title>.md         freehand notes, which can later become a person or a concept
 * Each has its details in the front matter, your own writing, and (persons and concepts) an
 * embedded Obsidian base that lists the works and the passages linked to it. Passages are linked
 * with "Add to…" on a note or a selection.
 *
 * Routes (inside the notes view): #/notes/p/<name> a person, #/notes/k/<name> a concept,
 * #/notes/f/<name> a freehand note, #/notes/people, #/notes/concepts, #/notes/free (the lists),
 * #/notes/graph (the graph of everything).
 */

const KIND_OF_ROUTE = { p: 'person', k: 'concept', f: 'note' };
const ROUTE_OF_KIND = { person: 'p', concept: 'k', note: 'f' };
const KNOW_ROUTES = new Set(['p', 'k', 'f', 'people', 'concepts', 'free', 'graph', 'canvases', 'v']);
const KIND_LABEL = { person: 'Person', concept: 'Concept', note: 'Freehand note' };
const KIND_LIST = { person: 'People', concept: 'Concepts', note: 'Freehand notes' };
const KIND_INDEX = { person: 'people', concept: 'concepts', note: 'free' };

/** el.append, with lists of children flattened and empty ones left out. */
const put = (el, ...kids) => { el.append(...kids.flat(Infinity).filter(x => x != null && x !== false)); return el; };
const kkey = s => norm(String(s || '')).replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
const kHref = e => `#/notes/${ROUTE_OF_KIND[e.kind]}/${encodeURIComponent(e.name)}`;
const kPath = e => `knowledge/${e.kind}/${encodeURIComponent(e.name)}`;
const kList = (e, f) => { const v = e.fields[f]; return Array.isArray(v) ? v.filter(Boolean) : v ? [v] : []; };
const kStr = (e, f) => { const v = e.fields[f]; return Array.isArray(v) ? v.join(', ') : (v || ''); };
const kNames = e => [e.name].concat(kList(e, 'aliases'));
const kPhotoUrl = e => e.photoUrl || (e.photo ? `/api/${kPath(e)}/photo?v=${e.photo}` : '');
const linkName = v => String(v || '').replace(/^\[\[|\]\]$/g, '').split('|')[0].trim();

// ------------------------------------------------------------------ the data

let knowData = null;   // { entries, links: { highlightId: { people, concepts } }, authors: { docId: [names] }, find, … }

function indexKnow(r) {
  const entries = (r.entries || []).map(e => Object.assign(e, { fields: e.fields || {} }));
  const byName = new Map();
  entries.forEach(e => kNames(e).forEach(n => { const k = e.kind + ':' + kkey(n); if (!byName.has(k)) byName.set(k, e); }));
  const K = { entries, links: r.links || {}, authors: r.authors || {}, folders: r.folders || {} };
  /** The note [name] stands for: of [kind] when given, otherwise a person, a concept or a freehand note. */
  K.find = (name, kind) => {
    const k = kkey(linkName(name)); if (!k) return null;
    for (const kd of kind ? [kind] : ['person', 'concept', 'note']) { const e = byName.get(kd + ':' + k); if (e) return e; }
    return null;
  };
  K.of = kind => entries.filter(e => e.kind === kind);
  K.linksOf = id => K.links[id] || { people: [], concepts: [] };
  /** Highlights linked to [e] (a person or a concept). */
  K.passages = e => {
    const f = e.kind === 'person' ? 'people' : 'concepts', keys = new Set(kNames(e).map(kkey));
    return (notesCache ? notesCache.list : []).filter(n => ((K.links[n.id] || {})[f] || []).some(x => keys.has(kkey(x))));
  };
  /** Books and articles [e] wrote (by the author names their notes link to). */
  K.works = e => {
    const keys = new Set(kNames(e).map(kkey));
    return Object.values(notesCache ? notesCache.docs : {}).filter(d => (K.authors[d.id] || []).some(a => keys.has(kkey(a))));
  };
  /** The person notes of a book's authors (or the names, when there is no note). */
  K.authorsOf = d => (K.authors[d.id] || []).map(a => K.find(a, 'person') || { name: a, missing: true });
  /** Highlights and entries that link to [e] with [[…]] in their text. */
  K.mentions = e => {
    const keys = new Set(kNames(e).map(kkey)), has = t => [...String(t || '').matchAll(NOTE_LINK)].some(m => keys.has(kkey(linkTarget(m[1]))));
    return { notes: (notesCache ? notesCache.list : []).filter(n => has(n.userNotes)), entries: entries.filter(x => x !== e && has(x.writing)) };
  };
  return K;
}
async function loadKnow() {
  try { knowData = indexKnow(await api('knowledge')); } catch (e) { if (!knowData) knowData = indexKnow({}); throw e; }
  return knowData;
}
async function ensureKnow() { return knowData || loadKnow(); }
function knowReplace(e) {
  if (!knowData) return;
  const list = knowData.entries.filter(x => !(x.kind === e.kind && x.name === e.name));
  knowData = indexKnow({ entries: list.concat([e]), links: knowData.links, authors: knowData.authors, folders: knowData.folders });
}

// ------------------------------------------------------------------ small pieces

/** A round photo, or the initials in a circle when there is none. */
function kAvatar(e, size, onclick) {
  const url = e && kPhotoUrl(e);
  const initials = String(e ? (e.fields && (e.fields['first-name'] || '') ? (e.fields['first-name'][0] || '') + ((e.fields['last-name'] || '')[0] || '') : e.name.split(/\s+/).map(w => w[0]).filter(Boolean).slice(0, 2).join('')) : '?').toUpperCase();
  const box = h('span', { class: 'kav' + (onclick ? ' click' : ''), style: { width: size + 'px', height: size + 'px', fontSize: Math.round(size * .36) + 'px' }, onclick, title: onclick ? 'Change the photo' : null }, initials);
  if (url) { const img = h('img', { src: url, alt: '', loading: 'lazy', draggable: 'false' }); img.addEventListener('error', () => img.remove()); put(box, img); }
  return box;
}
const kLinkEl = (e, go, text) => h('a', { class: 'nlink', href: kHref(e), onclick: ev => { ev.preventDefault(); go(kHref(e)); } }, text || e.name);
/** "1906–1975", "b. 1949", "" */
function kLife(e) {
  const b = kStr(e, 'born'), d = kStr(e, 'died');
  return b && d ? `${b}–${d}` : b ? `b. ${b}` : d ? `d. ${d}` : '';
}
function sortName(e) { return kkey((e.fields && e.fields['last-name']) || e.name.split(/\s+/).pop()) + ' ' + kkey(e.name); }

/** One run of text with [[links]] to notes, people, concepts and freehand notes made clickable. */
function knowInline(text, go) {
  const out = []; let last = 0; const s = String(text || '');
  for (const m of s.matchAll(NOTE_LINK)) {
    if (m.index > last) out.push(s.slice(last, m.index));
    const name = linkTarget(m[1]) || m[1];
    const shown = m[2] || m[1], e = knowData && knowData.find(name), n = !e && vault && vault.idx ? vault.idx.resolve(name, null) : null;
    out.push(e ? kLinkEl(e, go, shown) : n ? h('a', { class: 'nlink', href: `#/notes/n/${n.id}`, onclick: ev => { ev.preventDefault(); go(`#/notes/n/${n.id}`); } }, shown)
      : h('span', { class: 'nlink missing', title: 'Nothing has this title (yet)' }, shown));
    last = m.index + m[0].length;
  }
  if (last < s.length) out.push(s.slice(last));
  return out;
}
/** Text shown the way Obsidian shows it (callouts, embeds, code), with its links made clickable. */
function knowBody(text, go, e) {
  const self = e ? { name: e.name, folder: { person: 'Authors', concept: 'Concepts', note: 'Notes' }[e.kind] } : null;
  return richBody(text, { inline: t => knowInline(t, go), lookup: name => embedLookup(name, null, vault && vault.idx), go, self });
}

/** The line of [text] that links to one of [names] (for the backlinks list). */
function linkingLine(text, names) {
  const keys = new Set(names.map(kkey));
  const line = String(text || '').split('\n').find(l => [...l.matchAll(NOTE_LINK)].some(m => keys.has(kkey(linkTarget(m[1])))));
  return line ? line.replace(/^\s*(?:[-*>]|\d+\.)\s*/, '').trim().slice(0, 220) : '';
}

// ------------------------------------------------------------------ properties

/** Front-matter keys the app keeps for itself (not shown as properties). */
const HIDDEN_PROPS = new Set(['type', 'marginalia-entry']);
const PROP_LABEL = { 'first-name': 'First name', 'middle-name': 'Middle name(s)', 'last-name': 'Last name', born: 'Born', died: 'Died', nationality: 'Nationality',
  field: 'Field', contact: 'Contact', website: 'Website', aliases: 'Aliases', tags: 'Tags', photo: 'Photo' };

/** One property value: links clickable, tags as chips, web addresses as links, lists one after another. */
function propValue(k, v, go) {
  const items = (Array.isArray(v) ? v : [v]).map(x => String(x == null ? '' : x).trim()).filter(Boolean);
  if (!items.length) return h('span', { class: 'muted' }, 'empty');
  if (k === 'tags') return h('span', { class: 'tags' }, items.map(t => h('span', { class: 'tag' }, '#' + t.replace(/^#/, ''))));
  return h('span', { class: 'kpropvals' }, items.map(x =>
    /^https?:\/\//i.test(x) ? h('a', { class: 'kpropval', href: x, target: '_blank', rel: 'noopener' }, x.replace(/^https?:\/\//, ''))
      : h('span', { class: 'kpropval' }, knowInline(x, go))));
}

/** The note's properties (its front matter), as Obsidian shows them, with Edit opening the form. */
function propsBlock(e, go, open) {
  const keys = Object.keys(e.fields || {}).filter(k => !HIDDEN_PROPS.has(k) && !(k === 'photo' && !/^https?:/i.test(kStr(e, k))));
  const filled = keys.filter(k => kList(e, k).length);
  return h('details', { class: 'kprops', open: open || null },
    h('summary', null, h('span', { class: 'label' }, `Properties · ${filled.length}`)),
    h('div', { class: 'kproprows' }, keys.map(k => h('div', { class: 'kproprow' + (kList(e, k).length ? '' : ' empty') },
      h('span', { class: 'kpropkey' }, PROP_LABEL[k] || k), propValue(k, e.fields[k], go)))),
    h('div', { class: 'nvacts', style: { margin: '6px 0 0' } }, h('button', { class: 'btn quiet', onclick: () => editDetailsDialog(e, () => drawVault()) }, 'Edit properties…')));
}

async function putPhoto(e, file) {
  const blob = await new Promise((res, rej) => {
    const url = URL.createObjectURL(file), img = new Image();
    img.onload = () => {
      const k = Math.min(1, 640 / Math.max(img.naturalWidth || 1, img.naturalHeight || 1));
      const c = document.createElement('canvas'); c.width = Math.max(1, Math.round(img.naturalWidth * k)); c.height = Math.max(1, Math.round(img.naturalHeight * k));
      const g = c.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, c.width, c.height); g.drawImage(img, 0, 0, c.width, c.height);
      URL.revokeObjectURL(url); c.toBlob(b => b ? res(b) : rej(new Error('Could not read the picture')), 'image/webp', 0.9);
    };
    img.onerror = () => { URL.revokeObjectURL(url); rej(new Error('Could not read the picture')); };
    img.src = url;
  });
  const r = await fetch(`/api/${kPath(e)}/photo?ext=webp`, { method: 'PUT', body: blob, credentials: 'same-origin', headers: { 'X-Marginalia': '1', 'Content-Type': 'image/webp' } });
  const data = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(data.error || 'Error ' + r.status);
  return data;
}
function pickPhoto(e, done) {
  const inp = h('input', { type: 'file', accept: 'image/*', style: { display: 'none' } });
  inp.addEventListener('change', async () => {
    const f = inp.files[0]; inp.remove(); if (!f) return;
    try { toast('Saving the photo…', 0); const r = await putPhoto(e, f); knowReplace(r); toast('Photo saved', 1400); done && done(r); } catch (err) { fail(err); }
  });
  put(document.body, inp); inp.click();
}

// ------------------------------------------------------------------ new, edit, convert, delete

function newEntryDialog(kind, then, initial) {
  modal((box, close) => {
    const t = h('input', { value: initial || '', placeholder: kind === 'person' ? 'Full name, first name first: Hannah Arendt' : kind === 'concept' ? 'e.g. Democracy' : 'Title' });
    const go = async () => {
      if (!t.value.trim()) { toast('Write a title'); return; }
      try { const e = await api('knowledge', { method: 'POST', json: { kind, title: t.value.trim() } }); knowReplace(e); close(); then ? then(e) : vaultGo(kHref(e)); } catch (err) { fail(err); }
    };
    t.addEventListener('keydown', e => { if (e.key === 'Enter') go(); });
    put(box, h('h2', null, 'New ' + KIND_LABEL[kind].toLowerCase()),
      h('div', { class: 'fields' }, h('label', null, h('span', { class: 'label' }, kind === 'person' ? 'Name' : 'Title'), t)),
      h('p', { class: 'muted', style: { fontSize: '13px' } }, `Saved as ${KIND_LIST[kind] === 'People' ? 'Authors' : kind === 'concept' ? 'Concepts' : 'Notes'}/<${kind === 'person' ? 'name' : 'title'}>.md beside your Books and Articles folders.`),
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: go }, 'Create')));
  });
}

const PERSON_FIELDS = [['first-name', 'First name'], ['middle-name', 'Middle name(s)'], ['last-name', 'Last name'], ['born', 'Born (year)'], ['died', 'Died (year)'],
  ['nationality', 'Nationality'], ['field', 'Field'], ['contact', 'Contact'], ['website', 'Website']];

function editDetailsDialog(e, done) {
  modal((box, close) => {
    const title = h('input', { value: e.name });
    const inputs = {};
    const rows = (e.kind === 'person' ? PERSON_FIELDS : []).map(([k, label]) => {
      inputs[k] = h('input', { value: kStr(e, k) });
      return h('label', null, h('span', { class: 'label' }, label), inputs[k]);
    });
    const aliases = h('input', { value: kList(e, 'aliases').join('; '), placeholder: e.kind === 'person' ? 'Other spellings: H. Arendt; Arendt, Hannah' : 'Other names for it' });
    const tags = h('input', { value: kList(e, 'tags').join(', ') });
    // Properties the form has no field of its own for (added in Obsidian, or here): name and value.
    const known = new Set(['photo', 'aliases', 'tags', ...PERSON_FIELDS.map(x => x[0])]);
    const others = [];
    const otherRow = (k, v, wasList) => {
      const key = h('input', { value: k, placeholder: 'Property' }), val = h('input', { value: v, placeholder: wasList ? 'Values, separated with ;' : 'Value' });
      const row = h('div', { class: 'kotherrow wide' }, key, val, h('button', { class: 'btn quiet', title: 'Empty this property', onclick: () => { val.value = ''; } }, '×'));
      others.push({ key, val, wasList, from: k }); return row;
    };
    const otherBox = h('div', { class: 'wide kothers' }, Object.keys(e.fields || {}).filter(k => !known.has(k) && !HIDDEN_PROPS.has(k))
      .map(k => otherRow(k, kList(e, k).join(Array.isArray(e.fields[k]) ? '; ' : ''), Array.isArray(e.fields[k]))));
    const addProp = h('button', { class: 'btn quiet', onclick: () => { const r = otherRow('', '', false); otherBox.append(r); r.firstChild.focus(); } }, '+ Add property');
    const photo = e.kind === 'person' ? h('input', { value: /^https?:/i.test(kStr(e, 'photo')) ? kStr(e, 'photo') : '', placeholder: 'A picture’s web address (or use “Change photo”)' }) : null;
    const fill = e.kind === 'person' ? h('button', { class: 'btn quiet', title: 'Split the name into first, middle and last', onclick: () => {
      let s = title.value.trim().replace(/\s+/g, ' ');
      if ((s.match(/,/g) || []).length === 1) { const [a, b] = s.split(','); s = b.trim() + ' ' + a.trim(); }
      const w = s.split(' '); if (!w.length) return;
      let ls = w.length - 1; while (ls > 1 && /^(van|von|de|der|den|du|da|di|le|la|del|della|ter|ten|af|al)$/i.test(w[ls - 1])) ls--;
      inputs['first-name'].value = w.length > 1 ? w[0] : ''; inputs['middle-name'].value = w.slice(1, ls).join(' '); inputs['last-name'].value = w.slice(ls).join(' ');
    } }, 'Fill from the name') : null;
    const save = async () => {
      const fields = {};
      Object.entries(inputs).forEach(([k, i]) => { fields[k] = i.value.trim(); });
      fields.aliases = aliases.value.split(/[;\n]/).map(x => x.trim()).filter(Boolean);
      fields.tags = tags.value.split(/[,;\n]/).map(x => x.trim().replace(/^#/, '')).filter(Boolean);
      if (photo && photo.value.trim()) fields.photo = photo.value.trim();
      for (const o of others) {
        const k = o.key.value.trim(); if (!k || HIDDEN_PROPS.has(k) || k in fields) continue;
        const list = o.wasList || o.val.value.includes(';');
        fields[k] = list ? o.val.value.split(';').map(x => x.trim()).filter(Boolean) : o.val.value.trim();
        if (o.from && o.from !== k) fields[o.from] = '';
      }
      const newName = title.value.trim();
      try {
        if (e.kind === 'person' && newName && newName !== e.name) {
          // A person is renamed everywhere: ask first, saying what will change.
          const pv = await api(kPath(e) + '/rename', { method: 'POST', json: { to: newName, dryRun: true } });
          if (pv.clash) { toast(`There is already a person called “${pv.to}”`, 4000); return; }
          renameConfirm(pv, async () => {
            try {
              const r = await api(kPath(e) + '/rename', { method: 'POST', json: { to: newName } });
              const after = r.entry || e;
              fields.aliases = [...new Set(fields.aliases.concat(kList(after, 'aliases')))];
              await api(kPath(after), { method: 'PUT', json: { fields } });
              await vaultReloadKnow(); if (typeof vaultReload === 'function' && vault) await vaultReload();
              close(); toast(`Renamed to ${r.to} everywhere`, 2600); vaultGo(kHref(after)); done && done(after);
            } catch (err) { fail(err); }
          });
          return;
        }
        const r = await api(kPath(e), { method: 'PUT', json: { title: newName !== e.name ? newName : '', fields } });
        if (r.name !== e.name) { await vaultReloadKnow(); } else knowReplace(r);
        close(); toast('Saved'); done && done(r);
      } catch (err) { fail(err); }
    };
    put(box, h('h2', null, 'Details'), h('div', { class: 'fields kfields' },
      h('label', { class: 'wide' }, h('span', { class: 'label' }, e.kind === 'person' ? 'Full name (the note’s title; first name first)' : 'Title'), title),
      fill ? h('div', { class: 'wide' }, fill) : null,
      rows,
      photo ? h('label', { class: 'wide' }, h('span', { class: 'label' }, 'Photo from the web'), photo) : null,
      e.kind !== 'note' ? h('label', { class: 'wide' }, h('span', { class: 'label' }, 'Aliases (separate with ;)'), aliases) : null,
      h('label', { class: 'wide' }, h('span', { class: 'label' }, 'Tags'), tags),
      h('div', { class: 'wide' }, h('span', { class: 'label' }, 'Other properties'), otherBox, addProp)),
      e.kind === 'person' ? h('p', { class: 'muted', style: { fontSize: '12px' } }, 'Changing the name renames the person everywhere: you are asked to confirm first.') : null,
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: save }, 'Save')));
  });
}

/** "Are you sure?" before a person is renamed everywhere, with what will change. */
function renameConfirm(pv, onOk) {
  const n = (k, one, many) => `${pv[k]} ${pv[k] === 1 ? one : many}`;
  const parts = [
    pv.books ? n('books', 'book or article (author, editor or translator)', 'books and articles (author, editor or translator)') : null,
    pv.notes ? n('notes', 'note that links to them', 'notes that link to them') : null,
    pv.entries ? n('entries', 'person, concept or freehand note that links to them', 'person, concept and freehand notes that link to them') : null,
    pv.passages ? n('passages', 'passage added to them', 'passages added to them') : null].filter(Boolean);
  modal((box, close) => {
    put(box, h('h2', null, 'Rename everywhere?'),
      h('p', null, 'You are about to rename ', h('b', null, pv.from), ' to ', h('b', null, pv.to), ' across everything:'),
      put(h('ul', null), [h('li', null, 'their note (Authors/' + pv.to + '.md)')].concat(parts.map(x => h('li', null, x)))),
      pv.bookTitles && pv.bookTitles.length ? h('p', { class: 'muted', style: { fontSize: '13px' } }, 'Books: ' + pv.bookTitles.join(' · ') + (pv.books > pv.bookTitles.length ? ' …' : '')) : null,
      h('p', { class: 'muted', style: { fontSize: '13px' } }, `The book and note files are rewritten with the new name, so Obsidian follows. “${pv.from}” is kept as an alias. Are you sure you want to do this?`),
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: () => { close(); onOk(); } }, 'Yes, rename everywhere')));
  });
}

async function vaultReloadKnow() { try { await loadKnow(); } catch (e) { fail(e); } }

function convertMenu(e) {
  return ['note', 'person', 'concept'].filter(k => k !== e.kind).map(k => ({ label: 'Turn into ' + (k === 'note' ? 'a freehand note' : k === 'person' ? 'a person note' : 'a concept note'), fn: async () => {
    try { const r = await api(kPath(e) + '/convert', { method: 'POST', json: { to: k } }); await loadKnow(); toast('Now ' + KIND_LABEL[k].toLowerCase()); vaultGo(kHref(r)); } catch (err) { fail(err); }
  } }));
}
function deleteEntry(e) {
  confirmBox(`Delete “${e.name}”?`, e.kind === 'person' && knowData.works(e).length
    ? 'This removes the note file. As this person is an author in your library, an empty note is made again; your writing and details are gone.'
    : 'This removes the note file' + (e.kind !== 'note' ? ' and unlinks its passages (the passages themselves stay).' : '.'), 'Delete', async () => {
    try { await api(kPath(e), { method: 'DELETE' }); await loadKnow(); toast('Deleted'); vaultGo('#/notes/' + KIND_INDEX[e.kind]); } catch (err) { fail(err); }
  });
}

/** Your own writing on a page: shown with its links, or (Edit) a box to write in. */
function writingBlock(e, go, placeholder) {
  const wrap = h('div', { class: 'kwriting' });
  const show = () => {
    clear(wrap);
    put(wrap, e.writing && e.writing.trim()
      ? h('div', { class: 'nvtext', ondblclick: edit, title: 'Double-click to edit' }, knowBody(e.writing, go, e))
      : h('div', { class: 'muted nvtext', style: { cursor: 'text' }, onclick: edit }, placeholder),
      h('div', { class: 'nvacts', style: { margin: '8px 0 0' } }, h('button', { class: 'btn', onclick: () => edit() }, e.writing ? 'Edit' : 'Write'),
        typeof inkPad === 'function' && typeof MLTablet === 'undefined' ? h('button', { class: 'btn', title: 'Write with the pen: each line is read (Norwegian and English) and put in the text', onclick: () => edit(true) }, '✎ Write by hand') : null),
      vault.ink && vault.ink[inkKey] && typeof inkFold === 'function' ? inkFold(inkKey) : null);
  };
  // Handwriting kept with this note (ink.js): "p-Name", "k-Name" or "f-Name".
  const inkKey = { person: 'p', concept: 'k', note: 'f' }[e.kind] + '-' + e.name;
  const edit = withPen => {
    // On the tablet: the app's own paper page (pen, eraser, Convert to text; the keyboard only on Type).
    if (typeof MLTablet !== 'undefined' && typeof MLTablet.openPaper === 'function') { MLTablet.openPaper(e.kind, e.name); return; }
    clear(wrap);
    const ta = h('textarea', { rows: Math.max(8, Math.min(30, String(e.writing || '').split('\n').length + 3)), class: 'kedit' }); ta.value = e.writing || '';
    // Writing by hand: a pad under the text.
    let inkp = null; const inkBox = h('div');
    const openPad = () => { if (inkp) { inkBox.hidden = !inkBox.hidden; return; } inkp = inkPad(ta); inkBox.append(inkp.el); };
    const save = async () => {
      try {
        const r = await api(kPath(e), { method: 'PUT', json: { writing: ta.value } }); Object.assign(e, r); knowReplace(r);
        if (inkp && inkp.lines.length && typeof inkKeep === 'function') {
          const n = inkp.lines.map(l => l.text).join(' ');
          await inkKeep(inkKey, inkp);
          if (vault.ink) vault.ink[inkKey] = ((vault.ink[inkKey] || '') + ' ' + n).trim();
        }
        toast('Saved', 1200); show();
      } catch (err) { fail(err); }
    };
    ta.addEventListener('keydown', ev => { if (ev.key === 'Enter' && (ev.ctrlKey || ev.metaKey)) { ev.preventDefault(); save(); } if (ev.key === 'Escape') { ev.preventDefault(); show(); } });
    linkComplete(ta);
    put(wrap, typeof withMic === 'function' ? withMic(ta) : ta, h('div', { class: 'nvacts', style: { margin: '8px 0 0' } },
      h('button', { class: 'btn fill', onclick: save }, 'Save'), h('button', { class: 'btn', onclick: show }, 'Cancel'),
      typeof inkPad === 'function' ? h('button', { class: 'btn quiet', type: 'button', title: 'Write with a pen, a finger or the mouse; each line is read (Norwegian and English) and put in at the cursor', onclick: openPad }, '✎ Write by hand') : null,
      h('span', { class: 'muted', style: { alignSelf: 'center', fontSize: '12px' } }, 'Ctrl+Enter saves · type [[ to link to a note, person or concept')));
    wrap.insertBefore(inkBox, wrap.lastChild);
    if (typeof inkPad === 'function' && withPen === true) openPad();
    else setTimeout(() => ta.focus(), 20);
  };
  show();
  return wrap;
}

// ------------------------------------------------------------------ lists of passages and works

/** Passages (highlights) with their quotes, grouped and sorted as you choose; [unlink] takes one off this page. */
function passagesBlock(list, go, prefKey, unlink) {
  const wrap = h('div', { class: 'kpass' });
  const year = n => { const d = notesCache.docs[n.documentId]; return d && d.year ? String(d.year) : ''; };
  const author = n => n.documentAuthor || '';
  const draw = () => {
    clear(wrap);
    const group = localGet(prefKey + '.group', 'source'), sort = localGet(prefKey + '.sort', 'year');
    const sel = (key, val, opts) => { const s = h('select', { class: 'ksel', onchange: () => { localSet(prefKey + '.' + key, s.value); draw(); } }, opts.map(([v, t]) => h('option', { value: v, selected: v === val }, t))); return s; };
    put(wrap, h('div', { class: 'kbar' },
      h('span', { class: 'label' }, 'Group by'), sel('group', group, [['source', 'Source'], ['year', 'Year'], ['author', 'Author'], ['none', 'Nothing']]),
      h('span', { class: 'label' }, 'Sort by'), sel('sort', sort, [['year', 'Year'], ['page', 'Place in the source'], ['newest', 'Newest first'], ['title', 'Title']])));
    if (!list.length) { put(wrap, h('div', { class: 'muted' }, 'No passages yet. On a note, or on text you select while reading, choose “Add to…”.')); return; }
    const cmp = {
      year: (a, b) => (year(a) || '9999').localeCompare(year(b) || '9999') || a.documentTitle.localeCompare(b.documentTitle) || a.pageNumber - b.pageNumber,
      page: (a, b) => a.documentTitle.localeCompare(b.documentTitle) || a.pageNumber - b.pageNumber,
      newest: (a, b) => b.created - a.created,
      title: (a, b) => (a.title || '').localeCompare(b.title || '')
    }[sort] || (() => 0);
    const items = list.slice().sort(cmp);
    const keyOf = { source: n => n.documentTitle || 'Untitled', year: n => year(n) || 'No year', author: n => author(n) || 'No author', none: () => '' }[group] || (() => '');
    const groups = new Map(); items.forEach(n => { const k = keyOf(n); if (!groups.has(k)) groups.set(k, []); groups.get(k).push(n); });
    const keys = [...groups.keys()]; if (group === 'year' || group === 'author' || group === 'source') keys.sort((a, b) => group === 'year' ? a.localeCompare(b) : a.localeCompare(b));
    keys.forEach(k => {
      const ns = groups.get(k);
      if (k) {
        const d = group === 'source' ? notesCache.docs[ns[0].documentId] : null;
        put(wrap, h('h3', { class: 'kgroup' }, d ? h('a', { href: `#/notes/b/${d.id}`, onclick: ev => { ev.preventDefault(); go(`#/notes/b/${d.id}`); } }, k) : k,
          d ? h('span', { class: 'muted', style: { fontWeight: 400, fontSize: '13px' } }, ' · ' + [author(ns[0]), year(ns[0])].filter(Boolean).join(', ')) : null));
      }
      ns.forEach(n => {
        const d = notesCache.docs[n.documentId];
        const place = n.printedPageLabel ? 'p. ' + n.printedPageLabel : (typeof noteLocus === 'function' ? noteLocus(n, d) : '');
        const q = String(n.highlightedText || '');
        put(wrap, h('div', { class: 'kpassage' },
          h('div', { class: 'kptop' }, h('a', { class: 'nlink', href: `#/notes/n/${n.id}`, onclick: ev => { ev.preventDefault(); go(`#/notes/n/${n.id}`); } }, n.title || 'Untitled'),
            h('span', { class: 'muted' }, ' · ' + [group !== 'source' ? n.documentTitle : '', group !== 'author' && group !== 'source' ? author(n) : '', group !== 'year' && group !== 'source' ? year(n) : '', place].filter(Boolean).join(' · ')),
            unlink ? h('button', { class: 'btn quiet kx', title: 'Take this passage off this page (the note stays)', onclick: () => unlink(n) }, '×') : null),
          q ? h('blockquote', { class: 'kq', style: { borderLeftColor: n.colorHex || 'var(--ink)' } }, q.length > 600 ? q.slice(0, 598) + '…' : q) : null,
          n.userNotes ? h('div', { class: 'kpnote' }, knowBody(String(n.userNotes).slice(0, 400) + (String(n.userNotes).length > 400 ? '…' : ''), go)) : null));
      });
    });
  };
  draw();
  return wrap;
}

/** A person's books and articles: a table or covers, sorted and grouped as you choose (like the base in the file). */
function worksBlock(docs, go) {
  const wrap = h('div', { class: 'kworks' });
  const draw = () => {
    clear(wrap);
    const view = localGet('ml.kWorks.view', 'table'), sort = localGet('ml.kWorks.sort', 'year'), group = localGet('ml.kWorks.group', 'none');
    const seg = (v, t) => h('button', { class: 'seg' + (view === v ? ' on' : ''), onclick: () => { localSet('ml.kWorks.view', v); draw(); } }, t);
    const sel = (key, val, opts) => { const s = h('select', { class: 'ksel', onchange: () => { localSet('ml.kWorks.' + key, s.value); draw(); } }, opts.map(([v, t]) => h('option', { value: v, selected: v === val }, t))); return s; };
    put(wrap, h('div', { class: 'kbar' }, h('span', { class: 'segsw' }, seg('table', 'Table'), seg('covers', 'Covers')),
      h('span', { class: 'label' }, 'Sort'), sel('sort', sort, [['year', 'Year'], ['year-desc', 'Year, newest first'], ['title', 'Title'], ['notes', 'Most notes']]),
      h('span', { class: 'label' }, 'Group'), sel('group', group, [['none', 'Nothing'], ['category', 'Books / articles'], ['read', 'Read / not yet']])));
    if (!docs.length) { put(wrap, h('div', { class: 'muted' }, 'No books or articles by this person in your library.')); return; }
    const cmp = {
      year: (a, b) => String(a.year || '9999').localeCompare(String(b.year || '9999')) || a.title.localeCompare(b.title),
      'year-desc': (a, b) => String(b.year || '0').localeCompare(String(a.year || '0')) || a.title.localeCompare(b.title),
      title: (a, b) => a.title.localeCompare(b.title),
      notes: (a, b) => (b.highlights || 0) - (a.highlights || 0) || a.title.localeCompare(b.title)
    }[sort];
    const list = docs.slice().sort(cmp);
    const gk = { none: () => '', category: d => /article/i.test(d.category) ? 'Articles' : 'Books', read: d => (d.progress || 0) >= 0.97 ? 'Read' : 'Not read yet' }[group];
    const groups = new Map(); list.forEach(d => { const k = gk(d); if (!groups.has(k)) groups.set(k, []); groups.get(k).push(d); });
    const open = d => d.highlights ? `#/notes/b/${d.id}` : `#/book/${d.id}`;
    const authorsEl = d => knowData.authorsOf(d).map((a, i) => [i ? ', ' : '', a.missing ? a.name : kLinkEl(a, go)]);
    groups.forEach((ds, k) => {
      if (k) put(wrap, h('h3', { class: 'kgroup' }, k, h('span', { class: 'muted', style: { fontWeight: 400, fontSize: '13px' } }, ' · ' + ds.length)));
      if (view === 'covers') {
        put(wrap, h('div', { class: 'kcovers' }, ds.map(d => h('div', { class: 'kcover' },
          h('a', { href: open(d), onclick: ev => { ev.preventDefault(); go(open(d)); } }, h('img', { src: coverUrl(d), alt: '', loading: 'lazy' })),
          h('div', { class: 'kctitle' }, d.title), h('div', { class: 'muted kcmeta' }, [d.year, authorsEl(d)].filter(x => x && (!Array.isArray(x) || x.length)).reduce((a, x, i) => a.concat(i ? [' · ', x] : [x]), []))))));
      } else {
        put(wrap, h('table', { class: 'ktable' }, h('thead', null, h('tr', null, h('th', null, 'Year'), h('th', null, 'Title'), h('th', null, 'Authors'), h('th', null, 'Notes'))),
          h('tbody', null, ds.map(d => h('tr', null, h('td', { class: 'mono' }, d.year || '—'),
            h('td', null, h('a', { class: 'nlink', href: open(d), onclick: ev => { ev.preventDefault(); go(open(d)); } }, d.title), /article/i.test(d.category) ? h('span', { class: 'muted' }, ' · article') : null),
            h('td', null, authorsEl(d)), h('td', { class: 'mono' }, String(d.highlights || 0)))))));
      }
    });
  };
  draw();
  return wrap;
}

// ------------------------------------------------------------------ pages

/** Draws a page of this file into the notes view. Returns false if [kind] is not one of ours. */
function drawKnowPage(kind, name, mid, right, go) {
  if (!KNOW_ROUTES.has(kind)) return false;
  if (!knowData) {
    put(mid, h('div', { class: 'loading', style: { position: 'static', height: '200px' } }, h('div', { class: 'spin' })));
    loadKnow().then(() => drawVault()).catch(fail);
    return true;
  }
  if (kind === 'graph') { knowGraphPage(mid, right, go); return true; }
  if (kind === 'canvases') { canvasListPage(mid, right, go); return true; }
  if (kind === 'v') { canvasPage(name, mid, right, go); return true; }
  if (kind === 'people' || kind === 'concepts' || kind === 'free') { knowIndexPage({ people: 'person', concepts: 'concept', free: 'note' }[kind], mid, right, go); return true; }
  const e = knowData.find(name, KIND_OF_ROUTE[kind]) || knowData.find(name);
  if (!e) {
    put(mid, h('h1', { class: 'nvtitle' }, name), h('p', { class: 'muted' }, 'There is no such note (any more).'),
      h('div', { class: 'nvacts' }, h('button', { class: 'btn', onclick: () => newEntryDialog(KIND_OF_ROUTE[kind], null, name) }, 'Create it')));
    return true;
  }
  if (e.kind === 'person') personPage(e, mid, right, go);
  else if (e.kind === 'concept') conceptPage(e, mid, right, go);
  else freePage(e, mid, right, go);
  return true;
}

const crumbsOf = (go, ...c) => h('div', { class: 'nvcrumbs' }, c.filter(Boolean).reduce((a, x, i) => a.concat(i ? [' / ', x] : [x]), []));
const crumbTo = (go, label, href) => h('a', { href, onclick: e => { e.preventDefault(); go(href); } }, label);

function entryActions(e, go, extra) {
  return h('div', { class: 'acts nvacts' },
    h('button', { class: 'btn', onclick: () => editDetailsDialog(e, () => drawVault()) }, 'Details…'),
    extra,
    h('button', { class: 'btn', title: 'This page and what it links to, as Markdown for Obsidian or as a small website', onclick: () => knowExportDialog([{ t: e.kind, k: e.name }]) }, 'Export…'),
    h('button', { class: 'btn', onclick: () => copyText(`[[${e.name}]]`, 'Link copied') }, 'Copy link'),
    h('button', { class: 'btn', onclick: () => download(kPath(e), 'Preparing the note…') }, '.md'),
    menuButton('More ▾', convertMenu(e).map(x => [x.label, '', x.fn]).concat([['Delete…', 'Removes the file', () => deleteEntry(e)]]), 'btn quiet'));
}

function mentionsBlock(e, go) {
  const m = knowData.mentions(e);
  const n = m.notes.length + m.entries.length;
  return h('div', { class: 'nvback' }, h('div', { class: 'label' }, `Linked mentions · ${n}`),
    n ? [m.entries.map(x => h('div', { class: 'nvmention' }, kLinkEl(x, go), h('span', { class: 'muted' }, ' · ' + KIND_LABEL[x.kind].toLowerCase()),
        linkingLine(x.writing, kNames(e)) ? h('div', { class: 'muted nvmline' }, knowInline(linkingLine(x.writing, kNames(e)), go)) : null)),
      m.notes.map(x => h('div', { class: 'nvmention' }, h('a', { class: 'nlink', href: `#/notes/n/${x.id}`, onclick: ev => { ev.preventDefault(); go(`#/notes/n/${x.id}`); } }, x.title || 'Untitled'), h('span', { class: 'muted' }, ' · ' + x.documentTitle),
        linkingLine(x.userNotes, kNames(e)) ? h('div', { class: 'muted nvmline' }, knowInline(linkingLine(x.userNotes, kNames(e)), go)) : null))]
      : h('div', { class: 'muted' }, `No note links here yet. Type [[${e.name}]] in a note to link to it.`));
}

async function unlinkPassage(e, n) {
  try {
    const r = await api('knowledge/link', { method: 'POST', json: { highlight: n.id, kind: e.kind, name: e.name, on: false } });
    knowData.links[n.id] = { people: r.people || [], concepts: r.concepts || [] };
    toast('Taken off this page', 1400); drawVault();
  } catch (err) { fail(err); }
}

function personPage(e, mid, right, go) {
  const works = knowData.works(e), passages = knowData.passages(e);
  const notesOn = works.reduce((a, d) => a + (d.highlights || 0), 0), read = works.filter(d => (d.progress || 0) >= 0.97).length;
  const facts = [kLife(e), kStr(e, 'nationality'), kStr(e, 'field')].filter(Boolean);
  const contact = kStr(e, 'contact'), site = kStr(e, 'website');
  put(mid, crumbsOf(go, crumbTo(go, 'People', '#/notes/people'), e.name),
    h('div', { class: 'kperson' }, kAvatar(e, 112, () => pickPhoto(e, () => drawVault())),
      h('div', { class: 'kpinfo' },
        h('h1', { class: 'nvtitle', style: { marginBottom: '4px' } }, e.name),
        facts.length ? h('div', { class: 'kfacts' }, facts.join(' · ')) : h('div', { class: 'muted kfacts' }, h('a', { href: '#', onclick: ev => { ev.preventDefault(); editDetailsDialog(e, () => drawVault()); } }, 'Add years, nationality, field…')),
        contact || site ? h('div', { class: 'kfacts' }, contact ? (/@/.test(contact) && !/\s/.test(contact) ? h('a', { href: 'mailto:' + contact }, contact) : contact) : null, contact && site ? ' · ' : null,
          site ? h('a', { href: /^https?:/i.test(site) ? site : 'https://' + site, target: '_blank', rel: 'noopener' }, site.replace(/^https?:\/\//, '')) : null) : null,
        kList(e, 'aliases').length ? h('div', { class: 'muted', style: { fontSize: '13px' } }, 'Also: ' + kList(e, 'aliases').join('; ')) : null,
        h('div', { class: 'kcounts' },
          h('span', null, h('b', null, works.length), works.length === 1 ? ' work' : ' works'), h('span', null, h('b', null, read), ' read'),
          h('span', null, h('b', null, notesOn), notesOn === 1 ? ' note on them' : ' notes on them'), h('span', null, h('b', null, passages.length), passages.length === 1 ? ' passage about them' : ' passages about them')))),
    entryActions(e, go, h('button', { class: 'btn', onclick: () => pickPhoto(e, () => drawVault()) }, e.photo || e.photoUrl ? 'Change photo' : 'Add photo')),
    propsBlock(e, go, false),
    writingBlock(e, go, 'Nothing written about this person yet. Press Write, or add passages from what you read about them (“Add to…” on a note or a selection).'),
    h('h2', { class: 'nvh', id: 'kworks' }, 'Works'), worksBlock(works, go),
    h('h2', { class: 'nvh', id: 'kpass' }, 'Passages about them'), passagesBlock(passages, go, 'ml.kPersonPass', n => unlinkPassage(e, n)),
    mentionsBlock(e, go));
  put(right, h('div', { class: 'label' }, 'Graph'), localGraph(e, go),
    h('div', { class: 'label', style: { marginTop: '14px' } }, 'On this page'),
    [['Works', 'kworks'], ['Passages about them', 'kpass']].map(([t, id]) => h('div', { class: 'nvout', onclick: () => { const x = document.getElementById(id); if (x) x.scrollIntoView({ behavior: 'smooth', block: 'start' }); } }, t)),
    h('div', { class: 'label', style: { marginTop: '14px' } }, 'File'), h('div', { class: 'muted', style: { fontSize: '12px', overflowWrap: 'anywhere' } }, `Authors/${e.name}.md`),
    h('div', { class: 'muted', style: { fontSize: '12px', marginTop: '6px' } }, 'In Obsidian the note shows the same lists through the base in it.'));
}

function conceptPage(e, mid, right, go) {
  const passages = knowData.passages(e);
  const sources = [...new Set(passages.map(n => n.documentId))].map(id => notesCache.docs[id]).filter(Boolean);
  put(mid, crumbsOf(go, crumbTo(go, 'Concepts', '#/notes/concepts'), e.name),
    h('h1', { class: 'nvtitle' }, e.name),
    kList(e, 'aliases').length ? h('div', { class: 'muted', style: { margin: '-8px 0 10px' } }, 'Also: ' + kList(e, 'aliases').join('; ')) : null,
    h('div', { class: 'kcounts', style: { marginBottom: '6px' } }, h('span', null, h('b', null, passages.length), passages.length === 1 ? ' passage' : ' passages'), h('span', null, h('b', null, sources.length), sources.length === 1 ? ' source' : ' sources')),
    entryActions(e, go),
    propsBlock(e, go, true),
    writingBlock(e, go, 'Your description of this concept. Write what it means, how the authors you read use it, where they disagree… Press Write.'),
    h('h2', { class: 'nvh', id: 'klit' }, 'Literature'),
    sources.length ? h('div', { class: 'ksources' }, sources.map(d => h('a', { class: 'ksrc', href: `#/notes/b/${d.id}`, title: d.title, onclick: ev => { ev.preventDefault(); go(`#/notes/b/${d.id}`); } }, h('img', { src: coverUrl(d), alt: '', loading: 'lazy' })))) : null,
    passagesBlock(passages, go, 'ml.kConceptPass', n => unlinkPassage(e, n)),
    mentionsBlock(e, go));
  put(right, h('div', { class: 'label' }, 'Graph'), localGraph(e, go),
    h('div', { class: 'label', style: { marginTop: '14px' } }, 'File'), h('div', { class: 'muted', style: { fontSize: '12px', overflowWrap: 'anywhere' } }, `Concepts/${e.name}.md`));
}

function freePage(e, mid, right, go) {
  const tags = kList(e, 'tags');
  put(mid, crumbsOf(go, crumbTo(go, 'Freehand notes', '#/notes/free'), e.name),
    h('h1', { class: 'nvtitle' }, e.name),
    propsBlock(e, go, true),
    writingBlock(e, go, 'An empty note. Press Write. Type [[ to link to a note, a person or a concept.'),
    entryActions(e, go, [
      h('button', { class: 'btn', title: 'Make this a person note (moves it to Authors)', onclick: () => convertMenu(e).find(x => /person/.test(x.label)).fn() }, 'Make person note'),
      h('button', { class: 'btn', title: 'Make this a concept note (moves it to Concepts)', onclick: () => convertMenu(e).find(x => /concept/.test(x.label)).fn() }, 'Make concept note')]),
    mentionsBlock(e, go));
  put(right, h('div', { class: 'label' }, 'Graph'), localGraph(e, go),
    h('div', { class: 'label', style: { marginTop: '14px' } }, 'File'), h('div', { class: 'muted', style: { fontSize: '12px', overflowWrap: 'anywhere' } }, `Notes/${e.name}.md`));
}

function knowIndexPage(kind, mid, right, go) {
  const all = knowData.of(kind);
  const q = h('input', { type: 'search', placeholder: 'Filter…', class: 'kfilter' });
  const grid = h('div', { class: kind === 'person' ? 'kpeople' : 'klist' });
  const draw = () => {
    clear(grid);
    const terms = norm(q.value).split(/\s+/).filter(Boolean);
    const list = all.filter(e => !terms.length || terms.every(t => norm(kNames(e).join(' ') + ' ' + kStr(e, 'field') + ' ' + kStr(e, 'nationality')).includes(t)))
      .sort((a, b) => kind === 'person' ? sortName(a).localeCompare(sortName(b)) : a.name.localeCompare(b.name));
    if (!list.length) put(grid, h('div', { class: 'muted' }, all.length ? 'None match.' : kind === 'person' ? 'No people yet. Every author in your library gets a note here.' : 'None yet.'));
    list.slice(0, 600).forEach(e => {
      if (kind === 'person') {
        const n = knowData.works(e).length, p = knowData.passages(e).length;
        put(grid, h('a', { class: 'kpcard', href: kHref(e), onclick: ev => { ev.preventDefault(); go(kHref(e)); } }, kAvatar(e, 56),
          h('div', null, h('div', { class: 'kpname' }, e.name), h('div', { class: 'muted', style: { fontSize: '12px' } }, [kLife(e), n ? n + (n === 1 ? ' work' : ' works') : '', p ? p + (p === 1 ? ' passage' : ' passages') : ''].filter(Boolean).join(' · ')))));
      } else {
        const p = kind === 'concept' ? knowData.passages(e).length : 0;
        put(grid, h('div', { class: 'nvitem' }, kLinkEl(e, go), h('span', { class: 'muted' }, ' · ' + [p ? p + (p === 1 ? ' passage' : ' passages') : '', e.writing ? Math.max(1, Math.round(e.writing.split(/\s+/).length)) + ' words' : 'empty'].filter(Boolean).join(' · '))));
      }
    });
  };
  // The page is its base (Pages/People.base, Concepts.base, Notes.base): edit the views in Obsidian.
  const pageName = { person: 'People', concept: 'Concepts', note: 'Notes' }[kind];
  const matches = row => { const terms = norm(q.value).split(/\s+/).filter(Boolean); if (!terms.length) return true;
    const e = knowData.find(row.name, kind); return terms.every(t => norm((e ? kNames(e).join(' ') + ' ' + kStr(e, 'field') + ' ' + kStr(e, 'nationality') : row.name)).includes(t)); };
  const card = row => {
    const e = knowData.find(row.name, 'person');
    if (!e) return h('div', { class: 'kpcard' }, h('div', { class: 'kpname' }, row.name));
    const n = knowData.works(e).length, p = knowData.passages(e).length;
    return h('a', { class: 'kpcard', href: kHref(e), onclick: ev => { ev.preventDefault(); go(kHref(e)); } }, kAvatar(e, 56),
      h('div', null, h('div', { class: 'kpname' }, e.name), h('div', { class: 'muted', style: { fontSize: '12px' } }, [kLife(e), n ? n + (n === 1 ? ' work' : ' works') : '', p ? p + (p === 1 ? ' passage' : ' passages') : ''].filter(Boolean).join(' · '))));
  };
  let pageText = null;
  const drawFromBase = () => { clear(grid); grid.className = ''; put(grid, drawBase(pageText, { go, cards: kind === 'person' ? card : null, filter: matches, remember: pageName })); };
  if (typeof drawBase === 'function') {
    loadVaultIndex().then(ix => { if (ix.pages && ix.pages[pageName]) { pageText = ix.pages[pageName]; drawFromBase(); } }).catch(() => {});
  }
  q.addEventListener('input', () => pageText ? drawFromBase() : draw());
  put(mid, h('h1', { class: 'nvtitle' }, KIND_LIST[kind]),
    h('p', { class: 'muted' }, kind === 'person' ? 'One note per person, in the Authors folder beside Books and Articles. Every author in your library has one; add others (the subject of a biography) here or with “Add to…”.'
      : kind === 'concept' ? 'Ideas you follow across your reading. Each gathers the passages you add to it, like a literature review, below your own description.'
        : 'Notes of your own, not tied to a book. Turn one into a person or concept note when it grows into one.'),
    h('div', { class: 'nvacts' }, h('button', { class: 'btn fill', onclick: () => newEntryDialog(kind) }, '+ New ' + KIND_LABEL[kind].toLowerCase()),
      all.length ? h('button', { class: 'btn', onclick: () => knowExportDialog(all.map(e => ({ t: e.kind, k: e.name }))) }, 'Export…') : null, q),
    grid);
  draw();
  put(right, h('div', { class: 'label' }, 'Folder on the tablet'), h('div', { class: 'muted', style: { fontSize: '12px', overflowWrap: 'anywhere' } }, knowData.folders[kind] || ''),
    h('div', { class: 'label', style: { marginTop: '14px' } }, 'Page'), h('div', { class: 'muted', style: { fontSize: '12px' } }, `Pages/${pageName}.base: change its views and filters in Obsidian, and this page follows.`),
    h('div', { class: 'nvacts' }, h('button', { class: 'btn', onclick: () => vaultGo('#/notes/graph') }, 'Open the graph')));
}

// ------------------------------------------------------------------ the tree on the left

function knowTree(kind, name, go, terms) {
  if (!knowData) return null;
  const wrap = h('div', { class: 'ktree' });
  const curKind = KIND_OF_ROUTE[kind], cur = curKind ? knowData.find(name, curKind) : null;
  const match = e => !terms || !terms.length || terms.every(t => norm(kNames(e).join(' ') + ' ' + (e.writing || '')).includes(t));
  ['person', 'concept', 'note'].forEach(k => {
    const all = knowData.of(k), list = all.filter(match).sort((a, b) => k === 'person' ? sortName(a).localeCompare(sortName(b)) : a.name.localeCompare(b.name));
    if (terms && terms.length && !list.length) return;
    // People start shut (there may be hundreds); concepts and freehand notes open.
    const key = k === 'person' ? 'okp' : 'k' + k, isOpen = (terms && terms.length) || (cur && cur.kind === k) || (k === 'person' ? vault.shut.has(key) : !vault.shut.has(key));
    const toggle = () => { if (vault.shut.has(key)) vault.shut.delete(key); else vault.shut.add(key); localSet('ml.nvShut', JSON.stringify([...vault.shut].slice(-400))); drawVault(); };
    put(wrap, h('div', { class: 'nvrow book' + (kind === KIND_INDEX[k] ? ' on' : '') },
      h('span', { class: 'nvcaret', onclick: toggle }, isOpen ? '▾' : '▸'),
      h('span', { class: 'nvname', onclick: () => go('#/notes/' + KIND_INDEX[k]) }, KIND_LIST[k]),
      h('span', { class: 'nvcount' }, list.length),
      h('button', { class: 'kplus', title: 'New ' + KIND_LABEL[k].toLowerCase(), onclick: () => newEntryDialog(k) }, '+')));
    if (!isOpen) return;
    list.slice(0, 500).forEach(e => put(wrap, h('div', { class: 'nvrow leaf flat' + (cur === e ? ' on' : ''), title: e.name, onclick: () => go(kHref(e)) },
      k === 'person' ? kAvatar(e, 16) : h('span', { class: 'kdot kd-' + k }), h('span', { class: 'nvname' }, e.name))));
    if (!list.length) put(wrap, h('div', { class: 'muted', style: { padding: '2px 24px', fontSize: '12px' } }, 'None yet'));
  });
  put(wrap, h('div', { class: 'nvrow book' + (kind === 'graph' ? ' on' : ''), onclick: () => go('#/notes/graph') }, h('span', { class: 'nvcaret' }, '◎'), h('span', { class: 'nvname' }, 'Graph')));
  return wrap;
}

/** Search results among people, concepts and freehand notes (shown above the notes found). */
function knowHits(terms, go) {
  if (!knowData || !terms.length) return null;
  const hits = knowData.entries.filter(e => terms.every(t => norm(kNames(e).join(' ') + ' ' + (e.writing || '') + ' ' + kStr(e, 'field')).includes(t)));
  if (!hits.length) return null;
  return h('div', { class: 'khits' }, h('div', { class: 'label' }, 'People, concepts and freehand notes'),
    hits.slice(0, 30).map(e => h('div', { class: 'nvhit' }, kLinkEl(e, go), h('span', { class: 'muted' }, ' · ' + KIND_LABEL[e.kind].toLowerCase()),
      e.writing ? h('div', { class: 'nvhittext' }, searchSnippet(e.writing, terms, 200) || '') : null)));
}

/** On a note's page: who and what it is about, with Add to… */
function noteAboutRow(n, go) {
  if (!knowData) return null;
  const l = knowData.linksOf(n.id), items = [];
  (l.people || []).forEach(p => items.push(['person', p])); (l.concepts || []).forEach(c => items.push(['concept', c]));
  return h('div', null, h('span', { class: 'label' }, 'About'), h('span', { class: 'kabout' },
    items.map(([k, nm]) => { const e = knowData.find(nm, k); return h('span', { class: 'kchip ' + k }, k === 'person' ? kAvatar(e, 16) : null, e ? kLinkEl(e, go, nm) : nm); }),
    h('button', { class: 'wcmlink', onclick: () => addToDialog(n, () => drawVault()) }, items.length ? 'change' : 'Add to a person or concept…')));
}

/** On a book's overview page: its authors, linked to their notes. */
function bookAuthorsRow(bookId, go) {
  if (!knowData || !notesCache.docs[bookId]) return null;
  const list = knowData.authorsOf(notesCache.docs[bookId]);
  if (!list.length) return null;
  return h('div', null, h('span', { class: 'label' }, list.length === 1 ? 'Author' : 'Authors'), h('span', { class: 'kabout' },
    list.map(a => a.missing ? h('span', { class: 'kchip' }, a.name) : h('span', { class: 'kchip person' }, kAvatar(a, 16), kLinkEl(a, go)))));
}

// ------------------------------------------------------------------ Add to…

const STOP_FIRST = new Set(['the', 'a', 'an', 'in', 'on', 'at', 'this', 'that', 'these', 'those', 'but', 'and', 'or', 'if', 'when', 'while', 'for', 'from', 'with', 'as', 'it', 'its', 'he', 'she', 'they', 'we', 'i', 'his', 'her', 'their', 'our', 'my', 'what', 'which', 'who', 'how', 'why', 'there', 'here', 'after', 'before', 'during', 'by', 'of', 'to', 'chapter', 'part', 'section', 'figure', 'table', 'den', 'det', 'de', 'og', 'i', 'en', 'et', 'på', 'som', 'han', 'hun', 'hans', 'hennes', 'når', 'etter', 'før', 'men', 'eller', 'dersom', 'kapittel', 'del']);

/** Names in a passage that could be people: known people first, then capitalised runs that look like names. */
function suggestPeople(text, docId) {
  const s = String(text || ''), low = ' ' + kkey(s) + ' ', out = new Map();
  knowData.of('person').forEach(e => {
    const hit = kNames(e).some(n => { const k = kkey(n); return k.length > 2 && low.includes(' ' + k + ' '); }) ||
      (() => { const last = (e.fields['last-name'] || '').trim(); return last.length >= 4 && new RegExp('(^|[^\\p{L}])' + last.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '(?![\\p{L}])', 'u').test(s); })();
    if (hit) out.set(kkey(e.name), { name: e.name, e });
  });
  const re = /(?:^|[^\p{L}])(\p{Lu}[\p{Ll}'’-]+(?:\s+(?:\p{Lu}\.|\p{Lu}[\p{Ll}'’-]+|van|von|de|der|den|du|la|le|da|di)){1,3})/gu;
  for (const m of s.matchAll(re)) {
    let nm = m[1].trim().replace(/[’']s$/, '');
    const w = nm.split(/\s+/); while (w.length && STOP_FIRST.has(w[0].toLowerCase())) w.shift();
    if (w.length < 2) continue; nm = w.join(' ');
    const e = knowData.find(nm, 'person');
    const k = kkey(e ? e.name : nm); if (!out.has(k)) out.set(k, { name: e ? e.name : nm, e });
  }
  (knowData.authors[docId] || []).forEach(a => { const e = knowData.find(a, 'person'); const k = kkey(e ? e.name : a); if (!out.has(k)) out.set(k, { name: e ? e.name : a, e, author: true }); });
  return [...out.values()].slice(0, 12);
}
function suggestConcepts(text, tags) {
  const low = ' ' + kkey(text) + ' ', out = new Map();
  knowData.of('concept').forEach(e => { if (kNames(e).some(n => { const k = kkey(n); return k.length > 2 && low.includes(' ' + k + ' '); })) out.set(kkey(e.name), { name: e.name, e }); });
  splitTags(tags).forEach(t => { const nm = t.replace(/[_-]+/g, ' ').trim(); const e = knowData.find(nm, 'concept'); const k = kkey(e ? e.name : nm); if (nm && !out.has(k)) out.set(k, { name: e ? e.name : nm.charAt(0).toUpperCase() + nm.slice(1), e, tag: true }); });
  return [...out.values()].slice(0, 12);
}

/**
 * Add a note (a highlight) to person and concept notes: suggestions from the passage, a search of
 * all of them, and a new one from what you type. Ticks show what it is already added to.
 */
async function addToDialog(n, onChanged, startKind) {
  try { await ensureKnow(); } catch (e) { fail(e); return; }
  if (!n || !n.id) return;
  let tab = startKind || localGet('ml.addToTab', 'person');
  const text = [n.highlightedText, n.userNotes].filter(Boolean).join('\n');
  modal((box, close) => {
    const q = h('input', { type: 'search', placeholder: 'Search, or type a new name and press Enter' });
    const body = h('div', { class: 'kaddbody' });
    const linked = () => { const l = knowData.linksOf(n.id); return new Set(((tab === 'person' ? l.people : l.concepts) || []).map(kkey)); };
    const toggle = async (name, on) => {
      try {
        const r = await api('knowledge/link', { method: 'POST', json: { highlight: n.id, kind: tab, name, on } });
        knowData.links[n.id] = { people: r.people || [], concepts: r.concepts || [] };
        if (on && !knowData.find(r.name, tab)) await loadKnow();
        toast(on ? `Added to ${r.name}` : `Taken off ${name}`, 1400);
        draw(); onChanged && onChanged();
      } catch (e) { fail(e); }
    };
    const row = (it, isOn) => h('button', { class: 'kaddrow' + (isOn ? ' on' : ''), onclick: () => toggle(it.name, !isOn) },
      h('span', { class: 'kaddtick' }, isOn ? '✓' : '+'), tab === 'person' ? kAvatar(it.e, 22) : null, h('span', { class: 'kaddname' }, it.name),
      h('span', { class: 'muted kaddhint' }, it.e ? (it.author ? 'author of this' : '') : it.tag ? 'from a tag · new' : 'new note'));
    const draw = () => {
      clear(body);
      const on = linked(), terms = norm(q.value).split(/\s+/).filter(Boolean);
      put(body, h('div', { class: 'segsw', style: { marginBottom: '10px' } },
        ['person', 'concept'].map(k => h('button', { class: 'seg' + (tab === k ? ' on' : ''), onclick: () => { tab = k; localSet('ml.addToTab', k); draw(); } }, k === 'person' ? 'Person note' : 'Concept note'))));
      if (terms.length) {
        const all = knowData.of(tab).filter(e => terms.every(t => norm(kNames(e).join(' ')).includes(t))).sort((a, b) => a.name.localeCompare(b.name)).slice(0, 40);
        put(body, h('div', { class: 'label' }, 'Found'), all.map(e => row({ name: e.name, e }, on.has(kkey(e.name)))));
        if (!all.some(e => kkey(e.name) === kkey(q.value))) put(body, row({ name: q.value.trim() }, false));
        return;
      }
      const already = [...on].map(k => knowData.of(tab).find(e => kkey(e.name) === k) || { name: (knowData.linksOf(n.id)[tab === 'person' ? 'people' : 'concepts'] || []).find(x => kkey(x) === k) }).filter(x => x && x.name);
      if (already.length) put(body, h('div', { class: 'label' }, 'Added to'), already.map(e => row({ name: e.name, e: e.kind ? e : null }, true)));
      const sug = (tab === 'person' ? suggestPeople(text, n.documentId) : suggestConcepts(text, n.tags)).filter(x => !on.has(kkey(x.name)));
      put(body, h('div', { class: 'label', style: { marginTop: '8px' } }, 'Suggested from the passage'),
        sug.length ? sug.map(x => row(x, false)) : h('div', { class: 'muted', style: { fontSize: '13px', padding: '4px 0' } }, tab === 'person' ? 'No names found in it. Search above.' : 'No concepts found in it. Search above, or type a new one.'));
      const rest = knowData.of(tab).filter(e => !on.has(kkey(e.name)) && !sug.some(x => kkey(x.name) === kkey(e.name)));
      if (rest.length) put(body, h('div', { class: 'muted', style: { fontSize: '12px', marginTop: '8px' } }, `${rest.length} other ${tab === 'person' ? 'people' : 'concepts'}: search to find them.`));
    };
    q.addEventListener('input', draw);
    q.addEventListener('keydown', e => {
      if (e.key !== 'Enter' || !q.value.trim()) return;
      e.preventDefault();
      const x = knowData.find(q.value, tab);
      toggle(x ? x.name : q.value.trim(), !(x && linked().has(kkey(x.name))));
      q.value = '';
    });
    put(box, h('h2', null, 'Add to…'), h('div', { class: 'quote', style: { maxHeight: '96px', overflow: 'auto', marginBottom: '10px' } }, String(n.highlightedText || n.title || '').slice(0, 500)),
      q, body,
      h('p', { class: 'muted', style: { fontSize: '12px' } }, 'The passage then shows on that page with a link back to its book and page, and its note file gets a people / concepts list, so the base in the Obsidian note finds it too.'),
      h('div', { class: 'foot' }, h('button', { class: 'btn fill', onclick: close }, 'Done')));
    draw();
  });
}

// ------------------------------------------------------------------ graph

/**
 * A graph of covers, round photos and concepts. The layout is worked out once and then stays
 * still (nothing floats, which suits e-ink). Drag to move, wheel or the buttons to zoom.
 * nodes: [{ id, kind: 'doc'|'person'|'concept'|'note', label, href, img, main }], edges: [[a, b, 'author'|'about'|'link']]
 */
const graphLayouts = new Map();
function coverGraph(nodes, edges, go, opts = {}) {
  const N = nodes.length, at = new Map(nodes.map((n, i) => [n.id, i]));
  const E = edges.filter(([a, b]) => at.has(a) && at.has(b) && a !== b).map(([a, b, t]) => [at.get(a), at.get(b), t]);
  const layoutKey = nodes.map(n => n.id).join(',') + '|' + E.map(e => e[0] + '-' + e[1]).join(',');
  let P = graphLayouts.get(layoutKey);
  if (!P) {
    // Seeded start (the same graph is always laid out the same way), then a fixed number of steps.
    let seed = 7; const rnd = () => ((seed = (seed * 16807) % 2147483647) / 2147483647);
    const R = 40 * Math.sqrt(N + 1);
    P = nodes.map((n, i) => n.main ? { x: 0, y: 0 } : { x: (rnd() - .5) * R * 2, y: (rnd() - .5) * R * 2 });
    const deg = new Array(N).fill(0); E.forEach(([a, b]) => { deg[a]++; deg[b]++; });
    const iters = N > 400 ? 160 : N > 150 ? 260 : 360, rep = opts.small ? 1800 : 9000, len = opts.small ? 70 : 150;
    for (let it = 0; it < iters; it++) {
      const cool = 1 - it / iters, F = P.map(() => ({ x: 0, y: 0 }));
      for (let i = 0; i < N; i++) for (let j = i + 1; j < N; j++) {
        let dx = P[i].x - P[j].x, dy = P[i].y - P[j].y; const d2 = Math.max(90, dx * dx + dy * dy);
        if (d2 > 640000) continue;
        const d = Math.sqrt(d2), f = rep / d2; dx /= d; dy /= d;
        F[i].x += dx * f; F[i].y += dy * f; F[j].x -= dx * f; F[j].y -= dy * f;
      }
      E.forEach(([a, b]) => { const dx = P[b].x - P[a].x, dy = P[b].y - P[a].y, d = Math.max(1, Math.hypot(dx, dy)), f = (d - len) * 0.05; F[a].x += dx / d * f; F[a].y += dy / d * f; F[b].x -= dx / d * f; F[b].y -= dy / d * f; });
      const step = 14 * cool + 1;
      P.forEach((p, i) => { if (nodes[i].main) return; const g = deg[i] ? 0.012 : 0.03; p.x += Math.max(-step, Math.min(step, F[i].x - p.x * g)); p.y += Math.max(-step, Math.min(step, F[i].y - p.y * g)); });
    }
    if (graphLayouts.size > 30) graphLayouts.clear();
    graphLayouts.set(layoutKey, P);
  }
  if (opts.onLayout) opts.onLayout(nodes, P, edges);
  const NS = 'http://www.w3.org/2000/svg', el = (t, a) => { const e = document.createElementNS(NS, t); Object.entries(a || {}).forEach(([k, v]) => e.setAttribute(k, v)); return e; };
  const xs = P.map(p => p.x), ys = P.map(p => p.y);
  const box0 = N ? { x: Math.min(...xs) - 60, y: Math.min(...ys) - 50, w: Math.max(...xs) - Math.min(...xs) + 120, h: Math.max(...ys) - Math.min(...ys) + 110 } : { x: -100, y: -100, w: 200, h: 200 };
  if (opts.small) { box0.w = Math.max(box0.w, 240); box0.h = Math.max(box0.h, 200); }
  let vb = Object.assign({}, box0);
  const svg = el('svg', { class: 'kgraph' + (opts.small ? ' small' : ''), viewBox: `${vb.x} ${vb.y} ${vb.w} ${vb.h}` });
  const defs = el('defs'); const cp = el('clipPath', { id: 'kgcirc', clipPathUnits: 'objectBoundingBox' }); put(cp, el('circle', { cx: .5, cy: .5, r: .5 })); put(defs, cp); put(svg, defs);
  const lines = el('g', { class: 'kgedges' });
  E.forEach(([a, b, t]) => put(lines, el('line', { x1: P[a].x, y1: P[a].y, x2: P[b].x, y2: P[b].y, class: 'kge ' + (t || ''), 'data-a': a, 'data-b': b })));
  put(svg, lines);
  const short = s => s.length > 26 ? s.slice(0, 24) + '…' : s;
  // On the tablet a tap selects: its neighbours stay black, the rest turns grey, and a panel offers to open it.
  const tapSelect = !!window.TABLETAPP && !opts.small, gs = [];
  let panel = null;
  const neighbours = i => { const s = new Set([i]); E.forEach(([a, b]) => { if (a === i) s.add(b); if (b === i) s.add(a); }); return s; };
  const unselect = () => {
    svg.classList.remove('focus', 'only'); gs.forEach(g => g.classList.remove('sel', 'near'));
    lines.querySelectorAll('line').forEach(l => l.classList.remove('near'));
    if (panel) { panel.remove(); panel = null; }
  };
  const select = i => {
    unselect();
    const near = neighbours(i), n = nodes[i];
    svg.classList.add('focus');
    near.forEach(k => gs[k].classList.add(k === i ? 'sel' : 'near'));
    lines.querySelectorAll('line').forEach(l => { if (+l.dataset.a === i || +l.dataset.b === i) l.classList.add('near'); });
    const kindName = { doc: 'Book or article', person: 'Person', concept: 'Concept', note: 'Freehand note', page: 'Overview page' }[n.kind] || 'Note';
    let only = false;
    const onlyBtn = h('button', { class: 'btn', onclick: () => { only = !only; svg.classList.toggle('only', only); onlyBtn.textContent = only ? 'Show everything' : 'Only its neighbourhood'; } }, 'Only its neighbourhood');
    panel = h('div', { class: 'kgpanel' },
      h('div', { class: 'kgpanelname' }, h('b', null, n.label), h('span', { class: 'muted' }, ` · ${kindName} · ${near.size - 1} linked`)),
      h('div', { class: 'kgpanelacts' },
        n.href ? h('button', { class: 'btn fill', onclick: () => go(n.href) }, 'Open') : null, onlyBtn,
        h('button', { class: 'btn quiet', onclick: unselect }, 'Close')));
    if (svg.parentNode) svg.parentNode.append(panel);
  };
  nodes.forEach((n, i) => {
    const g = el('g', { class: 'kgn ' + n.kind + (n.main ? ' main' : ''), transform: `translate(${P[i].x},${P[i].y})` });
    const big = n.main ? 1.35 : 1;
    if (n.kind === 'doc') {
      const w = 26 * big, hh = 38 * big;
      put(g, el('rect', { x: -w / 2 - 1, y: -hh / 2 - 1, width: w + 2, height: hh + 2, class: 'kgframe' }));
      if (n.img) { const im = el('image', { href: n.img, x: -w / 2, y: -hh / 2, width: w, height: hh, preserveAspectRatio: 'xMidYMid slice' }); im.addEventListener('error', () => im.remove()); put(g, im); }
      const t = el('text', { y: hh / 2 + 11, 'text-anchor': 'middle' }); t.textContent = short(n.label); put(g, t);
    } else if (n.kind === 'person') {
      const r = 15 * big;
      put(g, el('circle', { r: r + 1, class: 'kgframe' }));
      const ini = el('text', { y: 4, 'text-anchor': 'middle', class: 'kgini' }); ini.textContent = n.label.split(/\s+/).map(w => w[0]).filter(Boolean).slice(0, 2).join('').toUpperCase(); put(g, ini);
      if (n.img) { const im = el('image', { href: n.img, x: -r, y: -r, width: r * 2, height: r * 2, preserveAspectRatio: 'xMidYMid slice', 'clip-path': 'url(#kgcirc)' }); im.addEventListener('error', () => im.remove()); put(g, im); }
      const t = el('text', { y: r + 12, 'text-anchor': 'middle' }); t.textContent = short(n.label); put(g, t);
    } else {
      // A box around the word (its width estimated, so nothing has to be measured on screen).
      const label = short(n.label), w = Math.max(30, label.length * 5.4 + 12) * (n.main ? 1.2 : 1);
      put(g, el('rect', { x: -w / 2, y: -9, width: w, height: 18, rx: n.kind === 'concept' ? 0 : 8, class: 'kgframe' }));
      const t = el('text', { y: 3.5, 'text-anchor': 'middle', class: 'kglabel' }); t.textContent = label; put(g, t);
    }
    const tt = el('title'); tt.textContent = n.label + (n.sub ? ' · ' + n.sub : ''); put(g, tt);
    gs.push(g);
    if (tapSelect) g.addEventListener('click', e => { e.stopPropagation(); if (!svg.dataset.moved) select(i); });
    else if (n.href && !n.main) g.addEventListener('click', () => { if (!svg.dataset.moved) go(n.href); });
    put(svg, g);
  });
  // Move and zoom by changing what part of the drawing is shown.
  const set = () => svg.setAttribute('viewBox', `${vb.x} ${vb.y} ${vb.w} ${vb.h}`);
  const zoom = (k, cx, cy) => { cx = cx == null ? vb.x + vb.w / 2 : cx; cy = cy == null ? vb.y + vb.h / 2 : cy; vb = { x: cx - (cx - vb.x) * k, y: cy - (cy - vb.y) * k, w: vb.w * k, h: vb.h * k }; set(); };
  if (!opts.small) {
    svg.addEventListener('wheel', e => { e.preventDefault(); const r = svg.getBoundingClientRect(); zoom(e.deltaY > 0 ? 1.2 : 1 / 1.2, vb.x + (e.clientX - r.left) / r.width * vb.w, vb.y + (e.clientY - r.top) / r.height * vb.h); }, { passive: false });
    let drag = null;
    // Two fingers pinch to zoom; one finger (or the mouse) moves.
    const touches = new Map(); let pinch = null;
    const spread = () => { const [a, b] = [...touches.values()]; return { d: Math.hypot(a.x - b.x, a.y - b.y), x: (a.x + b.x) / 2, y: (a.y + b.y) / 2 }; };
    svg.style.touchAction = 'none';
    svg.addEventListener('pointerdown', e => {
      touches.set(e.pointerId, { x: e.clientX, y: e.clientY });
      if (touches.size === 2) { pinch = Object.assign(spread(), { vb: Object.assign({}, vb) }); drag = null; svg.dataset.moved = '1'; return; }
      drag = { x: e.clientX, y: e.clientY, vb: Object.assign({}, vb) }; delete svg.dataset.moved;
    });
    const lift = e => { touches.delete(e.pointerId); if (touches.size < 2) pinch = null; };
    svg.addEventListener('pointercancel', e => { lift(e); drag = null; });
    if (tapSelect) svg.addEventListener('click', () => { if (!svg.dataset.moved) unselect(); });
    svg.addEventListener('pointermove', e => {
      if (touches.has(e.pointerId)) touches.set(e.pointerId, { x: e.clientX, y: e.clientY });
      if (pinch && touches.size === 2) {
        const s = spread(), r = svg.getBoundingClientRect(), k = pinch.d / Math.max(10, s.d);
        const cx = pinch.vb.x + (pinch.x - r.left) / r.width * pinch.vb.w, cy = pinch.vb.y + (pinch.y - r.top) / r.height * pinch.vb.h;
        vb = { x: cx - (cx - pinch.vb.x) * k - (s.x - pinch.x) / r.width * pinch.vb.w * k, y: cy - (cy - pinch.vb.y) * k - (s.y - pinch.y) / r.height * pinch.vb.h * k, w: pinch.vb.w * k, h: pinch.vb.h * k };
        set(); return;
      }
      if (!drag) return; const r = svg.getBoundingClientRect(), dx = (e.clientX - drag.x) / r.width * vb.w, dy = (e.clientY - drag.y) / r.height * vb.h;
      if (Math.abs(e.clientX - drag.x) + Math.abs(e.clientY - drag.y) > 6) { svg.dataset.moved = '1'; if (!svg.hasPointerCapture(e.pointerId)) svg.setPointerCapture(e.pointerId); }
      if (svg.dataset.moved) { vb.x = drag.vb.x - dx; vb.y = drag.vb.y - dy; set(); }
    });
    svg.addEventListener('pointerup', e => { lift(e); drag = null; if (!touches.size) setTimeout(() => delete svg.dataset.moved, 0); });
    return h('div', { class: 'kgwrap' }, svg, h('div', { class: 'kgzoom' },
      h('button', { class: 'btn', title: 'Zoom in', onclick: () => zoom(1 / 1.4) }, '+'), h('button', { class: 'btn', title: 'Zoom out', onclick: () => zoom(1.4) }, '−'),
      h('button', { class: 'btn', title: 'Show all', onclick: () => { vb = Object.assign({}, box0); set(); } }, 'Fit')));
  }
  return svg;
}

/** The pieces of the graph: nodes for books, people, concepts and freehand notes, and what joins them. */
function knowGraphData(opt) {
  const nodes = new Map(), edges = [];
  const docs = Object.values(notesCache.docs);
  const passOf = new Map();   // doc id → { people: Set, concepts: Set }
  notesCache.list.forEach(n => {
    const l = knowData.links[n.id]; if (!l) return;
    const p = passOf.get(n.documentId) || { people: new Set(), concepts: new Set() }; passOf.set(n.documentId, p);
    (l.people || []).forEach(x => p.people.add(x)); (l.concepts || []).forEach(x => p.concepts.add(x));
  });
  const docNode = d => { const id = 'd' + d.id; if (!nodes.has(id)) nodes.set(id, { id, kind: 'doc', label: d.title, sub: d.displayAuthor || d.author, href: d.highlights ? `#/notes/b/${d.id}` : `#/book/${d.id}`, img: coverUrl(d) }); return id; };
  const entNode = e => { const id = e.kind[0] + ':' + e.name; if (!nodes.has(id)) nodes.set(id, { id, kind: e.kind, label: e.name, href: kHref(e), img: e.kind === 'person' ? kPhotoUrl(e) : '' }); return id; };
  if (opt.docs) docs.forEach(d => {
    if (d.placeholder || d.folder) return;
    const p = passOf.get(d.id);
    if (opt.withNotes && !(d.highlights > 0) && !p) return;
    const id = docNode(d);
    if (opt.people) knowData.authorsOf(d).forEach(a => { if (!a.missing) edges.push([id, entNode(a), 'author']); });
    if (p) {
      if (opt.people) p.people.forEach(x => { const e = knowData.find(x, 'person'); if (e) edges.push([id, entNode(e), 'about']); });
      if (opt.concepts) p.concepts.forEach(x => { const e = knowData.find(x, 'concept'); if (e) edges.push([id, entNode(e), 'about']); });
    }
  });
  // Links written in people, concepts and freehand notes.
  knowData.entries.forEach(e => {
    if (!opt[e.kind === 'person' ? 'people' : e.kind === 'concept' ? 'concepts' : 'notes']) return;
    const outs = [];
    for (const m of String(e.writing || '').matchAll(NOTE_LINK)) {
      const t = knowData.find(m[1]);
      if (t && t !== e && opt[t.kind === 'person' ? 'people' : t.kind === 'concept' ? 'concepts' : 'notes']) outs.push(entNode(t));
      else if (!t && opt.docs && vault.idx) { const n = vault.idx.resolve(m[1], null); if (n && notesCache.docs[n.documentId]) outs.push(docNode(notesCache.docs[n.documentId])); }
    }
    if (outs.length || (e.kind !== 'person' && (e.writing || '').trim()) || e.kind === 'note' || (e.kind === 'concept')) { const id = entNode(e); outs.forEach(o => edges.push([id, o, 'link'])); }
  });
  return { nodes: [...nodes.values()], edges };
}

function knowGraphPage(mid, right, go) {
  const opt = Object.assign({ docs: true, people: true, concepts: true, notes: true, withNotes: true }, JSON.parse(localGet('ml.kGraph', '{}')));
  const box = h('div');
  let last = null;
  const draw = () => {
    clear(box);
    const { nodes, edges } = knowGraphData(opt);
    if (!nodes.length) { put(box, h('div', { class: 'muted', style: { padding: '30px 0' } }, 'Nothing to show with these choices.')); return; }
    if (nodes.length > 900) put(box, h('div', { class: 'muted', style: { marginBottom: '6px' } }, `${nodes.length} items: that is a lot to lay out. Tick “Only books with notes” or leave out people to make it lighter.`));
    put(box, coverGraph(nodes.slice(0, 1200), edges, go, { onLayout: (n, P, e) => { last = { n, P, e }; } }));
    put(box, h('div', { class: 'muted', style: { fontSize: '12px', marginTop: '6px' } }, `${nodes.length} items · ${edges.length} links. Solid: wrote it · dashed: a passage is about it · dotted: linked in your writing.`));
  };
  const tick = (k, label) => h('label', { class: 'kcheck' }, h('input', { type: 'checkbox', checked: opt[k], onchange: e => { opt[k] = e.target.checked; localSet('ml.kGraph', JSON.stringify(opt)); draw(); } }), ' ', label);
  mid.classList.add('kgmid');
  put(mid, h('div', { class: 'kghead' }, h('h1', { class: 'nvtitle', style: { margin: 0 } }, 'Graph'),
    h('div', { class: 'kgopts' }, tick('docs', 'Books and articles'), tick('withNotes', 'Only those with notes'), tick('people', 'People'), tick('concepts', 'Concepts'), tick('notes', 'Freehand notes')),
    h('div', { class: 'nvacts' },
      h('button', { class: 'btn', title: 'Save this layout as Pages/Graph.canvas, to rearrange here or in Obsidian', onclick: () => last ? saveGraphCanvas(last.n, last.P, last.e, go) : toast('Nothing laid out yet') }, 'Save as canvas'),
      h('button', { class: 'btn', onclick: () => go('#/notes/canvases') }, 'Canvases'))), box);
  draw();
  put(right, h('div', { class: 'label' }, 'How to read it'),
    h('p', { class: 'muted', style: { fontSize: '12px' } }, 'Books and articles are their covers, people their photos (or initials), concepts and freehand notes their names. Click one to open it. Drag to move around; use the wheel or + and − to zoom.'),
    h('p', { class: 'muted', style: { fontSize: '12px' } }, 'The layout is worked out once and then stays still, so it does not flicker on the tablet’s screen.'));
}

/** The neighbourhood of one person, concept or freehand note, for the right-hand column. */
function localGraph(e, go) {
  const nodes = new Map(), edges = [];
  const add = n => { if (!nodes.has(n.id)) nodes.set(n.id, n); return n.id; };
  const me = add({ id: 'me', kind: e.kind, label: e.name, main: true, img: e.kind === 'person' ? kPhotoUrl(e) : '' });
  const ent = x => add({ id: x.kind[0] + ':' + x.name, kind: x.kind, label: x.name, href: kHref(x), img: x.kind === 'person' ? kPhotoUrl(x) : '' });
  const doc = d => add({ id: 'd' + d.id, kind: 'doc', label: d.title, href: d.highlights ? `#/notes/b/${d.id}` : `#/book/${d.id}`, img: coverUrl(d) });
  if (e.kind === 'person') knowData.works(e).slice(0, 24).forEach(d => {
    const id = doc(d); edges.push([me, id, 'author']);
    knowData.authorsOf(d).forEach(a => { if (!a.missing && a !== e && nodes.size < 40) edges.push([id, ent(a), 'author']); });
  });
  if (e.kind !== 'note') knowData.passages(e).forEach(n => {
    const d = notesCache.docs[n.documentId]; if (!d || nodes.size > 40) return;
    edges.push([me, doc(d), 'about']);
    const l = knowData.links[n.id] || {};
    ((e.kind === 'person' ? l.concepts : l.people) || []).forEach(x => { const t = knowData.find(x, e.kind === 'person' ? 'concept' : 'person'); if (t) edges.push(['d' + d.id, ent(t), 'about']); });
  });
  for (const m of String(e.writing || '').matchAll(NOTE_LINK)) { const t = knowData.find(m[1]); if (t && t !== e) edges.push([me, ent(t), 'link']); }
  knowData.mentions(e).entries.forEach(x => edges.push([ent(x), me, 'link']));
  if (nodes.size < 2) return h('div', { class: 'muted', style: { fontSize: '12px' } }, 'Nothing linked yet.');
  return coverGraph([...nodes.values()], edges, go, { small: true });
}
