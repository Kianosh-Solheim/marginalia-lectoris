/* Marginalia Lectoris — handwriting in notes.
 *
 * The pen (or a finger on a touch screen, or the mouse) writes in a pad under a note's text; each line is
 * read on the tablet (Norwegian and English, ML Kit) and put into the note at the cursor. The handwriting
 * is kept with the note (api note-ink, the same store the tablet's own note page writes to), and the note
 * page shows it again under "Handwriting". The text is what is searched; a hit that was written by hand
 * says so ("found in handwriting").
 */

/** A kept line of handwriting as a picture. */
function inkSvg(line) {
  const NS = 'http://www.w3.org/2000/svg', w = line.w || 800, hh = line.h || 200;
  const svg = document.createElementNS(NS, 'svg');
  svg.setAttribute('viewBox', `0 0 ${w} ${hh}`); svg.setAttribute('class', 'inksvg'); svg.setAttribute('role', 'img');
  svg.setAttribute('aria-label', 'Handwriting: ' + (line.text || ''));
  (line.strokes || []).forEach(s => {
    if (s.length < 3) return;
    let d = `M${s[0]} ${s[1]}`;
    for (let i = 3; i + 1 < s.length; i += 3) d += `L${s[i]} ${s[i + 1]}`;
    if (s.length === 3) d += `l0.5 0.5`;
    const p = document.createElementNS(NS, 'path'); p.setAttribute('d', d); svg.appendChild(p);
  });
  return svg;
}

/** The "Handwriting" fold on a note page, for a note with ink ([key] "h12" and the like). */
function inkFold(key, count) {
  const box = h('div', { class: 'inkfold' }), lines = h('div', { class: 'inklines' });
  let open = false, loaded = false;
  const head = h('button', { class: 'inkhead', onclick: async () => {
    open = !open; head.firstChild.textContent = open ? '▾ ' : '▸ ';
    lines.hidden = !open;
    if (open && !loaded) {
      loaded = true;
      try {
        const r = await api('note-ink?key=' + encodeURIComponent(key));
        (r.lines || []).forEach(l => lines.append(h('div', { class: 'inkline' }, inkSvg(l), h('div', { class: 'muted' }, l.text || ''))));
        if (!(r.lines || []).length) lines.append(h('div', { class: 'muted' }, 'No handwriting kept.'));
      } catch (e) { fail(e); }
    }
  } }, h('span', null, '▸ '), 'Handwriting', count ? h('span', { class: 'muted' }, ` · ${count} line${count === 1 ? '' : 's'}`) : null);
  lines.hidden = true;
  box.append(head, lines);
  return box;
}

/**
 * A pad to write in under [ta] (a textarea). Each line read is put in at the cursor; the lines written
 * are in pad.lines, to keep with the note when it is saved.
 */
function inkPad(ta) {
  const wrap = h('div', { class: 'inkpad' });
  const cv = h('canvas', { class: 'inkcanvas' });
  const say = h('div', { class: 'inksay muted' }, 'Write a line, then pause: it is read and put in at the cursor. Norwegian and English.');
  const pad = { el: wrap, lines: [] };
  let strokes = [], cur = null, timer = 0, t0 = Date.now(), busy = false, last = null;
  const ctx = () => cv.getContext('2d');
  const size = () => { const r = cv.getBoundingClientRect(); const k = devicePixelRatio || 1; if (cv.width !== Math.round(r.width * k)) { cv.width = Math.round(r.width * k); cv.height = Math.round(r.height * k); } redraw(); };
  const redraw = () => {
    const g = ctx(), k = devicePixelRatio || 1; g.setTransform(k, 0, 0, k, 0, 0);
    g.clearRect(0, 0, cv.width, cv.height);
    g.strokeStyle = '#d4d4d8'; g.lineWidth = 1;
    for (let y = 48; y < cv.height / k; y += 48) { g.beginPath(); g.moveTo(0, y); g.lineTo(cv.width / k, y); g.stroke(); }
    g.strokeStyle = '#000'; g.lineWidth = 2.5; g.lineCap = 'round'; g.lineJoin = 'round';
    strokes.concat(cur ? [cur] : []).forEach(s => drawOne(g, s));
  };
  const drawOne = (g, s) => { g.beginPath(); g.moveTo(s[0], s[1]); for (let i = 3; i + 1 < s.length; i += 3) g.lineTo(s[i], s[i + 1]); if (s.length === 3) g.lineTo(s[0] + 0.5, s[1] + 0.5); g.stroke(); };
  // Only the newest piece of a stroke is drawn as it is written: a whole redraw per move is far too slow on e-ink.
  const drawPiece = s => {
    const n = s.length; if (n < 6) return;
    const g = ctx(), k = devicePixelRatio || 1; g.setTransform(k, 0, 0, k, 0, 0);
    g.strokeStyle = '#000'; g.lineWidth = 2.5; g.lineCap = 'round'; g.lineJoin = 'round';
    g.beginPath(); g.moveTo(s[n - 6], s[n - 5]); g.lineTo(s[n - 3], s[n - 2]); g.stroke();
  };
  const at = e => { const r = cv.getBoundingClientRect(); return [Math.round((e.clientX - r.left) * 10) / 10, Math.round((e.clientY - r.top) * 10) / 10, Date.now() - t0]; };
  cv.addEventListener('pointerdown', e => { e.preventDefault(); cv.setPointerCapture(e.pointerId); clearTimeout(timer); cur = at(e); });
  cv.addEventListener('pointermove', e => {
    if (!cur) return; e.preventDefault();
    (e.getCoalescedEvents ? e.getCoalescedEvents() : [e]).forEach(c => { cur.push(...at(c)); drawPiece(cur); });
  });
  const up = () => { if (!cur) return; if (cur.length >= 3) { strokes.push(cur); if (cur.length === 3) { const g = ctx(); drawOne(g, cur); } } cur = null; clearTimeout(timer); timer = setTimeout(read, 1100); };
  cv.addEventListener('pointerup', up); cv.addEventListener('pointercancel', up);
  // Written lines go at the cursor once you have put it somewhere in the text; before that, at the end.
  let placed = false;
  ['focus', 'click', 'keyup'].forEach(ev => ta.addEventListener(ev, () => { placed = true; }));
  const insert = text => {
    const s = placed && ta.selectionStart != null ? ta.selectionStart : ta.value.length, e = placed && ta.selectionEnd != null ? ta.selectionEnd : s;
    const sep = s > 0 && !/\s/.test(ta.value[s - 1]) ? ' ' : '';
    const after = e < ta.value.length && !/\s/.test(ta.value[e]) ? ' ' : '';
    ta.value = ta.value.slice(0, s) + sep + text + after + ta.value.slice(e);
    const end = s + sep.length + text.length; ta.selectionStart = ta.selectionEnd = end;
    ta.dispatchEvent(new Event('input', { bubbles: true }));
    return { start: s + sep.length, sep, after };
  };
  const show = () => {
    clear(say);
    if (!last) { say.append('Write a line, then pause: it is read and put in at the cursor. Norwegian and English.'); return; }
    const L = last;
    say.append(`Read as ${L.line.lang === 'nb' ? 'Norwegian' : 'English'}: “${L.line.text}” `,
      L.altText && L.altText !== L.line.text ? h('button', { class: 'btn quiet', onclick: () => {
        const cut = ta.value.slice(L.start, L.start + L.line.text.length);
        if (cut !== L.line.text) return;
        ta.value = ta.value.slice(0, L.start) + L.altText + ta.value.slice(L.start + L.line.text.length);
        [L.line.text, L.altText] = [L.altText, L.line.text]; [L.line.lang, L.altLang] = [L.altLang, L.line.lang];
        api('ink/lang', { method: 'PUT', json: { lang: L.line.lang } }).catch(() => {});
        ta.dispatchEvent(new Event('input', { bubbles: true })); show();
      } }, (L.altLang === 'nb' ? 'Norsk: ' : 'English: ') + L.altText.slice(0, 30)) : null,
      h('button', { class: 'btn quiet', onclick: () => {
        const cut = ta.value.slice(L.start, L.start + L.line.text.length);
        if (cut === L.line.text) { const s = L.start - L.sep.length; ta.value = ta.value.slice(0, s) + ta.value.slice(L.start + L.line.text.length + (L.sep ? 0 : L.after.length)); ta.dispatchEvent(new Event('input', { bubbles: true })); }
        pad.lines = pad.lines.filter(x => x !== L.line); last = null; show();
      } }, 'Undo'));
  };
  async function read() {
    if (busy || !strokes.length) return;
    busy = true; const mine = strokes.slice(); clear(say).append('Reading…');
    const r0 = cv.getBoundingClientRect();
    try {
      const r = await api('ink/recognize', { method: 'POST', json: { strokes: mine, w: r0.width, h: r0.height, before: ta.value.slice(0, ta.selectionStart || 0).slice(-20) }, timeout: 120000 });
      strokes = strokes.filter(s => !mine.includes(s)); redraw();
      if (native && !strokes.length) try { MLTablet.penPadClear(); } catch (_) {}
      if (!r.text) { clear(say).append('Could not read that. Try again a little larger.'); return; }
      const line = { text: r.text, lang: r.lang, w: r0.width, h: r0.height, at: Date.now(), strokes: mine };
      const put = insert(r.text);
      pad.lines.push(line);
      last = { line, start: put.start, sep: put.sep, after: put.after, altText: r.altText, altLang: r.altLang };
      show();
    } catch (e) { clear(say).append('Handwriting could not be read: ' + (e.message || e)); }
    finally { busy = false; }
  }
  // On the tablet the app lays its own pen pad over this one (the BOOX pen engine draws the ink at once) and
  // hands each stroke here, in this canvas's units.
  const native = typeof MLTablet !== 'undefined' && typeof MLTablet.penPad === 'function';
  if (native) {
    let sent = '', beat = 0, off = [0, 0];
    const track = () => {
      if (!cv.isConnected) { MLTablet.penPad(false, 0, 0, 0, 0, 0); clearInterval(tick); removeEventListener('scroll', track, true); if (window.inkNative === take) window.inkNative = null; return; }
      const r = cv.getBoundingClientRect(), bar = document.querySelector('.tltop'), top = Math.max(r.top, bar ? bar.getBoundingClientRect().bottom : 0);
      const bottom = Math.min(r.bottom, innerHeight), modal = document.querySelector('#modal-root .scrim');
      const hidden = !cv.offsetParent || bottom - top < 40 || (modal && !modal.contains(cv)) || document.body.classList.contains('tl-left') || document.body.classList.contains('tl-right');
      const key = hidden ? 'off' : [r.left, top, r.width, bottom - top, innerWidth].map(v => Math.round(v)).join(',');
      if (key === sent && ++beat % 4) return;
      sent = key; off = [r.left, top - r.top];
      if (hidden) MLTablet.penPad(false, 0, 0, 0, 0, 0);
      else MLTablet.penPad(true, r.left, top, r.width, bottom - top, innerWidth);
    };
    const take = arr => {
      const s = []; for (let i = 0; i + 2 < arr.length; i += 3) s.push(Math.round((arr[i]) * 10) / 10, Math.round((arr[i + 1] + off[1]) * 10) / 10, arr[i + 2]);
      if (s.length < 3) return;
      strokes.push(s); drawOne(ctx(), s); clearTimeout(timer); timer = setTimeout(read, 1100);
    };
    window.inkNative = take;
    const tick = setInterval(track, 250); addEventListener('scroll', track, true);
    setTimeout(track, 30);
  }
  wrap.append(cv, say);
  setTimeout(size, 0); window.addEventListener('resize', size);
  return pad;
}

/** Keeps the lines written in [pad] with the note [key] (added to what it has). */
async function inkKeep(key, pad) {
  if (!pad || !pad.lines.length) return;
  try { await api('note-ink?key=' + encodeURIComponent(key), { method: 'POST', json: { lines: pad.lines } }); pad.lines = []; } catch (e) { fail(e); }
}
