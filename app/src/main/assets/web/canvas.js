/* Marginalia Lectoris — canvases (Obsidian's .canvas files, the open JSON Canvas format) in the notes view.
 *
 *   #/notes/canvases          the list: boards (Canvases/), course maps (Courses/<code>/<code> Map.canvas), the graph (Pages/Graph.canvas)
 *   #/notes/v/<path>          one canvas: cards for notes, books, people and text, lines between them
 *
 * Move a card by dragging it (pen, finger or mouse); the place is saved to the file, so Obsidian shows
 * the same arrangement. Cards the app makes have ids starting "ml-": when it makes the canvas again it
 * keeps where you put them, and cards and lines of your own stay as they are. Nothing moves by itself
 * (no animation), so it reads well on e-ink.
 */

const canvasHref = path => '#/notes/v/' + encodeURIComponent(path);
const canvasApi = path => 'knowledge/canvas?path=' + encodeURIComponent(path);
const CANVAS_KIND = { board: 'Boards', course: 'Course maps', page: 'Pages' };

async function canvasListPage(mid, right, go) {
  const list = h('div', null, h('div', { class: 'muted' }, 'Loading…'));
  put(mid, h('h1', { class: 'nvtitle' }, 'Canvases'),
    h('p', { class: 'muted' }, 'Boards for an essay or a project, a map of each course, and the graph saved as a canvas. They are .canvas files: Obsidian opens the same ones, with the cards where you left them.'),
    h('div', { class: 'nvacts' }, h('button', { class: 'btn fill', onclick: () => newBoardDialog(go) }, '+ New board'),
      h('button', { class: 'btn', onclick: () => go('#/notes/graph') }, 'Graph…')),
    list);
  put(right, h('div', { class: 'label' }, 'Where they are'), h('p', { class: 'muted', style: { fontSize: '12px' } }, 'Boards in Canvases/, course maps beside each course note in Courses/, the graph in Pages/Graph.canvas.'));
  try {
    const r = await api('knowledge/canvases');
    clear(list);
    const all = r.canvases || [];
    if (!all.length) { put(list, h('div', { class: 'muted' }, 'No canvases yet. Make a board, or save the graph as a canvas. A course gets its map when it has lectures.')); return; }
    ['board', 'course', 'page'].forEach(k => {
      const xs = all.filter(c => c.kind === k); if (!xs.length) return;
      put(list, h('div', { class: 'label', style: { marginTop: '14px' } }, CANVAS_KIND[k]),
        xs.map(c => h('div', { class: 'nvitem' }, h('a', { class: 'nlink', href: canvasHref(c.path), onclick: e => { e.preventDefault(); go(canvasHref(c.path)); } }, c.name),
          h('span', { class: 'muted' }, ' · ' + c.path))));
    });
  } catch (e) { clear(list); put(list, h('div', { class: 'muted' }, e.message || String(e))); }
}

function newBoardDialog(go) {
  modal((box, close) => {
    const t = h('input', { placeholder: 'e.g. Essay on democratic backsliding' });
    const make = async () => {
      const name = t.value.trim().replace(/[\\/?%*:|"<>#^[\]]/g, '-').slice(0, 100);
      if (!name) { toast('Give the board a name'); return; }
      const path = `Canvases/${name}.canvas`;
      try {
        const have = (await api('knowledge/canvases')).canvases || [];
        if (!have.some(c => c.path.toLowerCase() === path.toLowerCase())) await api(canvasApi(path), { method: 'PUT', json: { nodes: [], edges: [] } });
        close(); go(canvasHref(path));
      } catch (e) { fail(e); }
    };
    t.addEventListener('keydown', e => { if (e.key === 'Enter') make(); });
    put(box, h('h2', null, 'New board'), h('div', { class: 'fields' }, h('label', null, h('span', { class: 'label' }, 'Name'), t)),
      h('p', { class: 'muted', style: { fontSize: '13px' } }, 'Saved as Canvases/<name>.canvas beside your Books and Articles folders.'),
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: make }, 'Create')));
    setTimeout(() => t.focus(), 30);
  });
}

/** The vault row a file card shows (by its path, else by its name). */
function canvasRow(file) {
  if (!vaultIdx || !file) return null;
  const p = String(file).replace(/\.md$/i, '').toLowerCase(), base = p.split('/').pop();
  return vaultIdx.rows.find(r => r.path.toLowerCase() === p) || vaultIdx.rows.find(r => r.name.toLowerCase() === base) || null;
}

async function canvasPage(path, mid, right, go) {
  const name = path.split('/').pop().replace(/\.canvas$/i, '');
  const stageBox = h('div', { class: 'cvwrap' }, h('div', { class: 'muted', style: { padding: '20px' } }, 'Opening…'));
  const status = h('span', { class: 'muted cvstatus' });
  let data, scale = +(localGet('ml.cvScale', '0.7')) || 0.7, sel = null, linkFrom = null, saveTimer = 0;
  const save = () => {
    clearTimeout(saveTimer); status.textContent = 'Saving…';
    saveTimer = setTimeout(async () => {
      try { await api(canvasApi(path), { method: 'PUT', json: data }); status.textContent = 'Saved'; }
      catch (e) { status.textContent = ''; fail(e); }
    }, 500);
  };
  const tools = h('div', { class: 'nvacts cvtools' },
    h('button', { class: 'btn', title: 'Smaller', onclick: () => { scale = Math.max(0.25, +(scale - 0.1).toFixed(2)); localSet('ml.cvScale', scale); draw(); } }, '−'),
    h('button', { class: 'btn', title: 'Larger', onclick: () => { scale = Math.min(1.6, +(scale + 0.1).toFixed(2)); localSet('ml.cvScale', scale); draw(); } }, '+'),
    h('button', { class: 'btn', onclick: () => addNoteDialog() }, '+ Note, book or person'),
    h('button', { class: 'btn', onclick: () => textDialog(null) }, '+ Text'),
    h('button', { class: 'btn', title: 'Pick a card, press this, then pick the card the line goes to', onclick: () => { if (!sel) { toast('Pick a card first'); return; } linkFrom = sel; toast('Now pick the card the line goes to', 2200); } }, 'Line from card'),
    h('button', { class: 'btn quiet', onclick: () => {
      if (!sel) { toast('Pick a card first'); return; }
      data.nodes = data.nodes.filter(n => n.id !== sel); data.edges = data.edges.filter(e => e.fromNode !== sel && e.toNode !== sel); sel = null; draw(); save();
    } }, 'Remove card'),
    status);
  put(mid, crumbsOf(go, crumbTo(go, 'Canvases', '#/notes/canvases'), name), h('h1', { class: 'nvtitle' }, name), tools, stageBox);
  mid.classList.add('kgmid');
  put(right, h('div', { class: 'label' }, 'File'), h('div', { class: 'muted', style: { fontSize: '12px', overflowWrap: 'anywhere' } }, path),
    h('p', { class: 'muted', style: { fontSize: '12px' } }, 'Drag a card to move it. Tap a card to pick it; tap its title to open it. Obsidian opens this file with the same arrangement.'));
  try {
    [data] = await Promise.all([api(canvasApi(path)), loadVaultIndex().catch(() => null)]);
  } catch (e) { clear(stageBox); put(stageBox, h('div', { class: 'muted', style: { padding: '20px' } }, e.message || String(e))); return; }
  data.nodes = Array.isArray(data.nodes) ? data.nodes : []; data.edges = Array.isArray(data.edges) ? data.edges : [];

  const newId = () => Math.random().toString(16).slice(2, 18).padEnd(16, '0');
  const centre = () => {
    const xs = data.nodes.map(n => n.x), ys = data.nodes.map(n => n.y);
    const ox = xs.length ? Math.min(...xs) - 60 : 0, oy = ys.length ? Math.min(...ys) - 60 : 0;
    return { x: Math.round((stageBox.scrollLeft + stageBox.clientWidth / 2) / scale + ox - 140), y: Math.round((stageBox.scrollTop + stageBox.clientHeight / 2) / scale + oy - 60) };
  };
  const addNode = n => { data.nodes.push(Object.assign({ id: newId() }, centre(), n)); sel = data.nodes[data.nodes.length - 1].id; draw(); save(); };

  function addNoteDialog() {
    modal((box, close) => {
      const q = h('input', { type: 'search', placeholder: 'Title of a note, book, person or concept' }), out = h('div', { class: 'cvpick' });
      const rows = vaultIdx ? vaultIdx.rows : [];
      const show = () => {
        clear(out);
        const terms = norm(q.value).split(/\s+/).filter(Boolean);
        const hits = rows.filter(r => { const t = norm(r.name + ' ' + (bPropOf(r, 'book-title') || '')); return terms.every(w => t.includes(w)); }).slice(0, 14);
        if (!hits.length) { put(out, h('div', { class: 'muted' }, terms.length ? 'Nothing with that title.' : 'Type to find a note.')); return; }
        hits.forEach(r => put(out, h('div', { class: 'nlinkopt', onclick: () => { close(); addNode({ type: 'file', file: r.path + '.md', width: 280, height: r.doc && !r.note ? 140 : 110 }); } },
          h('b', null, r.doc && !r.note ? (bPropOf(r, 'book-title') || r.name) : r.name), h('span', { class: 'muted' }, ' · ' + r.folder))));
      };
      q.addEventListener('input', show);
      put(box, h('h2', null, 'Add to the canvas'), q, out, h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel')));
      show(); setTimeout(() => q.focus(), 30);
    });
  }
  function textDialog(node) {
    modal((box, close) => {
      const ta = h('textarea', { rows: 6, class: 'kedit' }); ta.value = node ? node.text || '' : '';
      const ok = () => { const t = ta.value.trim(); if (!t) { close(); return; } close(); if (node) { node.text = t; draw(); save(); } else addNode({ type: 'text', text: t, width: 260, height: 120 }); };
      if (typeof linkComplete === 'function') linkComplete(ta);
      put(box, h('h2', null, node ? 'Edit the text' : 'A text card'), ta, h('p', { class: 'muted', style: { fontSize: '12px' } }, 'Markdown; type [[ to link to a note.'),
        h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), h('button', { class: 'btn fill', onclick: ok }, node ? 'Save' : 'Add')));
      setTimeout(() => ta.focus(), 30);
    });
  }

  function cardBody(n) {
    if (n.type === 'text') return h('div', { class: 'cvtext', ondblclick: () => textDialog(n) }, typeof knowBody === 'function' ? knowBody(n.text || '', go) : n.text || '');
    if (n.type === 'link') return h('a', { href: n.url, target: '_blank', rel: 'noopener', class: 'nlink' }, n.url);
    if (n.type === 'group') return h('div', { class: 'cvgrouplabel' }, n.label || '');
    const r = canvasRow(n.file), href = r && bHref(r);
    const title = r ? (r.doc && !r.note ? (bPropOf(r, 'book-title') || r.name) : r.name) : String(n.file || '').split('/').pop().replace(/\.md$/i, '');
    const d = r && r.doc && typeof notesCache !== 'undefined' && notesCache && notesCache.docs[r.doc];
    const person = r && String(r.folder).split('/')[0] === 'Authors' && knowData ? knowData.find(r.name, 'person') : null;
    const sub = r ? (bText(bPropOf(r, 'Author(s)')) || bText(bPropOf(r, 'Date & Time')) || r.folder) : 'Not one of the app’s notes';
    return h('div', { class: 'cvfile' }, d && !r.note ? h('img', { class: 'cvcover', src: coverUrl(d), alt: '', draggable: 'false' }) : person ? kAvatar(person, 40) : null,
      h('div', { class: 'cvfiletext' },
        href ? h('a', { class: 'nlink cvtitle', href, onclick: e => { e.preventDefault(); e.stopPropagation(); go(href); } }, title) : h('span', { class: 'cvtitle' }, title),
        h('div', { class: 'muted cvsub' }, sub),
        r && r.note && bPropOf(r, 'quote') ? h('div', { class: 'cvquote' }, String(bPropOf(r, 'quote')).slice(0, 200)) : null));
  }

  function draw() {
    clear(stageBox);
    if (!data.nodes.length) { put(stageBox, h('div', { class: 'muted', style: { padding: '24px' } }, 'An empty canvas. Add a note, a book or a person, or a text card.')); return; }
    const xs = data.nodes.map(n => n.x), ys = data.nodes.map(n => n.y);
    const ox = Math.min(...xs) - 60, oy = Math.min(...ys) - 60;
    const W = Math.max(...data.nodes.map(n => n.x + (n.width || 280))) - ox + 60, H = Math.max(...data.nodes.map(n => n.y + (n.height || 120))) - oy + 60;
    const stage = h('div', { class: 'cvstage', style: { width: W * scale + 'px', height: H * scale + 'px' } });
    const inner = h('div', { class: 'cvinner', style: { width: W + 'px', height: H + 'px', transform: `scale(${scale})` } });
    const NS = 'http://www.w3.org/2000/svg', svg = document.createElementNS(NS, 'svg');
    svg.setAttribute('width', W); svg.setAttribute('height', H); svg.setAttribute('class', 'cvlines');
    svg.innerHTML = '<defs><marker id="cvarrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse"><path d="M0 0L10 5L0 10z" fill="currentColor"/></marker></defs>';
    const byId = new Map(data.nodes.map(n => [n.id, n]));
    const side = (n, s) => { const x = n.x - ox, y = n.y - oy, w = n.width || 280, hh = n.height || 120;
      return s === 'left' ? [x, y + hh / 2] : s === 'right' ? [x + w, y + hh / 2] : s === 'top' ? [x + w / 2, y] : [x + w / 2, y + hh]; };
    const sides = (a, b) => { const dx = (b.x + (b.width || 280) / 2) - (a.x + (a.width || 280) / 2), dy = (b.y + (b.height || 120) / 2) - (a.y + (a.height || 120) / 2);
      return Math.abs(dx) >= Math.abs(dy) ? (dx >= 0 ? ['right', 'left'] : ['left', 'right']) : (dy >= 0 ? ['bottom', 'top'] : ['top', 'bottom']); };
    const lineEls = [];
    const drawLines = () => {
      lineEls.forEach(x => x.remove()); lineEls.length = 0;
      data.edges.forEach(e => {
        const a = byId.get(e.fromNode), b = byId.get(e.toNode); if (!a || !b) return;
        const [fs, ts] = e.fromSide && e.toSide ? [e.fromSide, e.toSide] : sides(a, b);
        const [x1, y1] = side(a, fs), [x2, y2] = side(b, ts);
        const l = document.createElementNS(NS, 'line');
        Object.entries({ x1, y1, x2, y2, 'marker-end': e.toEnd === 'none' ? '' : 'url(#cvarrow)' }).forEach(([k, v]) => v !== '' && l.setAttribute(k, v));
        svg.append(l); lineEls.push(l);
        if (e.label) { const t = document.createElementNS(NS, 'text'); t.setAttribute('x', (x1 + x2) / 2); t.setAttribute('y', (y1 + y2) / 2 - 6); t.setAttribute('text-anchor', 'middle'); t.textContent = e.label; svg.append(t); lineEls.push(t); }
      });
    };
    drawLines();
    inner.append(svg);
    data.nodes.slice().sort((a, b) => (a.type === 'group' ? 0 : 1) - (b.type === 'group' ? 0 : 1)).forEach(n => {
      const el = h('div', { class: 'cvnode cv' + (n.type || 'file') + (n.id === sel ? ' sel' : ''), style: { left: n.x - ox + 'px', top: n.y - oy + 'px', width: (n.width || 280) + 'px', height: (n.height || 120) + 'px' } }, cardBody(n));
      // Drag to move (pen, finger or mouse); a tap without moving picks the card (or ends a line).
      el.addEventListener('pointerdown', ev => {
        if (ev.target.closest('a')) return;
        ev.preventDefault();
        const sx = ev.clientX, sy = ev.clientY, x0 = n.x, y0 = n.y; let moved = false;
        el.setPointerCapture(ev.pointerId);
        const move = e => {
          const dx = (e.clientX - sx) / scale, dy = (e.clientY - sy) / scale;
          if (!moved && Math.hypot(dx, dy) < 4) return;
          moved = true; n.x = Math.round(x0 + dx); n.y = Math.round(y0 + dy);
          el.style.left = n.x - ox + 'px'; el.style.top = n.y - oy + 'px'; drawLines();
        };
        const up = () => {
          el.removeEventListener('pointermove', move); el.removeEventListener('pointerup', up); el.removeEventListener('pointercancel', up);
          if (moved) { draw(); save(); return; }
          if (linkFrom && linkFrom !== n.id) {
            data.edges.push({ id: newId(), fromNode: linkFrom, toNode: n.id }); linkFrom = null; sel = n.id; draw(); save(); return;
          }
          sel = sel === n.id ? null : n.id; draw();
        };
        el.addEventListener('pointermove', move); el.addEventListener('pointerup', up); el.addEventListener('pointercancel', up);
      });
      inner.append(el);
    });
    stage.append(inner);
    const keep = [stageBox.scrollLeft, stageBox.scrollTop];
    put(stageBox, stage);
    stageBox.scrollLeft = keep[0]; stageBox.scrollTop = keep[1];
  }
  draw();
}

/** The graph, saved as Pages/Graph.canvas: books, people, concepts and notes where the graph put them (or where you moved them). */
async function saveGraphCanvas(nodes, P, edges, go) {
  const path = 'Pages/Graph.canvas';
  try {
    toast('Saving the graph as a canvas…', 0);
    const [ix, old] = await Promise.all([loadVaultIndex(true), api(canvasApi(path)).catch(() => ({ nodes: [], edges: [] }))]);
    const fileOf = n => {
      if (n.kind === 'doc') { const id = +String(n.id).slice(1), r = ix.rows.find(x => x.doc === id && !x.note); return r ? r.path + '.md' : null; }
      const folder = { person: 'Authors', concept: 'Concepts', note: 'Notes' }[n.kind]; if (!folder) return null;
      const r = ix.rows.find(x => String(x.folder).split('/')[0] === folder && x.name.toLowerCase() === String(n.label).toLowerCase());
      return r ? r.path + '.md' : `${folder}/${n.label}.md`;
    };
    const idOf = n => 'ml-g-' + String(n.id).replace(/[^\p{L}\p{N}_-]+/gu, '_');
    const was = new Map((old.nodes || []).map(n => [n.id, n]));
    const out = [], ids = new Set();
    nodes.forEach((n, i) => {
      const file = fileOf(n); if (!file || !P[i]) return;
      const id = idOf(n), w = was.get(id);
      ids.add(id);
      out.push({ id, type: 'file', file, x: w ? w.x : Math.round(P[i].x * 2.4), y: w ? w.y : Math.round(P[i].y * 2.4), width: w ? w.width : (n.kind === 'doc' ? 240 : 220), height: w ? w.height : (n.kind === 'doc' ? 130 : 90) });
    });
    (old.nodes || []).filter(n => !String(n.id).startsWith('ml-')).forEach(n => { out.push(n); ids.add(n.id); });
    const lines = [];
    edges.forEach(([a, b, t], i) => {
      const na = nodes.find(x => x.id === a), nb = nodes.find(x => x.id === b); if (!na || !nb) return;
      const fa = idOf(na), fb = idOf(nb); if (!ids.has(fa) || !ids.has(fb)) return;
      lines.push({ id: `ml-ge-${fa}-${fb}`.slice(0, 120) + '-' + i, fromNode: fa, toNode: fb, label: t === 'author' ? '' : t === 'about' ? 'about' : '' });
    });
    (old.edges || []).filter(e => !String(e.id).startsWith('ml-') && ids.has(e.fromNode) && ids.has(e.toNode)).forEach(e => lines.push(e));
    await api(canvasApi(path), { method: 'PUT', json: { nodes: out, edges: lines.map(l => l.label ? l : (delete l.label, l)) } });
    toast('Saved as Pages/Graph.canvas', 1800);
    go(canvasHref(path));
  } catch (e) { fail(e); }
}
