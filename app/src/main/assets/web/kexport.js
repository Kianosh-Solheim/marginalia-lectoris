/* Marginalia Lectoris — export from the notes view, the People view and the Concepts view, with
 * what the exported notes link to (their "child items"), as Markdown ready for Obsidian (.zip) or
 * as a small website in one HTML file. Before anything is made, a checklist shows everything that
 * will go out; untick what should stay behind.
 *
 * Items: { t: 'person' | 'concept' | 'note' | 'doc' | 'hl', k: name or id }.
 */

const KX_TYPES = [['person', 'People'], ['concept', 'Concepts'], ['note', 'Freehand notes'], ['doc', 'Books and articles'], ['hl', 'Notes on passages']];
const kxKey = it => it.t + ':' + it.k;

/** What an item links to: a person's works and passages, a book's authors and notes, a note's book and people… */
function kxChildren(it) {
  const K = knowData, out = [];
  const writingLinks = text => {
    for (const m of String(text || '').matchAll(NOTE_LINK)) {
      const e = K.find(m[1]);
      if (e) out.push({ t: e.kind, k: e.name });
      else if (vault && vault.idx) { const n = vault.idx.resolve(m[1], null); if (n) out.push({ t: 'hl', k: n.id }); }
    }
  };
  if (it.t === 'person' || it.t === 'concept' || it.t === 'note') {
    const e = K.find(it.k, it.t); if (!e) return out;
    if (e.kind === 'person') K.works(e).forEach(d => out.push({ t: 'doc', k: d.id }));
    if (e.kind !== 'note') K.passages(e).forEach(n => { out.push({ t: 'hl', k: n.id }); out.push({ t: 'doc', k: n.documentId }); });
    writingLinks(e.writing);
  } else if (it.t === 'doc') {
    const d = notesCache.docs[it.k]; if (!d) return out;
    K.authorsOf(d).forEach(a => { if (!a.missing) out.push({ t: 'person', k: a.name }); });
    notesCache.list.filter(n => n.documentId === d.id).forEach(n => out.push({ t: 'hl', k: n.id }));
  } else if (it.t === 'hl') {
    const n = notesCache.list.find(x => x.id === it.k); if (!n) return out;
    out.push({ t: 'doc', k: n.documentId });
    const l = K.links[n.id] || {};
    (l.people || []).forEach(x => { const e = K.find(x, 'person'); if (e) out.push({ t: 'person', k: e.name }); });
    (l.concepts || []).forEach(x => { const e = K.find(x, 'concept'); if (e) out.push({ t: 'concept', k: e.name }); });
    writingLinks(n.userNotes);
  }
  return out;
}

function kxLabel(it) {
  if (it.t === 'doc') { const d = notesCache.docs[it.k]; return d ? d.title : 'Book ' + it.k; }
  if (it.t === 'hl') { const n = notesCache.list.find(x => x.id === it.k); return n ? (n.title || 'Untitled') + ' · ' + n.documentTitle : 'Note ' + it.k; }
  return it.k;
}

/**
 * The export dialog. [start] is what was asked for (null: everything with notes, all people,
 * concepts and freehand notes).
 */
async function knowExportDialog(start) {
  try { await ensureKnow(); if (!notesCache) { const [lib, all] = await Promise.all([loadLibrary(), api('highlights')]); notesCache = { docs: Object.fromEntries(lib.map(d => [d.id, d])), list: all.highlights || [] }; } } catch (e) { fail(e); return; }
  if (!start) start = knowData.entries.map(e => ({ t: e.kind, k: e.name }))
    .concat(Object.values(notesCache.docs).filter(d => d.highlights > 0).map(d => ({ t: 'doc', k: d.id })))
    .concat(notesCache.list.map(n => ({ t: 'hl', k: n.id })));
  let format = localGet('ml.kxFormat', 'md'), withLinks = localGet('ml.kxLinks', '1') === '1', withFiles = false;
  const off = new Set();
  modal((box, close) => {
    const list = h('div', { class: 'kxlist' });
    const items = () => {
      const seen = new Map(); start.forEach(it => seen.set(kxKey(it), it));
      if (withLinks) start.forEach(it => kxChildren(it).forEach(c => { if (!seen.has(kxKey(c))) seen.set(kxKey(c), Object.assign({ child: true }, c)); }));
      return [...seen.values()];
    };
    const draw = () => {
      clear(list);
      const all = items();
      KX_TYPES.forEach(([t, title]) => {
        const group = all.filter(it => it.t === t); if (!group.length) return;
        const onCount = group.filter(it => !off.has(kxKey(it))).length;
        const allBox = h('input', { type: 'checkbox', checked: onCount === group.length, onchange: e => { group.forEach(it => e.target.checked ? off.delete(kxKey(it)) : off.add(kxKey(it))); draw(); } });
        if (onCount > 0 && onCount < group.length) allBox.indeterminate = true;
        const details = h('details', { open: group.length <= 12 },
          h('summary', { class: 'kxhead' }, h('label', { onclick: e => e.stopPropagation() }, allBox, ' ', h('b', null, title)), h('span', { class: 'muted' }, ` ${onCount} of ${group.length}`)),
          group.sort((a, b) => kxLabel(a).localeCompare(kxLabel(b))).map(it => h('label', { class: 'kxrow' },
            h('input', { type: 'checkbox', checked: !off.has(kxKey(it)), onchange: e => { if (e.target.checked) off.delete(kxKey(it)); else off.add(kxKey(it)); draw(); } }),
            h('span', { class: 'kxname' }, kxLabel(it)), it.child ? h('span', { class: 'muted kxhint' }, 'linked') : null)));
        put(list, details);
      });
      const n = all.filter(it => !off.has(kxKey(it))).length;
      go.textContent = n ? `Export ${n} item${n === 1 ? '' : 's'}` : 'Nothing ticked';
      go.disabled = !n;
      filesRow.hidden = format !== 'md';
    };
    const radio = (v, t, sub) => h('label', { class: 'kxfmt' }, h('input', { type: 'radio', name: 'kxfmt', checked: format === v, onchange: () => { format = v; localSet('ml.kxFormat', v); draw(); } }), ' ', h('b', null, t), h('div', { class: 'muted' }, sub));
    const filesRow = h('label', { class: 'kcheck' }, h('input', { type: 'checkbox', onchange: e => { withFiles = e.target.checked; } }), ' Include the book files (PDF / EPUB) — can be large');
    const go = h('button', { class: 'btn fill', onclick: async () => {
      const chosen = items().filter(it => !off.has(kxKey(it)));
      close();
      try { if (format === 'md') await kxMarkdown(chosen, withFiles); else await kxHtml(chosen); } catch (e) { fail(e); }
    } }, 'Export');
    put(box, h('h2', null, 'Export'),
      h('div', { class: 'kxfmts' }, radio('md', 'Markdown for Obsidian (.zip)', 'Authors, Concepts, Notes and the book folders, with front matter, [[links]] and the bases kept. Unpack into your vault.'),
        radio('html', 'Website (one HTML file)', 'Click from note to person to concept to book. Opens in any browser, also offline.')),
      h('label', { class: 'kcheck', style: { margin: '10px 0 2px' } }, h('input', { type: 'checkbox', checked: withLinks, onchange: e => { withLinks = e.target.checked; localSet('ml.kxLinks', withLinks ? '1' : '0'); draw(); } }),
        ' Include linked items (what these link to, so the links still work)'),
      filesRow,
      h('div', { class: 'label', style: { marginTop: '12px' } }, 'What goes out — untick to leave out'), list,
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), go));
    draw();
  });
}

// ------------------------------------------------------------------ helpers

async function kxFetch(path, as = 'text') {
  const r = await fetch(path.startsWith('/') ? path : '/api/' + path, { credentials: 'same-origin' });
  if (!r.ok) throw new Error('Could not fetch ' + path + ' (' + r.status + ')');
  return as === 'blob' ? r.blob() : r.text();
}
/** A picture → a smaller one (JPEG data URL, or a blob of [type]). */
function kxShrink(blob, max, type) {
  return new Promise(res => {
    const url = URL.createObjectURL(blob), img = new Image();
    img.onload = () => {
      const k = Math.min(1, max / Math.max(img.naturalWidth || 1, img.naturalHeight || 1));
      const c = document.createElement('canvas'); c.width = Math.max(1, Math.round(img.naturalWidth * k)); c.height = Math.max(1, Math.round(img.naturalHeight * k));
      const g = c.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, c.width, c.height); g.drawImage(img, 0, 0, c.width, c.height); URL.revokeObjectURL(url);
      if (type) c.toBlob(b => res(b), type, 0.86); else res(c.toDataURL('image/jpeg', 0.82));
    };
    img.onerror = () => { URL.revokeObjectURL(url); res(null); };
    img.src = url;
  });
}
const kxFolder = d => /article/i.test(d.category) ? 'Articles' : 'Books';
const kxCoverName = d => (d.title || 'Book').replace(/[\/\\?%*:|"<>]/g, '-').trim().replace(/-+/g, '-') + ' - front cover.WebP';
function kxSave(blob, name) {
  const a = h('a', { href: URL.createObjectURL(blob), download: name });
  put(document.body, a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(a.href), 8000);
}

// ------------------------------------------------------------------ Markdown

async function kxMarkdown(chosen, withFiles) {
  const zip = new JSZip(), total = chosen.length; let done = 0;
  const tick = () => { if (++done % 5 === 0 || done === total) toast(`Preparing… ${done} of ${total}`, 0); };
  const docFolder = new Map(), taken = new Map();
  const folderOf = d => { if (!docFolder.has(d.id)) docFolder.set(d.id, zip.folder(kxFolder(d)).folder(mdName(d.title))); return docFolder.get(d.id); };
  const unique = (d, name) => { const s = taken.get(d.id) || new Set(); taken.set(d.id, s); let f = name, k = 2; while (s.has(f.toLowerCase())) f = name + ' (' + k++ + ')'; s.add(f.toLowerCase()); return f; };
  for (const it of chosen) {
    try {
      if (it.t === 'person' || it.t === 'concept' || it.t === 'note') {
        const e = knowData.find(it.k, it.t); if (!e) continue;
        const dir = { person: 'Authors', concept: 'Concepts', note: 'Notes' }[e.kind];
        zip.folder(dir).file(e.name + '.md', await kxFetch(kPath(e)));
        if (e.kind === 'person' && e.photo) {
          const name = linkName(kStr(e, 'photo')).split('/').pop() || e.name + '.jpg';
          zip.folder('Authors').folder('Photos').file(name, await kxFetch(kPhotoUrl(e), 'blob'));
        }
      } else if (it.t === 'doc') {
        const d = notesCache.docs[it.k]; if (!d) continue;
        const moc = await kxFetch(`doc/${d.id}/export/moc`);
        folderOf(d).file(unique(d, mdName('Notes on ' + d.title)) + '.md', moc);
        try { const c = await kxFetch(coverUrl(d), 'blob'); const w = await kxShrink(c, 1200, 'image/webp'); if (w) folderOf(d).file(kxCoverName(d), w); } catch (_) {}
        if (withFiles && canRead(d)) {
          const from = (moc.match(/^From:\s*"\[\[(.+?)\]\]"/m) || [])[1] || mdName(d.title) + (isPdf(d) ? '.PDF' : '.EPUB');
          try { folderOf(d).file(from, await kxFetch(`doc/${d.id}/file?download=1`, 'blob')); } catch (e) { console.warn(e); }
        }
      } else if (it.t === 'hl') {
        const n = notesCache.list.find(x => x.id === it.k); if (!n) continue;
        const d = notesCache.docs[n.documentId] || { id: n.documentId, title: n.documentTitle || 'Book', category: '' };
        folderOf(d).file(unique(d, mdName(n.title)) + '.md', await noteMd(n));
      }
    } catch (e) { console.warn('Export: left out', it, e); }
    tick();
  }
  zip.file('README.md', '# Marginalia export\n\nUnpack into your Obsidian vault. People are in Authors, ideas in Concepts, your own notes in Notes, and each book or article in its own folder under Books or Articles.\n\nPerson and concept notes contain an embedded base (a `base` code block); it needs the Bases core plugin, which is on by default.\n');
  const blob = await zip.generateAsync({ type: 'blob', compression: 'DEFLATE' });
  kxSave(blob, 'Marginalia - ' + new Date().toISOString().slice(0, 10) + ' - Obsidian.zip');
  toast('Unpack the zip into your vault', 3500);
}

// ------------------------------------------------------------------ HTML site

async function kxHtml(chosen) {
  const has = new Set(chosen.map(kxKey));
  const pages = [], imgs = {};
  const total = chosen.length; let done = 0;
  const tick = () => { if (++done % 5 === 0 || done === total) toast(`Preparing… ${done} of ${total}`, 0); };
  const pid = it => (it.t === 'hl' ? 'n' : it.t === 'doc' ? 'b' : it.t[0]) + '-' + String(it.k).toLowerCase().replace(/[^\p{L}\p{N}]+/gu, '-').replace(/^-|-$/g, '');
  const ref = it => has.has(kxKey(it)) ? pid(it) : null;
  const entRef = (name, kind) => { const e = knowData.find(name, kind); return e ? { name: e.name, id: ref({ t: e.kind, k: e.name }) } : { name, id: null }; };
  const img = async (key, url, max) => { if (key in imgs) return key; try { const b = await kxFetch(url, 'blob'); const d = await kxShrink(b, max); if (d) imgs[key] = d; } catch (_) {} return imgs[key] ? key : ''; };
  // Links in text: [[Title]] → a page in the site when it is there.
  const linkMap = {};
  chosen.forEach(it => {
    if (it.t === 'hl') { const n = notesCache.list.find(x => x.id === it.k); if (n && n.title) linkMap[kkey(n.title)] = pid(it); }
    else if (it.t !== 'doc') { const e = knowData.find(it.k, it.t); if (e) kNames(e).forEach(x => { linkMap[kkey(x)] = pid(it); }); }
  });
  for (const it of chosen) {
    try {
      if (it.t === 'person' || it.t === 'concept' || it.t === 'note') {
        const e = knowData.find(it.k, it.t); if (!e) continue;
        const p = { id: pid(it), type: e.kind, title: e.name, text: e.writing || '' };
        if (e.kind === 'person') {
          p.photo = (e.photo || e.photoUrl) ? await img('p:' + e.name, kPhotoUrl(e), 320) : '';
          p.facts = [kLife(e), kStr(e, 'nationality'), kStr(e, 'field')].filter(Boolean).join(' · ');
          p.contact = [kStr(e, 'contact'), kStr(e, 'website')].filter(Boolean).join(' · ');
          p.aliases = kList(e, 'aliases');
          p.works = knowData.works(e).sort((a, b) => String(a.year || '9999').localeCompare(String(b.year || '9999'))).map(d => ({ title: d.title, year: d.year || '', id: ref({ t: 'doc', k: d.id }) }));
        }
        if (e.kind !== 'note') p.passages = knowData.passages(e).filter(n => has.has('hl:' + n.id)).map(n => pid({ t: 'hl', k: n.id }));
        pages.push(p);
      } else if (it.t === 'doc') {
        const d = notesCache.docs[it.k]; if (!d) continue;
        pages.push({ id: pid(it), type: 'doc', title: d.title, year: d.year || '', cover: await img('c:' + d.id, coverUrl(d), 360),
          authors: knowData.authorsOf(d).map(a => a.missing ? { name: a.name, id: null } : { name: a.name, id: ref({ t: 'person', k: a.name }) }),
          notes: notesCache.list.filter(n => n.documentId === d.id && has.has('hl:' + n.id)).sort((a, b) => a.pageNumber - b.pageNumber).map(n => pid({ t: 'hl', k: n.id })) });
      } else if (it.t === 'hl') {
        const n = notesCache.list.find(x => x.id === it.k); if (!n) continue;
        const l = knowData.links[n.id] || {}, d = notesCache.docs[n.documentId];
        pages.push({ id: pid(it), type: 'hl', title: n.title || 'Untitled', quote: n.highlightedText || '', text: n.userNotes || '', color: n.colorHex || '',
          place: [n.chapterTitle, n.printedPageLabel ? 'p. ' + n.printedPageLabel : ''].filter(Boolean).join(' · '),
          source: { name: n.documentTitle, id: ref({ t: 'doc', k: n.documentId }), author: n.documentAuthor || '', year: d && d.year || '' },
          people: (l.people || []).map(x => entRef(x, 'person')), concepts: (l.concepts || []).map(x => entRef(x, 'concept')), tags: splitTags(n.tags) });
      }
    } catch (e) { console.warn('Export: left out', it, e); }
    tick();
  }
  let prefs = { name: '' }; try { prefs = await exportPrefs(); } catch (_) {}
  const title = (prefs.name ? prefs.name + '’s notes' : 'Notes') + ' — ' + new Date().toLocaleDateString(undefined, { year: 'numeric', month: 'long', day: 'numeric' });
  const html = kxSiteHtml(title, pages, imgs, linkMap);
  kxSave(new Blob([html], { type: 'text/html;charset=utf-8' }), 'Marginalia - ' + new Date().toISOString().slice(0, 10) + '.html');
  toast('Saved the site (one HTML file)', 3000);
}

/** The site: the pages as data, and a few lines of script that show one page at a time (#id). */
function kxSiteHtml(title, pages, imgs, linkMap) {
  const data = JSON.stringify({ title, pages, imgs, links: linkMap }).replace(/</g, '\\u003c');
  const css = `
:root{--ink:#111;--paper:#fff;--grey:#555;--rule:#ddd;--wash:#f5f5f4;--link:#3730a3}
@media (prefers-color-scheme:dark){:root{--ink:#eee;--paper:#141414;--grey:#aaa;--rule:#333;--wash:#1e1e1e;--link:#a5b4fc}}
*{box-sizing:border-box}body{margin:0;background:var(--paper);color:var(--ink);font:16px/1.55 "Iowan Old Style",Palatino,Georgia,serif}
header{border-bottom:2px solid var(--ink);padding:14px 22px;display:flex;gap:16px;align-items:baseline;flex-wrap:wrap}
header a{color:inherit;text-decoration:none;font-weight:700;font-size:20px}nav a{margin-right:14px;color:var(--grey);font:13px system-ui,sans-serif;text-transform:uppercase;letter-spacing:.05em}
main{max-width:760px;margin:0 auto;padding:26px 22px 80px}h1{font-size:30px;line-height:1.2;margin:0 0 10px}h2{font-size:20px;margin:28px 0 8px;border-bottom:1px solid var(--rule);padding-bottom:4px}
a{color:var(--link)}.muted{color:var(--grey);font-size:14px}.missing{color:var(--grey);border-bottom:1px dashed var(--grey)}
blockquote{margin:12px 0;padding-left:14px;border-left:3px solid var(--ink);white-space:pre-wrap}
.person{display:flex;gap:20px;align-items:center}.av{width:110px;height:110px;border-radius:50%;object-fit:cover;border:1px solid var(--ink);flex:none;background:var(--wash);display:flex;align-items:center;justify-content:center;font-size:36px;color:var(--grey)}
.cover{width:120px;border:1px solid var(--rule);box-shadow:3px 3px 0 var(--ink);float:right;margin:0 0 12px 18px}
.list a{display:block;padding:4px 0}.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(200px,1fr));gap:8px}.card{display:flex;gap:10px;align-items:center;padding:8px;border:1px solid var(--rule);text-decoration:none;color:inherit}
.card img,.card .ini{width:44px;height:44px;border-radius:50%;object-fit:cover;flex:none;background:var(--wash);display:flex;align-items:center;justify-content:center;color:var(--grey)}
.pass{padding:10px 0;border-bottom:1px solid var(--rule)}.pass blockquote{font-size:15px}.chip{display:inline-block;margin-right:8px}
.text p{margin:0 0 .8em}.tags span{font:12px ui-monospace,monospace;margin-right:6px;color:var(--grey)}`;
  const script = `
const D=${data};const byId=Object.fromEntries(D.pages.map(p=>[p.id,p]));
const esc=s=>String(s||'').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
const key=s=>String(s||'').toLowerCase().normalize('NFKD').replace(/[\\u0300-\\u036f]/g,'').replace(/[^\\p{L}\\p{N}]+/gu,' ').trim();
const a=(id,t)=>id&&byId[id]?'<a href="#'+id+'">'+esc(t)+'</a>':'<span class="missing">'+esc(t)+'</span>';
function md(s){s=esc(s).replace(/\\[\\[([^\\]|]+)(?:\\|([^\\]]+))?\\]\\]/g,(m,t,shown)=>a(D.links[key(t)],shown||t)).replace(/\\*\\*([^*]+)\\*\\*/g,'<b>$1</b>').replace(/\\*([^*\\n]+)\\*/g,'<i>$1</i>');
return s.split(/\\n{2,}/).map(p=>/^#{1,4} /.test(p)?'<h3>'+p.replace(/^#+ /,'')+'</h3>':'<p>'+p.replace(/\\n/g,'<br>')+'</p>').join('')}
const ini=t=>esc(String(t).split(/\\s+/).map(w=>w[0]).filter(Boolean).slice(0,2).join('').toUpperCase());
const LABEL={person:'People',concept:'Concepts',note:'Freehand notes',doc:'Books and articles',hl:'Notes'};
function home(){let h='<h1>'+esc(D.title)+'</h1>';for(const t of ['person','concept','note','doc','hl']){const ps=D.pages.filter(p=>p.type===t).sort((x,y)=>x.title.localeCompare(y.title));if(!ps.length)continue;
h+='<h2 id="s-'+t+'">'+LABEL[t]+' <span class="muted">'+ps.length+'</span></h2>';
h+=t==='person'?'<div class="grid">'+ps.map(p=>'<a class="card" href="#'+p.id+'">'+(p.photo?'<img src="'+D.imgs[p.photo]+'" alt="">':'<span class="ini">'+ini(p.title)+'</span>')+'<span>'+esc(p.title)+'<br><span class="muted">'+esc(p.facts||'')+'</span></span></a>').join('')+'</div>'
:'<div class="list">'+ps.map(p=>'<a href="#'+p.id+'">'+esc(p.title)+(p.type==='hl'&&p.source?' <span class="muted">· '+esc(p.source.name)+'</span>':p.year?' <span class="muted">· '+esc(p.year)+'</span>':'')+'</a>').join('')+'</div>'}return h}
function pass(id){const p=byId[id];if(!p)return'';return'<div class="pass">'+a(id,p.title)+' <span class="muted">· '+[p.source&&p.source.name,p.source&&p.source.year,p.place].filter(Boolean).map(esc).join(' · ')+'</span>'+(p.quote?'<blockquote>'+esc(p.quote)+'</blockquote>':'')+'</div>'}
function page(p){let h='';
if(p.type==='person'){h+='<div class="person">'+(p.photo?'<img class="av" src="'+D.imgs[p.photo]+'" alt="">':'<div class="av">'+ini(p.title)+'</div>')+'<div><h1>'+esc(p.title)+'</h1><div class="muted">'+esc(p.facts||'')+'</div>'+(p.contact?'<div class="muted">'+esc(p.contact)+'</div>':'')+(p.aliases&&p.aliases.length?'<div class="muted">Also: '+esc(p.aliases.join('; '))+'</div>':'')+'</div></div>';
if(p.text)h+='<div class="text">'+md(p.text)+'</div>';if(p.works&&p.works.length)h+='<h2>Works</h2><div class="list">'+p.works.map(w=>a(w.id,w.title)+(w.year?' <span class="muted">'+esc(w.year)+'</span>':'')).map(x=>'<div>'+x+'</div>').join('')+'</div>';
if(p.passages&&p.passages.length)h+='<h2>Passages about them</h2>'+p.passages.map(pass).join('')}
else if(p.type==='concept'){h+='<h1>'+esc(p.title)+'</h1>';if(p.text)h+='<div class="text">'+md(p.text)+'</div>';if(p.passages&&p.passages.length){h+='<h2>Literature</h2>';const g={};p.passages.forEach(id=>{const x=byId[id];const k=x&&x.source?x.source.name:'';(g[k]=g[k]||[]).push(id)});Object.keys(g).sort().forEach(k=>{const s=byId[g[k][0]].source;h+='<h3>'+a(s.id,k)+' <span class="muted">'+esc([s.author,s.year].filter(Boolean).join(', '))+'</span></h3>'+g[k].map(pass).join('')})}}
else if(p.type==='note'){h+='<h1>'+esc(p.title)+'</h1><div class="text">'+md(p.text)+'</div>'}
else if(p.type==='doc'){if(p.cover)h+='<img class="cover" src="'+D.imgs[p.cover]+'" alt="">';h+='<h1>'+esc(p.title)+'</h1><div class="muted">'+p.authors.map(x=>a(x.id,x.name)).join(', ')+(p.year?' · '+esc(p.year):'')+'</div>';if(p.notes.length)h+='<h2 style="clear:both">Notes</h2>'+p.notes.map(pass).join('')}
else if(p.type==='hl'){h+='<h1>'+esc(p.title)+'</h1><div class="muted">'+a(p.source.id,p.source.name)+(p.source.author?' · '+esc(p.source.author):'')+(p.place?' · '+esc(p.place):'')+'</div>';if(p.quote)h+='<blockquote style="border-left-color:'+esc(p.color||'')+'">'+esc(p.quote)+'</blockquote>';if(p.text)h+='<div class="text">'+md(p.text)+'</div>';
const ab=p.people.map(x=>'<span class="chip">'+a(x.id,x.name)+'</span>').concat(p.concepts.map(x=>'<span class="chip">'+a(x.id,x.name)+'</span>'));if(ab.length)h+='<p class="muted">About: '+ab.join('')+'</p>';if(p.tags.length)h+='<p class="tags">'+p.tags.map(t=>'<span>#'+esc(t)+'</span>').join('')+'</p>'}
const back=D.pages.filter(x=>x!==p&&((x.passages||[]).includes(p.id)||(x.notes||[]).includes(p.id)||(x.works||[]).some(w=>w.id===p.id)||(x.people||[]).some(y=>y.id===p.id)||(x.concepts||[]).some(y=>y.id===p.id)||[...String(x.text||'').matchAll(/\\[\\[([^\\]|]+)/g)].some(m=>D.links[key(m[1])]===p.id)));
if(back.length)h+='<h2>Linked from</h2><div class="list">'+back.map(x=>a(x.id,x.title)).join('')+'</div>';return h}
function show(){const id=location.hash.slice(1);const p=byId[id];document.getElementById('m').innerHTML=p?page(p):home();document.title=p?p.title+' — '+D.title:D.title;scrollTo(0,0)}
addEventListener('hashchange',show);document.querySelector('header a').textContent=D.title;show();`;
  return `<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${escHtml(title)}</title><style>${css}</style></head>
<body><header><a href="#"></a><nav><a href="#">Home</a></nav></header><main id="m"></main><script>${script}</script></body></html>`;
}
