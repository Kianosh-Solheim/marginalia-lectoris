// ------------------------------------------------------------------ a PDF → an EPUB of its own
/* A PDF with a text layer becomes an EPUB that keeps its look where an EPUB can: paragraphs, headings,
   italics, bold and small capitals, footnotes linked both ways, lists, block quotations, tables rebuilt
   as tables, figures as pictures. Running heads and page numbers are left out, and every printed page
   gets an exact page marker (epub:type="pagebreak") at its first word, so the reader can show the
   printed pages and notes give them. It is saved beside the PDF as another edition, with a page map
   (printed page ↔ PDF page ↔ EPUB place). Plan: "PDF to EPUB editions and book workshop", phase 1.
   Scanned pages (no text layer) come in as pictures of the page; phase 2 reflows them.
   Everything happens in this browser; the EPUB itself is written by wcEpub (convert.js). */

const PE_LIG = { 'ﬀ': 'ff', 'ﬁ': 'fi', 'ﬂ': 'fl', 'ﬃ': 'ffi', 'ﬄ': 'ffl', 'ﬅ': 'st', 'ﬆ': 'st' };
const peLig = s => s.replace(/[ﬀ-ﬆ]/g, c => PE_LIG[c] || c);
const PE_ITALIC = /italic|oblique|slanted|kursiv|[-,]it$|[-,]ital|[-,](bold|semibold|medium|demi)?it$|^(cmti|cmsl|cmbxti|cmbxsl|sfti|sfsl|sfbi|lmromanslant)|ti\d+$/i;
const PE_BOLD = /bold|black|heavy|semibold|demibold|[-,]bd|[-,]sb$|^(cmbx|cmb\d|sfbx|sfbi|lmromandemi)/i;
const PE_CAPS = /smallcaps|small-?caps|caps|[-,]sc$|^(cmcsc|sfcc|sfxc)/i;
const PE_MONO = /mono|courier|consol|^(cmtt|sftt|lmmono)/i;
const PE_MARK = /^([0-9]{1,3}|[*†‡§¶]{1,3}|[a-z])$/;
const PE_END = /[.!?:;”"’)\]…]$/;
const PE_BULLET = /^([•▪◦●‣∙·■□–—-])\s+/;
const PE_CAPTION = /^(figure|fig\.|figur|illustration|plate|map|chart|kart|bilde)\s*[0-9IVXivx]/i;
const PE_TCAPTION = /^(table|tabell|tab\.)\s*[0-9IVXivx]/i;
const PE_CHAPTER_LABEL = /^(chapter|kapittel|kapitel|part|del|book|bok)\s+([0-9]+|[ivxlcdm]+|[a-z]+)\.?$/i;

const peMedian = a => { if (!a.length) return 0; const s = a.slice().sort((x, y) => x - y); return s[s.length >> 1]; };
const peMode = (a, step = 0.5) => {   // the most common value, by weight: [value, weight]
  const m = new Map(); for (const [v, w] of a) { const k = Math.round(v / step) * step; m.set(k, (m.get(k) || 0) + w); }
  let best = 0, bw = -1; for (const [k, w] of m) if (w > bw) { bw = w; best = k; } return best;
};

/** The style of a font: { i, b, sc, mono } from its name and flags. */
function peFontStyle(font, family) {
  const name = String((font && font.name) || '').replace(/^[A-Z]{6}\+/, '');
  return {
    i: !!(font && font.italic) || PE_ITALIC.test(name),
    b: !!(font && (font.bold || font.black)) || PE_BOLD.test(name),
    sc: PE_CAPS.test(name), mono: PE_MONO.test(name) || family === 'monospace',
    glyphless: /glyphless/i.test(name),
  };
}

/** Figures: the places where pictures are painted (images, and included graphics drawn as form XObjects). */
function peFigureBoxes(ops, vpT, W, H) {
  const O = pdfjsLib.OPS, Util = pdfjsLib.Util;
  let ctm = [1, 0, 0, 1, 0, 0]; const stack = [], boxes = [], dots = [];
  let formDepth = 0;
  const box = (m, bb) => {   // a rectangle in user space → page space (top-left origin)
    const [x0, y0, x1, y1] = bb || [0, 0, 1, 1];
    const pts = [[x0, y0], [x1, y0], [x0, y1], [x1, y1]].map(([x, y]) => Util.applyTransform(Util.applyTransform([x, y], m), vpT));
    const xs = pts.map(p => p[0]), ys = pts.map(p => p[1]);
    return { x0: Math.max(0, Math.min(...xs)), y0: Math.max(0, Math.min(...ys)), x1: Math.min(W, Math.max(...xs)), y1: Math.min(H, Math.max(...ys)) };
  };
  for (let k = 0; k < ops.fnArray.length; k++) {
    const fn = ops.fnArray[k], a = ops.argsArray[k];
    if (fn === O.save) stack.push(ctm.slice());
    else if (fn === O.restore) { if (stack.length) ctm = stack.pop(); }
    else if (fn === O.transform) ctm = Util.transform(ctm, a);
    else if (fn === O.paintFormXObjectBegin) {
      stack.push(ctm.slice());
      if (a[0]) ctm = Util.transform(ctm, a[0]);
      if (formDepth === 0 && a[1]) boxes.push(Object.assign(box(ctm, a[1]), { kind: 'form' }));
      formDepth++;
    } else if (fn === O.paintFormXObjectEnd) { formDepth = Math.max(0, formDepth - 1); if (stack.length) ctm = stack.pop(); }
    else if (fn === O.constructPath && Array.isArray(a[2]) && a[2].length === 4 && formDepth === 0) {
      // a small drawn shape: perhaps a list's bullet
      let [mx0, mx1, my0, my1] = a[2];   // pdf.js gives minX, maxX, minY, maxY (curves not counted)
      if (!a[0].includes(O.rectangle) && Array.isArray(a[1]) && a[1].length >= 4) {   // a path of lines and curves: all its points
        const xs = a[1].filter((_, i) => i % 2 === 0), ys = a[1].filter((_, i) => i % 2 === 1);
        mx0 = Math.min(...xs); mx1 = Math.max(...xs); my0 = Math.min(...ys); my1 = Math.max(...ys);
      }
      const b = box(ctm, [mx0, my0, mx1, my1]), w = b.x1 - b.x0, hh = b.y1 - b.y0;
      if (w >= 1.2 && hh >= 1.2 && w <= 8 && hh <= 8 && w / hh < 2.2 && hh / w < 2.2 && dots.length < 400) dots.push(b);
    } else if (fn === O.paintImageXObject || fn === O.paintInlineImageXObject || fn === O.paintImageMaskXObject || fn === O.paintJpegXObject || fn === O.paintImageXObjectRepeat) {
      if (formDepth === 0) boxes.push(Object.assign(box(ctm), { kind: 'image' }));
    }
  }
  // pictures worth keeping: not tiny (rules, bullets), not a background over the whole page
  const keep = boxes.filter(b => (b.x1 - b.x0) > 24 && (b.y1 - b.y0) > 24);
  const out = [];
  for (const b of keep) {
    const area = (b.x1 - b.x0) * (b.y1 - b.y0);
    b.full = area > W * H * 0.8;
    // one picture made of several pieces (tiles, a form with an image in it): join overlapping boxes
    const o = out.find(c => !(b.x1 < c.x0 - 2 || b.x0 > c.x1 + 2 || b.y1 < c.y0 - 2 || b.y0 > c.y1 + 2));
    if (o) { o.x0 = Math.min(o.x0, b.x0); o.y0 = Math.min(o.y0, b.y0); o.x1 = Math.max(o.x1, b.x1); o.y1 = Math.max(o.y1, b.y1); o.full = o.full || b.full; if (b.kind === 'image') o.kind = 'image'; }
    else out.push(Object.assign({}, b));
  }
  out.dots = dots;
  return out;
}

/** A page's text items → lines, in reading order (two columns are read one after the other). */
function peLines(items, figs, W, H) {
  // text inside a picture belongs to the picture (labels in an included graphic)
  items = items.filter(it => !figs.some(f => !f.full && it.x >= f.x0 - 1 && it.x + it.w <= f.x1 + 1 && it.y >= f.y0 - 1 && it.y - it.size <= f.y1 + 1));
  // two columns: a gutter near the middle that the text rows do not run across (judged by rows, since a PDF
  // may set a line in one piece or letter by letter)
  let gutter = null;
  if (items.length > 40) {
    const rows = new Map();
    for (const it of items) { const k = Math.round(it.y / 2); if (!rows.has(k)) rows.set(k, []); rows.get(k).push(it); }
    const rs = [...rows.values()].filter(r => r.length).map(r => r.sort((a, b) => a.x - b.x));
    const lo = W * 0.3, hi = W * 0.7;
    let best = null;
    for (let x = lo; x <= hi; x += 2) {
      let both = 0, cross = 0, left = 0, right = 0;
      for (const r of rs) {
        const l = r.filter(it => it.x + it.w <= x + 0.5), rr = r.filter(it => it.x >= x - 0.5);
        if (r.some(it => it.x < x - 0.5 && it.x + it.w > x + 0.5)) { cross++; continue; }
        if (l.length) left++; if (rr.length) right++;
        if (l.length && rr.length) { both++; const a = l[l.length - 1], c = rr[0]; if (c.x - (a.x + a.w) < Math.max(a.size, c.size) * 0.9) cross++; }
      }
      if (left >= rs.length * 0.3 && right >= rs.length * 0.3 && cross <= rs.length * 0.04 && (!best || cross < best.cross || (cross === best.cross && Math.abs(x - W / 2) < Math.abs(best.x - W / 2)))) best = { x, cross };
    }
    if (best) {
      const l = items.filter(it => it.x + it.w <= best.x), r = items.filter(it => it.x >= best.x);
      const spread = arr => Math.max(...arr.map(it => it.x + it.w)) - Math.min(...arr.map(it => it.x));
      if (l.length && r.length && spread(l) > W * 0.25 && spread(r) > W * 0.25) gutter = best.x;
    }
  }
  const group = (its, col) => {
    its.sort((a, b) => (a.y - b.y) || (a.x - b.x));
    const lines = [];
    for (const it of its) {
      const ln = lines.slice(-3).find(l => Math.abs(l.y - it.y) < 0.55 * Math.max(l.size, it.size));
      if (ln) { ln.items.push(it); ln.x0 = Math.min(ln.x0, it.x); ln.x1 = Math.max(ln.x1, it.x + it.w); ln.size = Math.max(ln.size, it.size); }
      else lines.push({ y: it.y, size: it.size, x0: it.x, x1: it.x + it.w, items: [it], col });
    }
    for (const ln of lines) {
      ln.items.sort((a, b) => a.x - b.x);
      // dot leaders (contents, index): one gap instead of a row of dots
      for (let k = 0; k < ln.items.length; k++) {
        if (!/^[\s.·…]+$/.test(ln.items[k].s)) continue;
        let j = k; while (j + 1 < ln.items.length && /^[\s.·…]+$/.test(ln.items[j + 1].s)) j++;
        const dots = ln.items.slice(k, j + 1).reduce((n, it) => n + (it.s.match(/[.·]/g) || []).length + 3 * (it.s.match(/…/g) || []).length, 0);
        if (dots >= 4) { const last = ln.items[j]; ln.items.splice(k, j - k + 1, Object.assign({}, ln.items[k], { s: ' ', w: last.x + last.w - ln.items[k].x, leader: true })); }
      }
      // the line's own size and baseline: those of most of its letters (a raised note mark is not the line)
      const sz = peMode(ln.items.map(it => [it.size, it.s.length]), 0.25);
      ln.size = sz || ln.size;
      const main = ln.items.filter(it => Math.abs(it.size - ln.size) < ln.size * 0.12);
      if (main.length) ln.y = peMedian(main.map(it => it.y));
      ln.items.forEach(it => {
        it.sup = it.size < ln.size * 0.88 && it.y < ln.y - ln.size * 0.15;
        it.sub = !it.sup && it.size < ln.size * 0.88 && it.y > ln.y + ln.size * 0.1;
      });
      // segments: runs of text split by a wide gap (the cells of a table row)
      ln.segs = []; let cur = null;
      for (const it of ln.items) {
        if (cur && (it.x - cur.x1 > Math.max(0.85 * ln.size, 6) || it.leader || cur.items.some(x => x.leader))) { ln.segs.push(cur); cur = null; }
        if (!cur) cur = { x0: it.x, x1: it.x + it.w, items: [] };
        cur.items.push(it); cur.x1 = Math.max(cur.x1, it.x + it.w);
      }
      if (cur) ln.segs.push(cur);
      ln.text = peText(ln.items);
    }
    return lines;
  };
  if (gutter == null) return group(items, 0);
  const full = items.filter(it => it.x < gutter - 1 && it.x + it.w > gutter + 1);
  const L = group(items.filter(it => it.x + it.w <= gutter + 1 && !full.includes(it)), 1);
  const R = group(items.filter(it => it.x >= gutter - 1 && !full.includes(it) && !(it.x + it.w <= gutter + 1)), 2);
  const F = group(full, 0);
  const top = Math.min(...[...L, ...R].map(l => l.y));
  return [...F.filter(l => l.y < top), ...L, ...R, ...F.filter(l => l.y >= top)];
}

/** The plain text of some items, with spaces where there are gaps. */
function peText(items) {
  let t = '', end = null;
  for (const it of items) {
    if (end != null && it.x - end > it.size * 0.15 && !/\s$/.test(t) && !/^\s/.test(it.s)) t += ' ';
    t += it.s; end = it.x + it.w;
  }
  return t.replace(/\s+/g, ' ').trim();
}

/** Reads the PDF: its pages' lines (with fonts), figures, printed page numbers. */
async function peReadPdf(data, opts, progress) {
  pdfjsLib.GlobalWorkerOptions.workerSrc = 'lib/pdf.worker.min.js';
  const pdf = await pdfjsLib.getDocument({ data: new Uint8Array(data) }).promise;
  let labels = null; try { labels = await pdf.getPageLabels(); } catch (_) {}
  let meta = {}; try { meta = await pdf.getMetadata(); } catch (_) {}
  // the outline: where its top entries begin (chapters)
  const outline = [];
  try {
    const ol = await pdf.getOutline();
    for (const o of ol || []) {
      let dest = o.dest; if (typeof dest === 'string') dest = await pdf.getDestination(dest);
      if (!Array.isArray(dest) || !dest[0]) continue;
      try {
        const idx = typeof dest[0] === 'object' ? await pdf.getPageIndex(dest[0]) : dest[0];
        const top = dest[1] && /XYZ|FitH|FitBH/.test(dest[1].name || '') && typeof dest[3] === 'number' ? dest[3] : null;
        outline.push({ title: String(o.title || '').replace(/\s+/g, ' ').trim(), page: idx + 1, top });
      } catch (_) {}
    }
  } catch (_) {}
  const pages = [];
  for (let i = 1; i <= pdf.numPages; i++) {
    if (i % 5 === 1) progress(`Reading the PDF: page ${i} of ${pdf.numPages}`);
    const page = await pdf.getPage(i);
    const vp = page.getViewport({ scale: 1 }), W = vp.width, H = vp.height;
    const tc = await page.getTextContent();
    const ops = await page.getOperatorList();
    const fonts = new Map();
    const fontOf = id => {
      if (!fonts.has(id)) { let f = null; try { if (page.commonObjs.has(id)) f = page.commonObjs.get(id); } catch (_) {} fonts.set(id, peFontStyle(f, tc.styles[id] && tc.styles[id].fontFamily)); }
      return fonts.get(id);
    };
    const items = [];
    for (const it of tc.items) {
      if (!it.str || !it.str.trim()) continue;
      const t = pdfjsLib.Util.transform(vp.transform, it.transform);
      const size = Math.hypot(t[2], t[3]);
      if (!size || Math.abs(t[1]) > size * 0.2) continue;   // turned text (a label up the margin) is left out
      const f = fontOf(it.fontName);
      items.push({ s: peLig(it.str), x: t[4], y: t[5], w: it.width * (vp.scale || 1), size, i: f.i, b: f.b, sc: f.sc, mono: f.mono, gl: f.glyphless });
    }
    const figs = peFigureBoxes(ops, vp.transform, W, H);
    const lines = peLines(items, figs, W, H);
    // a line with a small drawn dot just before it is a list item (its bullet is a shape, not a letter)
    for (const ln of lines) if (figs.dots.some(d => d.x1 <= ln.x0 + 0.5 && ln.x0 - d.x1 < ln.size * 2.5 && (d.y0 + d.y1) / 2 < ln.y && (d.y0 + d.y1) / 2 > ln.y - ln.size)) ln.dot = true;
    const textWords = items.reduce((n, it) => n + (it.s.match(/\p{L}+/gu) || []).length, 0);
    const scan = figs.some(f => f.full) && (textWords < 5 || items.every(it => it.gl));   // a picture of the whole page, and no real text: a scan
    pages.push({ n: i, W, H, lines, figs, scan, glyphless: items.length && items.filter(it => it.gl).length > items.length / 2, pdfLabel: labels ? labels[i - 1] || '' : '' });
    page.cleanup();
    if (opts.stop && opts.stop.stop) { await pdf.destroy(); throw new Error('Stopped.'); }
  }
  // the size of the body text: what most letters are set in
  const all = pages.flatMap(p => p.lines);
  const B = peMode(all.map(l => [l.size, l.text.length]), 0.25) || 10;
  // running heads and feet (small lines near the edge), and the printed page numbers
  pages.forEach(p => {
    const edge = Math.max(p.H * 0.08, 40);
    p.lines.forEach(ln => { ln.zone = ln.size <= B * 1.12 ? (ln.y < edge ? 'head' : ln.y > p.H - edge ? 'foot' : '') : ''; });
    // the top line, with the page number at one end and a gap below it, is a running head even when it is found only once
    const byY = p.lines.slice().sort((a, b) => a.y - b.y), t = byY[0], u = byY[1];
    if (t && t.zone === 'head' && t.text.length < 90 && /^\s*(\d{1,4}|[ivxlcdm]{1,7})\s+\S|\S\s+(\d{1,4}|[ivxlcdm]{1,7})\s*$/i.test(t.text) && (!u || u.y - t.y > t.size * 1.6)) t.running = true;
  });
  pgRunning(pages);
  const source = pgLabelPages(pages, labels, opts);
  return { pdf, pages, B, outline, meta, source, labels };
}

// ------------------------------------------------------------------ structure

/** The lines of the whole book → blocks (headings, paragraphs, quotations, list items, tables, figures,
   footnotes), each with its runs of styled text and the page markers in place. */
function peBlocks(doc) {
  const { pages, B } = doc;
  // line spacing of the body text
  const gaps = [];
  pages.forEach(p => { for (let k = 1; k < p.body.length; k++) { const a = p.body[k - 1], b = p.body[k]; if (a.col === b.col && Math.abs(a.size - B) < 0.6 && Math.abs(b.size - B) < 0.6 && b.y > a.y) gaps.push(b.y - a.y); } });
  const G = peMedian(gaps.filter(g => g < B * 3)) || B * 1.2;
  // the left and right edges of the text on each page and column (pages facing each other differ)
  const edges = new Map();
  const edgeOf = (p, col) => {
    const k = p.n + '|' + col; if (edges.has(k)) return edges.get(k);
    edges.set(k, null);
    const ls = p.body.filter(l => l.col === col && Math.abs(l.size - B) < 0.6 && l.text.length > 20);
    let e = null;
    if (ls.length >= 4) {
      const xs = ls.map(l => l.x0).sort((a, b) => a - b), ends = ls.map(l => l.x1).sort((a, b) => a - b);
      e = { L: peMode(xs.map(x => [x, 1]), 1), R: ends[Math.floor(ends.length * 0.8)] };
    } else {   // a short page: the edges of the nearest page on the same side
      for (let d = 2; d < 12 && !e; d += 2) for (const q of [pages[p.n - 1 - d], pages[p.n - 1 + d]]) if (q && !e) { const f = edgeOf(q, col); if (f && !f.guess) e = Object.assign({}, f, { guess: true }); }
      if (!e) { const ls2 = p.body.filter(l => l.col === col); e = ls2.length ? { L: Math.min(...ls2.map(l => l.x0)), R: Math.max(...ls2.map(l => l.x1)), guess: true } : { L: 0, R: p.W, guess: true }; }
    }
    edges.set(k, e); return e;
  };

  // heading styles: lines clearly bigger than the text, or bold lines standing alone
  const isHeadLine = (ln, prev, next, e) => {
    if (ln.text.length > 160) return false;
    if (ln.size >= B * 1.15) return /\p{L}{2}|\p{N}/u.test(ln.text);
    const allBold = ln.items.every(it => it.b || !it.s.trim());
    const alone = (!prev || ln.y - prev.y > G * 1.35 || prev.col !== ln.col) && (!next || next.y - ln.y > G * 1.2 || next.col !== ln.col);
    return allBold && alone && ln.x1 < e.R - 2 * B && !/[.,;]$/.test(ln.text) && /\p{L}/u.test(ln.text);
  };

  const blocks = [];
  const notes = [];   // footnotes: { page, mark, runs }
  let pendingPages = [];   // markers waiting for the next thing on a page (blank pages before it)
  let para = null;   // the paragraph being built
  const runsOf = (ln, out) => {
    for (const it of ln.items) {
      const s = it.s;
      const mark = it.sup && PE_MARK.test(s.trim());
      if (mark && out.kind !== 'fn') { out.runs.push({ ref: s.trim(), refPage: ln.page, x: it.x, w: it.w, size: it.size }); continue; }
      out.runs.push({ s, i: it.i, b: it.b, sc: it.sc, mono: it.mono, sup: it.sup && !mark, sub: it.sub, x: it.x, w: it.w, size: it.size });
    }
  };
  // joins a line onto a block: a space between, or a word broken over the lines put back together
  const append = (blk, ln) => {
    // page markers waiting at the end go before the new line's first word (or after a word broken across the pages)
    const tail = []; while (blk.runs.length && blk.runs[blk.runs.length - 1].page) tail.unshift(blk.runs.pop());
    const last = [...blk.runs].reverse().find(r => r.s != null);
    const firstItem = ln.items[0];
    let joined = false;
    if (last) {
      // a word broken over the lines with a hyphen (the hyphen may be a run of its own)
      const texts = blk.runs.filter(r => r.s != null && r.s !== ''), lt = texts[texts.length - 1], pt = texts[texts.length - 2];
      const lower = firstItem && /^\p{Ll}/u.test(firstItem.s);
      if (lower && /\p{L}[-‐­]$/u.test(lt.s)) { lt.s = lt.s.slice(0, -1); joined = true; }
      else if (lower && /^[-‐­]$/.test(lt.s) && pt && /\p{L}$/u.test(pt.s)) { lt.s = ''; joined = true; }
      else blk.runs.push({ s: ' ' });
    }
    // gaps inside the line
    const before = blk.runs.length;
    runsOf(ln, blk);
    for (let k = before + 1; k < blk.runs.length; k++) {
      const a = blk.runs[k - 1], b = blk.runs[k];
      if (a.x != null && b.x != null && b.x - (a.x + a.w) > Math.min(a.size, b.size) * 0.15 && !/\s$/.test(a.s) && !/^\s/.test(b.s)) blk.runs.splice(k, 0, { s: ' ' }), k++;
    }
    if (tail.length) {
      let at = before;
      if (joined) {   // after the rest of the broken word: at the first space in the new line
        at = blk.runs.length;
        for (let k = before; k < blk.runs.length; k++) {
          const r = blk.runs[k]; if (r.s == null) continue;
          const m = /\s/.exec(r.s);
          if (m) { if (m.index > 0) { blk.runs.splice(k + 1, 0, Object.assign({}, r, { s: r.s.slice(m.index) })); r.s = r.s.slice(0, m.index); at = k + 1; } else at = k; break; }
        }
      }
      blk.runs.splice(at, 0, ...tail);
    }
    blk.lines.push(ln);
  };
  // a table or picture set in the middle of a paragraph: the paragraph stays open and goes on after it
  const floatIn = () => {
    const pl = para && para.lines[para.lines.length - 1];
    if (pl && (para.kind === 'p' || para.kind === 'li')) {
      const e2 = edgeOf(pages[pl.page - 1], pl.col);
      if (pl.x1 >= e2.R - 2 * pl.size && !PE_END.test(pl.text)) { para.float = true; return; }
    }
    para = null;
  };
  const putPages = blk => { if (pendingPages.length) { blk.runs.splice(blk.lines.length ? blk.runs.length : 0, 0, ...pendingPages.map(p => ({ page: p }))); pendingPages = []; } };
  const start = (kind, ln, extra) => {
    const blk = Object.assign({ kind, runs: [], lines: [], page: ln ? ln.page : null }, extra);
    putPages(blk);
    if (ln) append(blk, ln);
    blocks.push(blk);
    return blk;
  };

  for (const p of pages) {
    const pageInfo = { n: p.n, label: p.label || '' };
    if (pageInfo.label) pendingPages.push(pageInfo);
    const body = p.body.slice();
    body.forEach(l => { l.page = p.n; });
    // footnotes: the small lines at the foot of the page (of each column), below a gap
    const startsWithMark = l => (l.items[0] && l.items[0].sup) || /^([0-9]{1,3}|[*†‡§¶]{1,3})[.\s)]/.test(l.text);
    const fnSet = new Set();
    for (const col of [...new Set(body.map(l => l.col))]) {
      const cl = body.filter(l => l.col === col);
      const foot = [];
      for (let k = cl.length - 1; k >= 0; k--) { const l = cl[k]; if (l.size < B * 0.93 && l.y > p.H * 0.5) foot.unshift(l); else break; }
      if (!foot.length) continue;
      const above = cl[cl.length - foot.length - 1];
      if (above ? (foot[0].y - above.y > G * 1.25 || startsWithMark(foot[0])) && foot.some(startsWithMark) : startsWithMark(foot[0])) foot.forEach(l => fnSet.add(l));
    }
    const main = body.filter(l => !fnSet.has(l)), fns = body.filter(l => fnSet.has(l));
    // pictures, put among the lines by where they stand
    const figs = p.scan ? [{ x0: 0, y0: 0, x1: p.W, y1: p.H, full: true, kind: 'page' }] : p.figs.filter(f => !f.full);
    const flow = main.map(l => ({ line: l }));
    for (const f of figs) {
      const col = p.lines.some(l => l.col) ? ((f.x0 + f.x1) / 2 < p.W / 2 ? 1 : 2) : 0;
      let at = flow.findIndex(x => x.line && x.line.col === col && x.line.y - x.line.size > f.y0);
      if (at < 0) at = flow.findIndex(x => x.line && x.line.col > col);
      flow.splice(at < 0 ? flow.length : at, 0, { fig: f });
    }
    if (p.scan) main.length = 0;   // a scanned page: the picture of the page (its text layer, if any, is not trusted)
    // a figure drawn with lines and shapes (not a picture): the empty space beside its caption
    for (let k = 0; k < flow.length; k++) {
      const ln = flow[k].line;
      if (!ln || !PE_CAPTION.test(ln.text) || (flow[k - 1] && flow[k - 1].fig) || (flow[k + 1] && flow[k + 1].fig)) continue;
      const e = edgeOf(p, ln.col);
      const same = d => flow[k + d] && flow[k + d].line && flow[k + d].line.col === ln.col ? flow[k + d].line : null;
      const prev = same(-1), next = same(1), top = Math.max(p.H * 0.07, 30), bottom = p.H - Math.max(p.H * 0.07, 30);
      const above = ln.y - ln.size - (prev ? prev.y + prev.size * 0.3 : top);
      const below = (next ? next.y - next.size : bottom) - (ln.y + ln.size * 0.4);
      if (above > G * 3) { flow.splice(k, 0, { fig: { x0: e.L - 2, x1: e.R + 2, y0: (prev ? prev.y + prev.size * 0.3 : top) + 2, y1: ln.y - ln.size * 1.1, kind: 'vector' } }); k++; }
      else if (below > G * 3 && !(next && PE_CAPTION.test(next.text))) {
        // the caption above, its figure below: the caption's lines first (they become the figure's caption)
        let j = k; while (flow[j + 1] && flow[j + 1].line && flow[j + 1].line.col === ln.col && flow[j + 1].line.y - flow[j].line.y < G * 1.5) j++;
        const lastCap = flow[j].line, nx = same(j - k + 1);
        const y0 = lastCap.y + lastCap.size * 0.4, y1 = (nx ? nx.y - nx.size : bottom) - 2;
        if (y1 - y0 > G * 3) flow.splice(j + 1, 0, { fig: { x0: e.L - 2, x1: e.R + 2, y0, y1, kind: 'vector' } });
      }
    }
    for (let k = 0; k < flow.length; k++) {
      const x = flow[k];
      if (x.used) continue;
      if (x.fig) {
        // a caption just above it (taken out of the text first, so that the paragraph it interrupted can go on)
        const pv0 = blocks[blocks.length - 1];
        let capAbove = null;
        if (pv0 && pv0 === para && pv0.kind === 'p' && pv0.lines.length <= 3 && PE_CAPTION.test(pv0.lines[0].text) && pv0.lines[0].page === p.n) {
          capAbove = blocks.pop(); const up = blocks[blocks.length - 1]; para = up && (up.kind === 'p' || up.kind === 'li') ? up : null;
        }
        floatIn();
        const b = start('fig', null, { fig: x.fig, pdfPage: p.n }); b.page = p.n;
        if (capAbove) { b.caption = { runs: capAbove.runs.filter(r => !r.page) }; b.runs.unshift(...capAbove.runs.filter(r => r.page)); }
        // its caption: the next lines, if they begin "Figure …"
        const nx = flow[k + 1] && flow[k + 1].line;
        if (!capAbove && nx && PE_CAPTION.test(nx.text)) {
          b.capLines = [];
          for (let j = k + 1; j < flow.length && flow[j].line && !flow[j].used; j++) {
            const l = flow[j].line, before = flow[j - 1].line;
            if (j > k + 1 && (l.y - before.y > G * 1.5 || l.size > B * 1.1)) break;
            b.capLines.push(l); flow[j].used = true;
          }
          b.caption = { runs: [], lines: [] }; b.capLines.forEach(l => append(b.caption, l));
        }
        continue;
      }
      const ln = x.line;
      const prevX = flow.slice(0, k).reverse().find(y => y.line && !y.used);
      const prev = prevX ? prevX.line : null;
      const next = flow[k + 1] && flow[k + 1].line;
      const e = edgeOf(p, ln.col);
      const s = ln.size;
      // a table: two or more lines in a row split into cells by wide gaps, with columns that line up
      if (ln.segs.length >= 2 && !isHeadLine(ln, prev, next, e)) {
        const run = [];
        for (let j = k; j < flow.length && flow[j].line && !flow[j].used && flow[j].line.col === ln.col; j++) {
          const l = flow[j].line, up = run[run.length - 1];
          if (up && l.y - up.y > G * 2.2) break;
          if (l.segs.length >= 2 || (up && l.segs.length === 1 && l.size <= B * 1.02 && run.some(r => r.segs.some(sg => Math.abs(sg.x0 - l.segs[0].x0) < B)))) run.push(l);
          else break;
        }
        while (run.length && run[run.length - 1].segs.length < 2) run.pop();
        let tbl = run.length >= 2 ? peTable(run, B) : null;
        const cap = blocks[blocks.length - 1];
        const captioned = cap && cap.kind === 'p' && cap.lines.length <= 3 && PE_TCAPTION.test(cap.lines[0].text) && cap.lines[0].page === p.n;
        // two lines of prose with a wide space each are not a table: a small table needs a caption, three columns or wide gaps
        if (tbl && !captioned && run.length < 3 && tbl.cols < 3) tbl = null;
        if (tbl && !captioned && tbl.cols === 2) {
          const gaps = run.filter(l => l.segs.length >= 2).map(l => Math.max(...l.segs.slice(1).map((sg, i) => sg.x0 - l.segs[i].x1)) / l.size);
          if (Math.min(...gaps) < 1.6) tbl = null;
        }
        if (tbl) {
          if (captioned) {
            blocks.pop(); tbl.caption = cap.runs.filter(r => !r.page); pendingPages.unshift(...cap.runs.filter(r => r.page).map(r => r.page));
            const up = blocks[blocks.length - 1]; para = up && (up.kind === 'p' || up.kind === 'li') ? up : null;   // the paragraph the caption interrupted
          }
          floatIn();
          start('table', null, Object.assign(tbl, { page: p.n }));
          for (let j = 0; j < run.length; j++) flow[k + j].used = true;
          continue;
        }
      }
      // a heading
      if (isHeadLine(ln, prev, next, e)) {
        const last = blocks[blocks.length - 1];
        // a heading in two or three lines, set the same way
        if (last && last.kind === 'h' && para === null && last.lines.length < 4 && Math.abs(last.size - s) < 0.3 && last.lines[last.lines.length - 1].page === p.n && ln.y - last.lines[last.lines.length - 1].y < s * 1.8 && !PE_CHAPTER_LABEL.test(last.lines[0].text)) { append(last, ln); continue; }
        para = null;
        start('h', ln, { size: s, bold: ln.items.every(it => it.b || !it.s.trim()), top: ln.y, pdfPage: p.n });
        continue;
      }
      const indent = ln.x0 - e.L;
      const bullet = PE_BULLET.exec(ln.text) || ln.dot;
      // does this line go on with the paragraph before?
      let cont = false;
      if (para && para.lines.length) {
        const pl = para.lines[para.lines.length - 1];
        const samePage = pl.page === p.n && pl.col === ln.col;
        const pe = samePage ? e : edgeOf(pages[pl.page - 1], pl.col);
        const ownR = para.lines.length > 1 && samePage ? Math.max(...para.lines.map(l => l.x1)) : pe.R;   // a quotation is narrower than the page
        const prevShort = pl.x1 < Math.min(pe.R, ownR + 1) - 2 * s;
        const ended = PE_END.test(pl.text);
        if (Math.abs(pl.size - s) > Math.max(0.6, B * 0.06)) cont = false;
        else if (bullet) cont = false;
        else if (samePage) {
          const dy = ln.y - pl.y;
          if (para.float) cont = Math.abs(ln.x0 - (para.lines.length > 1 ? para.lines[para.lines.length - 1].x0 : e.L)) < 0.6 * s && !(prevShort || ended);
          else if (dy > Math.max(G, s * 1.15) * 1.45 || dy < 0) cont = false;
          else if (ln.x0 > pl.x0 + 0.6 * s) cont = !(prevShort || ended) || (para.hang != null && Math.abs(ln.x0 - para.hang) < 0.6 * s && !prevShort);
          else if (ln.x0 < pl.x0 - 0.6 * s) cont = !prevShort || (para.lines.length === 1 && !ended && pl.x0 - ln.x0 < 4 * s);   // after an indented first line
          else cont = !(prevShort && ended);
        } else {
          // on to a new page or column: the paragraph goes on unless it ended there or this line begins a new one
          // (measured from the paragraph's own left edge: a list item or a quotation is set in)
          const bodyX = para.hang != null ? para.hang : para.lines.length > 1 ? Math.min(...para.lines.slice(1).map(l => l.x0)) : pe.L;
          cont = !prevShort && Math.abs(indent - (bodyX - pe.L)) < 0.6 * s;
        }
      }
      if (para) para.float = false;
      if (cont) {
        putPages(para);
        append(para, ln);
        continue;
      }
      // a new paragraph, quotation or list item
      const kind = bullet ? 'li' : 'p';
      para = start(kind, ln, { left: ln.x0, size: s, pdfPage: p.n, page: p.n });
      if (bullet) {   // the bullet itself goes; its text starts after it
        const r = para.runs.find(r2 => r2.s != null && r2.s.trim());
        if (r && !ln.dot) r.s = r.s.replace(/^\s*[•▪◦●‣∙·■□–—-]\s*/, '');
        const sp = para.runs.find(r2 => r2.s != null && r2.s !== '');   // the space after the bullet
        if (sp && !sp.s.trim()) sp.s = '';
        const second = ln.dot ? ln.items[0] : ln.items.find(it => !PE_BULLET.test(it.s + ' ') && it.x > ln.x0 + 1);
        para.hang = second ? second.x : ln.x0 + s;
      }
    }
    // footnotes of the page
    let fn = null;
    for (const l of fns) {
      const first = l.items[0];
      const m = first && first.sup && PE_MARK.test(first.s.trim()) ? first.s.trim() : (/^([0-9]{1,3}|[*†‡§¶]{1,3})[.\s)]/.exec(l.text) || [])[1];
      if (m) {
        fn = { page: p.n, mark: m, runs: [], lines: [], kind: 'fn' };
        notes.push(fn);
        append(fn, l);
        // the mark itself is not part of the note's text
        const r = fn.runs.find(r2 => r2.s != null && r2.s.trim());
        if (r) r.s = r.s.trim() === m ? '' : r.s.replace(new RegExp('^\\s*' + m.replace(/[*.?+^$()[\]{}|\\]/g, '\\$&') + '[.)]?\\s*'), '');
      } else if (fn) append(fn, l);
      else if (notes.length) append(notes[notes.length - 1], l);   // a note that runs on from the page before
    }
  }
  if (pendingPages.length && blocks.length) { const last = blocks[blocks.length - 1]; last.runs.push(...pendingPages.map(pg => ({ page: pg, after: true }))); pendingPages = []; }

  // quotations and centred lines: paragraphs set in from both sides
  for (const b of blocks) {
    if (b.kind !== 'p' || !b.lines.length) continue;
    const ln0 = b.lines[0], pg = pages[ln0.page - 1], e = edgeOf(pg, ln0.col);
    const rest = b.lines.length > 1 ? b.lines.slice(1) : b.lines;
    const left = Math.min(...rest.map(l => l.x0)) - e.L;
    const full = b.lines.slice(0, -1);
    const right = full.length ? e.R - Math.max(...full.map(l => l.x1)) : 0;
    if (left > 1.2 * b.size && (right > 1.2 * b.size || b.size < B * 0.97 || b.lines.length === 1)) {
      const centred = b.lines.every(l => Math.abs((l.x0 - e.L) - (e.R - l.x1)) < b.size * 1.5) && b.lines.length <= 4;
      b.kind = centred ? 'center' : 'quote';
    }
    b.indented = ln0.x0 - e.L > 0.6 * b.size && b.kind === 'p';
  }
  return { blocks, notes, B, G };
}

/** Lines that line up in columns → a table: { rows: [[cells]], head } */
function peTable(lines, B) {
  // the columns: where the text of the rows stands, merged across the rows
  const spans = lines.flatMap(l => l.segs.map(s => [s.x0, s.x1])).sort((a, b) => a[0] - b[0]);
  const cols = [];
  for (const [a, b] of spans) {
    const c = cols[cols.length - 1];
    if (c && a <= c[1] + B * 0.4) c[1] = Math.max(c[1], b); else cols.push([a, b]);
  }
  if (cols.length < 2 || cols.length > 12) return null;
  const rows = [];
  for (const l of lines) {
    const cells = cols.map(() => []);
    for (const s of l.segs) {
      const mid = (s.x0 + s.x1) / 2;
      let ci = cols.findIndex(c => mid >= c[0] - 1 && mid <= c[1] + 1);
      if (ci < 0) ci = cols.reduce((best, c, i) => Math.abs((c[0] + c[1]) / 2 - mid) < Math.abs((cols[best][0] + cols[best][1]) / 2 - mid) ? i : best, 0);
      cells[ci].push(...s.items);
    }
    // a row with nothing in the first column goes on with the row above (a cell that runs over two lines)
    if (rows.length && !cells[0].length && cells.filter(c => c.length).length <= Math.ceil(cols.length / 2)) {
      const up = rows[rows.length - 1];
      cells.forEach((c, i) => { if (c.length) up[i].push({ s: ' ', x: 0, w: 0, size: B }, ...c); });
      continue;
    }
    rows.push(cells);
  }
  if (rows.length < 2) return null;
  const numeric = c => /^[\s\-–−+]*[0-9][0-9\s.,%−–-]*$/.test(c.map(it => it.s).join(''));
  // a header row: words over a column of numbers, or bold over plain
  const head = rows[0].some((c, i) => c.length && !numeric(c) && rows.slice(1).filter(r => r[i].length && numeric(r[i])).length >= (rows.length - 1) / 2)
    || (rows[0].every(c => !c.length || c.every(it => it.b || !it.s.trim())) && rows.slice(1).some(r => r.some(c => c.some(it => !it.b && it.s.trim()))));
  return { rows, head, cols: cols.length };
}

// ------------------------------------------------------------------ writing

const peEsc = s => String(s).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

/** Runs of styled text → XHTML, with page markers and note references. */
function peRunsHtml(runs, ctx) {
  let out = '', open = null;
  const tagsOf = r => [r.mono && /\p{L}/u.test(r.s) && 'code', r.b && 'strong', r.i && /\p{L}/u.test(r.s) && 'em', r.sc && 'span class="smallcaps"', r.sup && 'sup', r.sub && 'sub'].filter(Boolean);
  const close = () => { if (open) { out += open.slice().reverse().map(t => '</' + t.split(' ')[0] + '>').join(''); open = null; } };
  const same = (a, b) => a && b && a.join('|') === b.join('|');
  // the text of a run, with the trailing spaces taken out of styled runs (so "<em>word </em>" becomes "<em>word</em> ")
  for (let k = 0; k < runs.length; k++) {
    const r = runs[k];
    if (r.page) { close(); out += ctx.marker(r.page); continue; }
    if (r.ref != null) { close(); out += ctx.ref(r); continue; }
    if (!r.s) continue;
    if (/^\s+$/.test(r.s)) {   // a plain space: it joins whatever style is on either side
      const nx = runs.slice(k + 1).find(q => q.s && q.s.trim() || q.page || q.ref != null);
      if (open && nx && nx.s && same(open, tagsOf(nx))) { out += ' '; continue; }
      close(); out += ' '; continue;
    }
    const tags = tagsOf(r);
    if (!same(open, tags)) { close(); if (tags.length) { out += tags.map(t => '<' + t + '>').join(''); open = tags; } }
    out += peEsc(r.s);
  }
  close();
  return out.replace(/ {2,}/g, ' ').replace(/^ | $/g, '');
}

/** The blocks → chapters for wcEpub: { root, title, toc, pages, ids, kind, info } */
function peChapters(doc, st, opts) {
  const { blocks, notes, B } = st;
  // "Chapter 3" over the chapter's title: a label, not a heading of its own
  blocks.forEach((b, k) => {
    const nx = blocks[k + 1];
    if (b.kind === 'h' && nx && nx.kind === 'h' && PE_CHAPTER_LABEL.test(b.lines.map(l => l.text).join(' ')) && b.lines[0].page === nx.lines[0].page) b.kind = 'label';
  });
  // heading levels: the styles used more than once, by size (bold before plain); one-off styles (a title page) by size among them
  const hs = blocks.filter(b => b.kind === 'h');
  const key = b => (Math.round(b.size * 2) / 2) + (b.bold ? 'b' : '');
  const count = new Map(); hs.forEach(b => count.set(key(b), (count.get(key(b)) || 0) + 1));
  let ranked = [...count.keys()].filter(k => count.get(k) > 1);
  if (!ranked.length) ranked = [...count.keys()];
  ranked.sort((a, b) => parseFloat(b) - parseFloat(a) || (b.endsWith('b') - a.endsWith('b')));
  hs.forEach(b => {
    let i = ranked.indexOf(key(b));
    if (i < 0) { i = ranked.findIndex(k => parseFloat(k) <= b.size + 0.25); if (i < 0) i = ranked.length; }
    b.level = Math.min(4, i + 1);
  });
  blocks.forEach((b, k) => { if (b.kind === 'label') b.level = (blocks[k + 1] && blocks[k + 1].level) || 1; });
  const top = 1;
  // where chapters begin: the top headings when they are chapter-sized (an article's sections stay in one file),
  // and the pages the outline's top entries point to when they are chapters (a few pages each)
  const starts = new Map();
  // chapters begin a page: most of the top headings stand first on theirs (an article's sections run on)
  const tops = hs.filter(b => b.kind === 'h' && b.level === top);
  const firstOnPage = b => { const pg = doc.pages[b.page - 1], y = b.lines[0].y; return !pg.body.some(l => l.y < y - 1 && !(l.size > B * 1.15 && PE_CHAPTER_LABEL.test(l.text))); };
  const chapterSized = tops.length >= 2 && tops.filter(firstOnPage).length >= tops.length * 0.6;
  if (chapterSized) blocks.forEach((b, k) => { if ((b.kind === 'h' && b.level === top) || (b.kind === 'label')) { if (!(b.kind === 'h' && blocks[k - 1] && blocks[k - 1].kind === 'label')) starts.set(k, null); } });
  const outline = doc.outline.length >= 2 && doc.pages.length / doc.outline.length >= 3 ? doc.outline : [];
  for (const o of outline) {
    let k = blocks.findIndex(b => (b.kind === 'h' || b.kind === 'label') && b.page === o.page);
    if (k < 0) k = blocks.findIndex(b => b.page === o.page && b.lines && b.lines.length && b.lines[0].page === o.page);
    if (k < 0) continue;
    if (blocks[k].kind === 'h' && blocks[k - 1] && blocks[k - 1].kind === 'label' && blocks[k - 1].page === o.page) k--;
    starts.set(k, o.title);
  }
  const cut = [...starts.keys()].sort((a, b) => a - b);
  if (!cut.length || cut[0] > 0) cut.unshift(0);
  const parts = cut.map((s, i) => ({ from: s, to: i + 1 < cut.length ? cut[i + 1] : blocks.length, title: starts.get(s) }));
  // a part that is only page markers (an empty page before a chapter) joins the next one
  const isEmpty = pt => blocks.slice(pt.from, pt.to).every(b => !b.runs.some(r => r.s && r.s.trim()) && b.kind !== 'fig' && b.kind !== 'table');
  for (let i = parts.length - 2; i >= 0; i--) if (isEmpty(parts[i])) { parts[i + 1].from = parts[i].from; parts.splice(i, 1); }

  // notes: each reference linked to its note on the same page (or the next), and back
  let nid = 0;
  const noteFor = new Map();   // ref run → note
  const byPage = new Map(); notes.forEach(n => { const k = n.page + '|' + n.mark; if (!byPage.has(k)) byPage.set(k, n); });
  blocks.forEach(b => b.runs.forEach(r => {
    if (r.ref == null) return;
    const n = byPage.get(r.refPage + '|' + r.ref) || byPage.get((r.refPage + 1) + '|' + r.ref);
    if (n && !n.ref) { n.id = 'fn' + (++nid); n.ref = r; r.id = 'fnref' + nid; noteFor.set(r, n); }
  }));
  notes.forEach(n => { if (!n.id) n.id = 'fn' + (++nid); });

  const pagesUsed = new Map();
  let fig = 0;
  const chapters = [];
  parts.forEach((pt, ci) => {
    const html = [], pageList = [], chNotes = [];
    const ctx = {
      marker: pg => {
        let id = 'page-' + pg.label.replace(/[^A-Za-z0-9]/g, '_');
        const n = (pagesUsed.get(id) || 0) + 1; pagesUsed.set(id, n); if (n > 1) id += '-' + n;
        pageList.push([pg.label, id, pg.n]);
        return `<span class="pagenum" epub:type="pagebreak" role="doc-pagebreak" id="${id}" aria-label="${peEsc(pg.label)}" data-page="${peEsc(pg.label)}">${peEsc(opts.label || '')}${peEsc(pg.label)}</span>`;
      },
      ref: r => {
        const n = noteFor.get(r);
        if (!n) return `<sup>${peEsc(r.ref)}</sup>`;
        chNotes.push(n);
        return `<a epub:type="noteref" role="doc-noteref" id="${r.id}" href="#${n.id}"><sup>${peEsc(r.ref)}</sup></a>`;
      },
    };
    let title = '', h1 = 0, list = null, firstHead = '';
    const toc = [];
    for (let k = pt.from; k < pt.to; k++) {
      const b = blocks[k];
      if (b.kind !== 'li' && list) { html.push('</ul>'); list = null; }
      if ((b.kind === 'h' || b.kind === 'label') && b.runs.filter(r => r.s && r.s.trim()).every(r => r.b)) b.runs.forEach(r => { r.b = false; });   // a heading set in bold: bold is its style, not emphasis
      const inner = () => peRunsHtml(b.runs, ctx);
      if (b.kind === 'h') {
        const lvl = Math.min(6, Math.max(1, b.level - top + 1));
        const id = 'h' + ci + '-' + (toc.length + 1);
        // a page marker at the very start goes before the heading, not inside it
        const lead = []; while (b.runs[0] && b.runs[0].page) lead.push(b.runs.shift());
        html.push(lead.map(r => ctx.marker(r.page)).join('') + `<h${lvl} id="${id}">${inner()}</h${lvl}>`);
        const text = b.runs.filter(r => r.s).map(r => r.s).join('').replace(/\s+/g, ' ').trim();
        if (lvl <= 2) toc.push([lvl, text, id]);
        if (lvl === 1) { h1++; if (!title) title = text; }
        if (!firstHead) firstHead = text;
      } else if (b.kind === 'label') html.push(`<p class="chapter-label">${inner()}</p>`);
      else if (b.kind === 'li') { if (!list) { html.push('<ul>'); list = true; } html.push(`<li>${inner()}</li>`); }
      else if (b.kind === 'quote') {
        const prevQ = html.length && /<\/blockquote>$/.test(html[html.length - 1]) && blocks[k - 1] && blocks[k - 1].kind === 'quote';
        if (prevQ) html[html.length - 1] = html[html.length - 1].replace(/<\/blockquote>$/, `<p>${inner()}</p></blockquote>`);
        else html.push(`<blockquote><p>${inner()}</p></blockquote>`);
      } else if (b.kind === 'center') html.push(`<p class="center">${inner()}</p>`);
      else if (b.kind === 'p') html.push(`<p${b.indented ? '' : ' class="noindent"'}>${inner()}</p>`);
      else if (b.kind === 'fig') {
        const name = `fig-${String(++fig).padStart(3, '0')}`;
        b.imageName = name;
        const lead = b.runs.filter(r => r.page).map(r => ctx.marker(r.page)).join('');
        const cap = b.caption ? `<figcaption>${peRunsHtml(b.caption.runs, ctx)}</figcaption>` : '';
        html.push(lead + `<figure id="${name}"><img src="images/${name}.${b.fig.kind === 'image' || b.fig.kind === 'page' ? 'jpg' : 'png'}" alt="${b.caption ? peEsc(b.caption.runs.filter(r => r.s).map(r => r.s).join('').trim().slice(0, 200)) : ''}"/>${cap}</figure>`);
      } else if (b.kind === 'table') {
        const lead = b.runs.filter(r => r.page).map(r => ctx.marker(r.page)).join('');
        const cell = (c, tag) => `<${tag}>${peRunsHtml(peCellRuns(c), ctx)}</${tag}>`;
        const rows = b.rows.map((r, i) => `<tr>${r.map(c => cell(c, b.head && i === 0 ? 'th' : 'td')).join('')}</tr>`);
        const cap = b.caption ? `<caption>${peRunsHtml(b.caption, ctx)}</caption>` : '';
        html.push(lead + `<div class="table-wrap"><table>${cap}${b.head ? `<thead>${rows[0]}</thead><tbody>${rows.slice(1).join('')}</tbody>` : `<tbody>${rows.join('')}</tbody>`}</table></div>`);
      }
    }
    if (list) html.push('</ul>');
    if (chNotes.length) {
      html.push('<section class="endnotes" epub:type="footnotes" role="doc-endnotes">' + chNotes.map(n =>
        `<aside class="note" epub:type="footnote" role="doc-footnote" id="${n.id}"><p><a class="note-label" href="#${n.ref.id}">${peEsc(n.mark)}</a>${peRunsHtml(n.runs, { marker: () => '', ref: r => `<sup>${peEsc(r.ref)}</sup>` })}</p></aside>`).join('') + '</section>');
    }
    chapters.push({ html: html.join('\n'), title: title || pt.title || firstHead, toc, pageList, from: pt.from, to: pt.to });
  });
  // notes no reference was found for: at the end of the chapter their page is in
  const orphans = notes.filter(n => !n.ref);
  for (const n of orphans) {
    const ch = chapters.find(c => blocks.slice(c.from, c.to).some(b => b.page >= n.page)) || chapters[chapters.length - 1];
    ch.html += `\n<aside class="note" epub:type="footnote" role="doc-footnote" id="${n.id}"><p><span class="note-label">${peEsc(n.mark)}</span>${peRunsHtml(n.runs, { marker: () => '', ref: r => `<sup>${peEsc(r.ref)}</sup>` })}</p></aside>`;
  }
  return chapters;
}

/** A table cell's items → runs. */
function peCellRuns(items) {
  const runs = [];
  items.forEach((it, k) => {
    const pv = items[k - 1];
    if (pv && pv.w && it.x - (pv.x + pv.w) > it.size * 0.15 && !/\s$/.test(pv.s) && !/^\s/.test(it.s)) runs.push({ s: ' ' });
    runs.push({ s: it.s, i: it.i, b: it.b, sc: it.sc, sup: it.sup, sub: it.sub });
  });
  return runs;
}

const PE_CSS = `
p.noindent { text-indent: 0; }
p.center { text-align: center; text-indent: 0; margin: .4em 0; }
code { font-family: Menlo, Consolas, monospace; font-size: .9em; }
.table-wrap { overflow-x: auto; }
`;

/** Pictures: each figure cut out of the page, drawn at twice its size. */
async function peImages(doc, st, progress) {
  const list = [];
  const figs = st.blocks.filter(b => b.kind === 'fig');
  const byPage = new Map(); figs.forEach(b => { if (!byPage.has(b.pdfPage)) byPage.set(b.pdfPage, []); byPage.get(b.pdfPage).push(b); });
  let done = 0;
  for (const [n, bs] of byPage) {
    progress(`Cutting out the pictures: ${++done} of ${byPage.size} pages`);
    const page = await doc.pdf.getPage(n);
    const scale = bs.some(b => b.fig.kind === 'page') ? 1600 / page.getViewport({ scale: 1 }).width : 2;
    const vp = page.getViewport({ scale });
    const cv = document.createElement('canvas'); cv.width = Math.round(vp.width); cv.height = Math.round(vp.height);
    const g = cv.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, cv.width, cv.height);
    await page.render({ canvasContext: g, viewport: vp }).promise;
    for (const b of bs) {
      const f = b.fig, pad = f.kind === 'page' ? 0 : 2;
      const x = Math.max(0, Math.floor((f.x0 - pad) * scale)), y = Math.max(0, Math.floor((f.y0 - pad) * scale));
      const w = Math.min(cv.width - x, Math.ceil((f.x1 - f.x0 + 2 * pad) * scale)), hgt = Math.min(cv.height - y, Math.ceil((f.y1 - f.y0 + 2 * pad) * scale));
      const c2 = document.createElement('canvas'); c2.width = w; c2.height = hgt;
      c2.getContext('2d').drawImage(cv, x, y, w, hgt, 0, 0, w, hgt);
      const jpg = f.kind === 'image' || f.kind === 'page';
      const blob = await new Promise(r => c2.toBlob(r, jpg ? 'image/jpeg' : 'image/png', 0.88));
      list.push({ name: `${b.imageName}.${jpg ? 'jpg' : 'png'}`, blob, type: jpg ? 'image/jpeg' : 'image/png' });
    }
    page.cleanup();
  }
  return list;
}

/** The book's language, from the PDF or its words. */
function peLanguage(doc) {
  const m = doc.meta && doc.meta.metadata; let l = '';
  try { l = (m && m.get && (m.get('dc:language') || '')) || ''; } catch (_) {}
  if (Array.isArray(l)) l = l[0] || '';
  if (/^[a-z]{2,3}(-|$)/i.test(l)) return l;
  const words = doc.pages.slice(0, 40).flatMap(p => p.words || []);
  const count = set => words.filter(w => set.has(w)).length;
  const no = count(new Set(['og', 'ikke', 'det', 'som', 'er', 'på', 'av', 'med', 'til', 'en', 'å', 'har', 'for', 'eit', 'ein', 'ikkje'])),
    en = count(new Set(['the', 'and', 'of', 'to', 'is', 'that', 'in', 'it', 'with', 'as', 'was', 'for']));
  return no > en ? 'nb' : 'en';
}

/** The whole job: read the PDF, find its structure. → { doc, st, chapters } (write with peWrite) */
async function pePdfToEpub(pdfData, opts, progress = () => {}) {
  const doc = await peReadPdf(pdfData, opts, progress);
  progress('Finding paragraphs, headings and notes…');
  const st = peBlocks(doc);
  const chapters = peChapters(doc, st, opts);
  return { doc, st, chapters };
}

/** Writes the EPUB. meta: { title, authors, lang?, publisher?, date? } → { blob, pages: [{ label, pdfPage, href }] } */
async function peWrite(result, meta, opts, progress = () => {}) {
  const { doc, st, chapters } = result;
  const list = await peImages(doc, st, progress);
  progress('Writing the EPUB…');
  const lang = meta.lang || peLanguage(doc);
  const chs = chapters.map((c, i) => {
    const root = document.createElement('div');
    root.innerHTML = c.html;
    const ids = new Set([...root.querySelectorAll('[id]')].map(e => e.id));
    const front = i === 0 && chapters.length > 1;
    const info = { chapter: c.title, canonical: null, chapNum: null };
    const kind = front ? 'front' : wcKind(info);
    return { info, root, ids, pages: c.pageList.map(([label, id]) => [label, id]), pdfPages: c.pageList, title: c.title || (front ? (meta.title || 'Beginning') : `Part ${i + 1}`), toc: c.toc, kind, n: i + 1 };
  });
  // the PDF's first page as the cover
  let cover = null;
  if (opts.cover !== false) {
    try {
      const page = await doc.pdf.getPage(1), vp0 = page.getViewport({ scale: 1 }), vp = page.getViewport({ scale: 1400 / vp0.width });
      const cv = document.createElement('canvas'); cv.width = Math.round(vp.width); cv.height = Math.round(vp.height);
      const g = cv.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, cv.width, cv.height);
      await page.render({ canvasContext: g, viewport: vp }).promise;
      const blob = await new Promise(r => cv.toBlob(r, 'image/jpeg', 0.88));
      cover = { blob, ext: 'jpg', type: 'image/jpeg' };
    } catch (e) { console.warn('cover', e); }
  }
  const blob = await wcEpub(chs, { title: meta.title, authors: meta.authors || [], lang, publisher: meta.publisher || '', date: meta.date || '', isbn: '', doi: '' },
    { list }, { cover, showPages: opts.showPages, noTitlePage: true, extraCss: PE_CSS });
  const pages = chs.flatMap(c => c.pdfPages.map(([label, id, n]) => ({ label, pdfPage: n, href: c.file + '#' + id }))).map(p => Object.assign(p, { href: 'OEBPS/' + p.href }));
  return { blob, pages, lang };
}

/** The book's title and authors, from the PDF's own details or its file name. */
function peMeta(doc, fallbackTitle, fallbackAuthor) {
  const info = (doc.meta && doc.meta.info) || {};
  const ok = s => s && typeof s === 'string' && s.trim() && !/^(untitled|microsoft word|document\d*|.*\.(docx?|indd|tex|dvi))$/i.test(s.trim());
  const title = ok(info.Title) ? info.Title.trim() : fallbackTitle;
  const authors = ok(info.Author) ? info.Author.split(/\s*(?:;|&| and | og )\s*/).filter(Boolean) : (fallbackAuthor ? [fallbackAuthor] : []);
  return { title, authors };
}

// ------------------------------------------------------------------ the dialog

/** Saves the EPUB in a book beside its PDF: as another edition, with the page map, and as the main file if asked. */
async function peSaveToBook(docId, file, made, pdf, opts, status) {
  status('Adding the EPUB to the book…');
  const r = await fetch(`/api/doc/${docId}/files?op=upload&name=${encodeURIComponent(file.name)}`, { method: 'POST', credentials: 'same-origin', headers: { 'X-Marginalia': '1', 'Content-Type': 'application/octet-stream' }, body: file });
  let data = {}; try { data = await r.json(); } catch (_) {}
  if (r.status === 401) { showLogin(); throw new Error('Please sign in.'); }
  if (!r.ok) throw new Error(data.error || 'The tablet said ' + r.status);
  const added = (data.files || []).find(f => f.name === data.added) || { name: data.added, rel: data.added };
  // the page map: printed page ↔ PDF page ↔ place in the EPUB (kept unless the book already has one for another PDF)
  let kept = false;
  try {
    let old = null;
    try { const g = await fetch(`/api/doc/${docId}/pagemap`, { credentials: 'same-origin' }); if (g.ok) old = await g.json(); } catch (_) {}
    if (!old || !old.pdf || !old.pdf.rel || old.pdf.rel === pdf.rel || old.kind === 'converted') {
      const map = { version: 1, kind: 'converted', made: new Date().toISOString(), pdf: { rel: pdf.rel, name: pdf.name }, epub: { rel: added.rel, name: added.name }, source: made.source,
        pages: made.pages.map(p => ({ label: p.label, pdfPage: p.pdfPage, href: p.href, hand: false })), ocr: [] };
      const w = await fetch(`/api/doc/${docId}/pagemap`, { method: 'PUT', credentials: 'same-origin', headers: { 'X-Marginalia': '1', 'Content-Type': 'application/json' }, body: JSON.stringify(map) });
      kept = w.ok;
    }
  } catch (e) { console.warn('page map', e); }
  if (opts.makeMain) { status('Making it the main file…'); await api(`doc/${docId}/files`, { method: 'POST', json: { op: 'main', rel: added.rel } }); }
  return { added, mapKept: kept };
}

function pdfToEpubDialog() {
  const opts = {
    showPages: localGet('ml.pg.show', '0') === '1', label: localGet('ml.wc.label', 'p. '),
    toLibrary: localGet('ml.wc.lib', '1') === '1', download: localGet('ml.wc.dl', '0') === '1',
    makeMain: false, pdfPage: '', printedPage: '',
  };
  let pdfFile = null, result = null, stop = { stop: false };
  const bytesOf = async f => {
    if (!f.lib) return f.arrayBuffer();
    const r = await fetch(`/api/doc/${f.docId}/files?rel=${encodeURIComponent(f.rel)}`, { credentials: 'same-origin' });
    if (!r.ok) throw new Error(`Could not fetch “${f.name}” from the tablet (${r.status}).`);
    return r.arrayBuffer();
  };
  modal((box, close) => {
    box.style.width = '760px';
    const status = h('div', { class: 'muted wc-status' });
    const out = h('div', { class: 'pg-result' });
    const go = h('button', { class: 'btn fill', disabled: true }, 'Convert');
    const save = h('button', { class: 'btn fill', hidden: true }, 'Save the EPUB');
    const slots = h('div', { class: 'pg-slots' });
    const optsBox = h('div');
    const pick = h('input', { type: 'file', accept: '.pdf,application/pdf', hidden: true });
    pick.addEventListener('change', () => { if (pick.files[0]) { pdfFile = pick.files[0]; result = null; draw(); } pick.value = ''; });
    const addFiles = fs => { const f = fs.find(x => /\.pdf$/i.test(x.name)); if (!f) { toast('Choose a PDF.'); return; } pdfFile = f; result = null; draw(); };
    // ---- from the library: a book's PDF
    const libQ = h('input', { placeholder: 'Find a book in the library…', type: 'search' });
    const libHits = h('div', { class: 'pg-hits' });
    const pickItem = async d => {
      clear(libHits); libQ.value = d.title;
      try {
        const fl = await api(`doc/${d.id}/files`);
        const pf = (fl.files || []).filter(x => !x.dir && x.readable && x.kind === 'PDF').sort((a, b) => b.main - a.main)[0];
        if (pf) pdfFile = { lib: true, docId: d.id, rel: pf.rel, name: pf.name, title: d.title, author: d.author || '' };
        else toast(`“${d.title}” has no PDF: choose one below.`, 4000);
      } catch (e) { toast(e.message || String(e)); }
      result = null; draw();
    };
    libQ.addEventListener('input', () => {
      const q = libQ.value.trim().toLowerCase();
      clear(libHits);
      if (q.length < 2) return;
      const docs = ((typeof state !== 'undefined' && state.docs) || []).filter(d => !/^(FOLDER|ZOTERO)$/i.test(d.fileType || '') && (d.title || '').toLowerCase().includes(q)).slice(0, 8);
      libHits.append(...(docs.length ? docs.map(d => h('div', { class: 'pg-hit', onclick: () => pickItem(d) }, h('b', null, d.title), h('span', { class: 'muted' }, [d.author, d.fileType].filter(Boolean).join(' · '))))
        : [h('div', { class: 'pg-hit muted' }, 'No book by that name.')]));
    });
    const libBox = h('div', { class: 'pg-lib' }, h('span', { class: 'label' }, 'From the library'), h('div', { class: 'pg-libq' }, libQ, libHits));
    const chip = (label, on, fn, tip) => h('button', { class: 'chip' + (on() ? ' on' : ''), title: tip || null, onclick: () => { fn(); draw(); } }, label);
    const num = (val, set, ph) => { const i = h('input', { value: val, placeholder: ph, style: { width: '56px' }, inputmode: 'numeric' }); i.addEventListener('input', () => { set(i.value.trim()); result = null; drawResult(); }); return i; };
    const draw = () => {
      clear(slots).append(h('div', { class: 'pg-slot' + (pdfFile ? ' on' : ''), onclick: () => pick.click() }, h('b', null, 'PDF with a text layer'),
        h('span', null, pdfFile ? (pdfFile.lib ? `${pdfFile.name} · in “${pdfFile.title}”` : pdfFile.name) : 'Choose, or drop here')));
      clear(optsBox).append(
        h('div', { class: 'wc-row' }, h('span', { class: 'label' }, 'Printed pages'),
          h('span', { class: 'muted', style: { fontSize: '12px' } }, 'Found in the PDF. If they come out wrong: PDF page'), num(opts.pdfPage, v => { opts.pdfPage = v; }, '12'),
          h('span', { class: 'muted', style: { fontSize: '12px' } }, 'is printed page'), num(opts.printedPage, v => { opts.printedPage = v; }, '1')),
        h('div', { class: 'wc-row' }, h('span', { class: 'label' }, 'In the text'),
          chip('Show page numbers', () => opts.showPages, () => { opts.showPages = !opts.showPages; localSet('ml.pg.show', opts.showPages ? '1' : '0'); }, 'Off: the pages are marked invisibly; the reader still knows them (go to page, notes, citations, the printed-book look)'),
          opts.showPages ? (() => { const i = h('input', { value: opts.label, style: { width: '60px' } }); i.addEventListener('input', () => { opts.label = i.value; localSet('ml.wc.label', i.value); }); return i; })() : null),
        pdfFile && pdfFile.lib
          ? h('div', { class: 'wc-row' }, h('span', { class: 'label' }, 'Then'),
            h('span', { class: 'muted', style: { fontSize: '12px' } }, 'Added to the book beside the PDF.'),
            chip('Make it the main file', () => opts.makeMain, () => { opts.makeMain = !opts.makeMain; }, 'The book opens in the EPUB. Leave it off until you have looked at it; you can make it the main file later in the book\'s files.'),
            h('span', { class: 'spacer' }),
            chip('Download', () => opts.download, () => { opts.download = !opts.download; localSet('ml.wc.dl', opts.download ? '1' : '0'); }))
          : h('div', { class: 'wc-row' }, h('span', { class: 'label' }, 'Then'),
            chip('Add to the library', () => opts.toLibrary, () => { opts.toLibrary = !opts.toLibrary; localSet('ml.wc.lib', opts.toLibrary ? '1' : '0'); }, 'A new book with the PDF and the EPUB as its two editions'),
            opts.toLibrary ? chip('Make the EPUB the main file', () => opts.makeMain, () => { opts.makeMain = !opts.makeMain; }) : null,
            h('span', { class: 'spacer' }),
            chip('Download', () => opts.download, () => { opts.download = !opts.download; localSet('ml.wc.dl', opts.download ? '1' : '0'); })));
      go.disabled = !pdfFile;
      drawResult();
    };
    const drawResult = () => {
      clear(out);
      save.hidden = !result;
      go.textContent = result ? 'Convert again' : 'Convert';
      if (!result) return;
      const { doc, st, chapters } = result;
      const count = k => st.blocks.filter(b => b.kind === k).length;
      const n = (k, w) => `${k} ${w}${k === 1 ? '' : 's'}`;
      const pages = chapters.reduce((n, c) => n + c.pageList.length, 0);
      const scans = doc.pages.filter(p => p.scan).length, glyphless = doc.pages.filter(p => p.glyphless).length;
      out.append(h('div', { class: 'pg-sum' },
        h('b', null, `${chapters.length} ${chapters.length === 1 ? 'part' : 'parts'}, ${pages} printed pages`), h('span', null, ` · numbers ${doc.source}`),
        h('div', null, [n(count('h'), 'heading'), n(count('p') + count('quote') + count('li') + count('center'), 'paragraph'), count('table') ? n(count('table'), 'table') : '', count('fig') ? n(count('fig'), 'picture') : '', st.notes.length ? n(st.notes.length, 'note') : ''].filter(Boolean).join(' · ')),
        scans ? h('div', { class: 'muted' }, `${scans} scanned ${scans === 1 ? 'page comes' : 'pages come'} in as ${scans === 1 ? 'a picture' : 'pictures'} of the page.`) : null,
        glyphless > doc.pages.length / 2 ? h('div', { class: 'pg-warn' }, 'This looks like a scanned book with a text layer from text recognition: the text may have its mistakes.') : null),
        h('div', { class: 'pe-parts' }, chapters.map(c => h('div', { class: 'pe-part' }, h('b', null, c.title || '(untitled)'),
          h('span', { class: 'muted' }, c.pageList.length > 1 ? `pp. ${c.pageList[0][0]}–${c.pageList[c.pageList.length - 1][0]}` : c.pageList.length ? `p. ${c.pageList[0][0]}` : '')))));
    };
    go.addEventListener('click', async () => {
      go.disabled = true; result = null; drawResult();
      try {
        status.textContent = pdfFile.lib ? 'Fetching the PDF…' : 'Reading the PDF…';
        const data = await bytesOf(pdfFile);
        stop = { stop: false };
        result = await pePdfToEpub(data, Object.assign({ stop }, opts), m => { status.textContent = m; });
        status.textContent = '';
      } catch (e) { console.error(e); status.textContent = e.message || String(e); result = null; }
      go.disabled = false; drawResult();
    });
    save.addEventListener('click', async () => {
      save.disabled = true;
      const say = m => { status.textContent = m; };
      try {
        const fallback = pdfFile.lib ? pdfFile.title : pdfFile.name.replace(/\.pdf$/i, '');
        const meta = peMeta(result.doc, fallback, pdfFile.lib ? pdfFile.author : '');
        if (pdfFile.lib && pdfFile.title) meta.title = pdfFile.title;   // the library's own title for its book
        const made = await peWrite(result, meta, opts, say);
        made.source = result.doc.source;
        const name = (pdfFile.lib ? pdfFile.name : pdfFile.name).replace(/\.pdf$/i, '') + '.epub';
        const file = new File([made.blob], name, { type: 'application/epub+zip' });
        if (opts.download) { const a = h('a', { href: URL.createObjectURL(file), download: file.name }); document.body.append(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(a.href), 60000); }
        let msg = `Made “${file.name}” (${made.pages.length} printed pages)`;
        if (pdfFile.lib) {
          const r = await peSaveToBook(pdfFile.docId, file, made, pdfFile, opts, say);
          msg = `Added “${r.added.name}” to “${pdfFile.title}” as another edition` + (opts.makeMain ? ', now its main file' : '') + (r.mapKept ? '' : ' (the book\'s page map was made from another PDF and is kept)');
        } else if (opts.toLibrary) {
          say('Adding the PDF to the library…');
          const r = await fetch(`/api/upload?name=${encodeURIComponent(pdfFile.name)}&category=BOOK`, { method: 'POST', credentials: 'same-origin', headers: { 'X-Marginalia': '1', 'Content-Type': 'application/octet-stream' }, body: pdfFile });
          if (r.status === 401) { showLogin(); throw new Error('Please sign in.'); }
          let d = {}; try { d = await r.json(); } catch (_) {}
          if (!r.ok) throw new Error(d.error || 'The tablet said ' + r.status);
          const fl = await api(`doc/${d.id}/files`);
          const pf = (fl.files || []).find(f => f.main) || (fl.files || []).find(f => f.kind === 'PDF') || { rel: pdfFile.name, name: pdfFile.name };
          await peSaveToBook(d.id, file, made, pf, opts, say);
          msg = `Added “${meta.title}” to the library with its PDF and EPUB`;
        }
        if (typeof refreshAfterUpload === 'function' && (pdfFile.lib || opts.toLibrary)) refreshAfterUpload();
        toast(msg, 6000);
        close();
      } catch (e) { console.error(e); status.textContent = 'Could not save the EPUB: ' + (e.message || e); save.disabled = false; }
    });
    box.append(h('h2', null, 'Convert books'), convertTabs('pdf', close),
      h('p', { class: 'muted', style: { fontSize: '13px' } }, 'A PDF becomes an EPUB that keeps its headings, italics, notes, tables and pictures, with a page marker at the first word of every printed page. It opens quickly on the tablet, and the reader can show the printed pages. It is saved beside the PDF as another edition. For PDFs with a text layer; scanned pages come in as pictures for now.'),
      pick, libBox, slots, optsBox, status, out,
      h('div', { class: 'foot' }, h('button', { class: 'btn', onclick: close }, 'Cancel'), go, save));
    draw();
    wcDropTarget = addFiles;
  }, () => { wcDropTarget = null; stop.stop = true; if (result && result.doc && result.doc.pdf) result.doc.pdf.destroy().catch(() => {}); });
}
