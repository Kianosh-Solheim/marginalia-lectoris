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
// a small raised note number as text recognition reads it, before the note's first word: "1", "¹", "[T]", "'", '"'
const PE_OCR_MARK = /^([0-9¹²³⁴⁵⁶⁷⁸⁹⁰]{1,3}|\[[^\]\s]{1,2}\]|[’'`‘"“”*°])\s?(?=\p{Lu})/u;
// …and stuck to the end of the word before it in the text: "mauris.1", "mauris[T]"
const PE_OCR_REF = /^(.*[\p{L}.,;:!?)])([0-9¹²³⁴⁵⁶⁷⁸⁹⁰]{1,3}|\[[^\]\s]{1,2}\])$/u;
// …or, after the word's last stop or comma, read as symbols: "volitions.®", "possibilities.>", "it.?°"
const PE_OCR_REF_SYM = /^(.*\p{L}[.,;:!?)])([>®©°*†‡§¶^•™?]{1,3})$/u;
const peSupDigits = s => s.replace(/[¹²³⁴⁵⁶⁷⁸⁹⁰]/g, c => '1234567890'['¹²³⁴⁵⁶⁷⁸⁹⁰'.indexOf(c)]);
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
      // (a scanned page's words stay in the lines text recognition found)
      const ln = lines.slice(-3).find(l => it.tl != null && l.tl != null ? l.tl === it.tl : Math.abs(l.y - it.y) < 0.55 * Math.max(l.size, it.size));
      if (ln) { ln.items.push(it); ln.x0 = Math.min(ln.x0, it.x); ln.x1 = Math.max(ln.x1, it.x + it.w); ln.size = Math.max(ln.size, it.size); }
      else lines.push({ y: it.y, size: it.size, x0: it.x, x1: it.x + it.w, items: [it], col, tl: it.tl });
    }
    // a drop cap (a big first letter over two or three lines) goes in front of the first line beside it
    for (const ln of lines.slice()) {
      const big = ln.items.find(it => it.bigInitial || (it.s.trim().length <= 2 && /\p{L}/u.test(it.s) && ln.items.length && it.size >= 1.8 * Math.min(...ln.items.map(x => x.size))));
      const alone = ln.items.length === 1 && (ln.items[0].bigInitial || (ln.items[0].s.trim().length <= 2 && /\p{L}/u.test(ln.items[0].s))) ? ln.items[0] : null;
      const cap = alone || (big && ln.items.length > 1 ? big : null);
      if (!cap) continue;
      const beside = lines.filter(l => l !== ln && l.y < cap.y + 2 && l.y > cap.y - cap.size * 1.1 && l.x0 > cap.x + cap.w - 2 && l.x0 - (cap.x + cap.w) < cap.size).sort((a, b) => a.y - b.y)[0];
      if (!beside) continue;
      const small = Math.min(...beside.items.map(x => x.size));
      if (cap.size < small * 1.8) continue;
      ln.items.splice(ln.items.indexOf(cap), 1);
      if (ln.items.length) { ln.x0 = Math.min(...ln.items.map(it => it.x)); ln.x1 = Math.max(...ln.items.map(it => it.x + it.w)); }   // (its edge without the letter)
      // the rest of a big letter read in pieces on the lines below ("\", "A", "/"): part of it, not of those lines
      const capTop = cap.oy0 != null ? cap.oy0 : cap.y - cap.size;
      let capBottom = cap.oy1 != null ? cap.oy1 : cap.y;
      const capL = cap.x - 2, capR = cap.x + cap.w + 3;
      for (const l of lines) {
        if (l === ln || l.y < capTop || l.y > capBottom + l.size * 3.2) continue;
        const pieces = l.items.filter(it => it !== cap && it.x >= capL && it.x + it.w <= capR && it.s.trim().length <= 3 && !/\p{L}{3}/u.test(it.s));
        if (!pieces.length || pieces.length === l.items.length) continue;
        if (l.items.some(it => !pieces.includes(it) && it.x < capR - 5)) continue;   // a line that runs under the letter: its short words are words
        pieces.forEach(it => { l.items.splice(l.items.indexOf(it), 1); capBottom = Math.max(capBottom, it.oy1 != null ? it.oy1 : it.y); });
        l.x0 = Math.min(...l.items.map(it => it.x));
      }
      if (cap.oy1 != null) cap.oy1 = capBottom;
      if (cap.ocr) cap.ocr = Object.assign({}, cap.ocr, { bottom: Math.max(cap.ocr.bottom, capBottom) });
      // the lines set in beside it (two or three): body text, one paragraph with the lines after them
      lines.forEach(l => { if (l.items.length && l.y > capTop && l.y <= capBottom + l.size * 0.5 && l.x0 > capR - 5) l.besideCap = true; });   // (the line the letter was read in, too)
      beside.items.unshift(Object.assign({}, cap, { x: beside.x0 - 0.01, w: 0, y: beside.y, size: beside.size, dropcap: true, ox: cap.x, ow: cap.w, oy: cap.y }));
      if (!ln.items.length) lines.splice(lines.indexOf(ln), 1);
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

/** How much of a page's text is drawn so that it is not seen (render mode 3, or 7 with nothing to clip). */
function peInvisibleShare(ops) {
  const O = pdfjsLib.OPS;
  const shows = new Set([O.showText, O.showSpacedText, O.nextLineShowText, O.nextLineSetSpacingShowText].filter(x => x != null));
  let mode = 0, hidden = 0, all = 0; const stack = [];
  for (let k = 0; k < ops.fnArray.length; k++) {
    const fn = ops.fnArray[k];
    if (fn === O.save) stack.push(mode);
    else if (fn === O.restore) { if (stack.length) mode = stack.pop(); }
    else if (fn === O.beginText) {}
    else if (fn === O.setTextRenderingMode) mode = ops.argsArray[k][0];
    else if (shows.has(fn)) { all++; if (mode === 3 || mode === 7) hidden++; }
  }
  return all ? hidden / all : 0;
}

/** The pictures on a scanned page: ink, in a block of some size, that no recognised word covers. → boxes in PDF units */
async function peScanFigures(page, W, H, items) {
  const s = 50 / 72, vp = page.getViewport({ scale: s });
  const cw = Math.ceil(vp.width), ch = Math.ceil(vp.height);
  const cv = document.createElement('canvas'); cv.width = cw; cv.height = ch;
  const g = cv.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, cw, ch);
  await page.render({ canvasContext: g, viewport: vp }).promise;
  const px = g.getImageData(0, 0, cw, ch).data; cv.width = cv.height = 0;
  const covered = new Uint8Array(cw * ch);
  for (const it of items) {   // each word read with confidence, and a little around it (what is read in a photograph is not)
    if (it.conf != null && it.conf < 70) continue;
    if (!/\p{L}{2}/u.test(it.s)) continue;
    const pad = it.size * 0.5;
    const x0 = Math.max(0, Math.floor((it.x - pad) * s)), x1 = Math.min(cw, Math.ceil((it.x + it.w + pad) * s));
    const y0 = Math.max(0, Math.floor(((it.oy0 != null ? it.oy0 : it.y - it.size) - pad) * s)), y1 = Math.min(ch, Math.ceil(((it.oy1 != null ? it.oy1 : it.y + it.size * 0.3) + pad) * s));
    for (let y = y0; y < y1; y++) covered.fill(1, y * cw + x0, y * cw + x1);
  }
  // cells of 6 px with enough uncovered ink (a light photograph counts, as well as black)
  const C = 6, gw = Math.ceil(cw / C), gh = Math.ceil(ch / C), busy = new Uint8Array(gw * gh);
  for (let gy = 0; gy < gh; gy++) for (let gx = 0; gx < gw; gx++) {
    let ink = 0, all = 0;
    for (let y = gy * C; y < Math.min(ch, gy * C + C); y++) for (let x = gx * C; x < Math.min(cw, gx * C + C); x++) {
      all++; const k = y * cw + x; if (covered[k]) continue;
      const q = k * 4; if ((px[q] * 299 + px[q + 1] * 587 + px[q + 2] * 114) / 1000 < 238) ink++;   // a light grey ground counts too
    }
    if (ink > all * 0.12) busy[gy * gw + gx] = 1;
  }
  // blocks of busy cells (neighbours joined, a cell's gap bridged)
  const comp = new Int32Array(gw * gh), out = [];
  let id = 0;
  for (let k = 0; k < busy.length; k++) {
    if (!busy[k] || comp[k]) continue;
    const st = [k]; comp[k] = ++id; let x0 = 1e9, y0 = 1e9, x1 = -1, y1 = -1;
    while (st.length) {
      const c = st.pop(), cx = c % gw, cy = (c - cx) / gw;
      x0 = Math.min(x0, cx); x1 = Math.max(x1, cx); y0 = Math.min(y0, cy); y1 = Math.max(y1, cy);
      for (let dy = -2; dy <= 2; dy++) for (let dx = -2; dx <= 2; dx++) {
        const nx = cx + dx, ny = cy + dy; if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue;
        const nk = ny * gw + nx; if (busy[nk] && !comp[nk]) { comp[nk] = id; st.push(nk); }
      }
    }
    // the block in bands, parted at its empty rows: a rule, an ornament and the line of text between them are three things
    let b0 = null;
    for (let gy = y0; gy <= y1 + 1; gy++) {
      let has = false; if (gy <= y1) for (let gx = x0; gx <= x1; gx++) if (comp[gy * gw + gx] === id) { has = true; break; }
      if (has && b0 == null) b0 = gy;
      if (!has && b0 != null) { band(b0, gy - 1); b0 = null; }
    }
    function band(by0, by1) {
      let bx0 = 1e9, bx1 = -1, n = 0;
      for (let gy = by0; gy <= by1; gy++) for (let gx = x0; gx <= x1; gx++) if (comp[gy * gw + gx] === id) { n++; bx0 = Math.min(bx0, gx); bx1 = Math.max(bx1, gx); }
      const bw = (bx1 - bx0 + 1) * C / s, bh = (by1 - by0 + 1) * C / s;
      const box = { x0: bx0 * C / s, y0: by0 * C / s, x1: Math.min(W, (bx1 + 1) * C / s), y1: Math.min(H, (by1 + 1) * C / s) };
      if (bw > 60 && bh > 40 && n > (bx1 - bx0 + 1) * (by1 - by0 + 1) * 0.25) { out.push(Object.assign(box, { kind: 'image' })); return; }
      // a rule or an ornament across the page: wide, low, with a row of ink across most of it (a line of text has none).
      // The band is parted again at its blank rows of pixels (a line of text just over a rule shares the cells with it)
      if (bw < 90 || bh > 40) { if (window.peDebugFigs) window.peDebugFigs.push(['skip', box, bw, bh]); return; }
      const X0 = bx0 * C, X1 = Math.min(cw, (bx1 + 1) * C), Y0 = Math.max(0, by0 * C - 2), Y1 = Math.min(ch, (by1 + 1) * C + 2);
      const rows = [];
      for (let y = Y0; y < Y1; y++) {
        let dark = 0, ink = 0;
        for (let x = X0; x < X1; x++) { const k = y * cw + x; if (covered[k]) continue; const q = k * 4, l = (px[q] * 299 + px[q + 1] * 587 + px[q + 2] * 114) / 1000; if (l < 225) ink++; if (l < 215) dark++; }
        rows.push({ y, ink, cov: dark / (X1 - X0) });
      }
      let r0 = null;
      for (let k = 0; k <= rows.length; k++) {
        const on = k < rows.length && rows[k].ink > 0;
        if (on && r0 == null) r0 = k;
        if (!on && r0 != null) {
          const part = rows.slice(r0, k), cov = Math.max(...part.map(r => r.cov));
          if (window.peDebugFigs) window.peDebugFigs.push(['part', part[0].y / s, (part[part.length - 1].y + 1) / s, +cov.toFixed(2)]);
          if (cov > 0.55) {
            const y0r = Math.max(0, (part[0].y - 1) / s), y1r = Math.min(H, (part[part.length - 1].y + 2) / s), last = out[out.length - 1];
            if (last && last.kind === 'rule' && last.x0 === box.x0 && y0r - last.y1 < 4) last.y1 = y1r;   // a double rule: one
            else out.push(Object.assign({}, box, { y0: y0r, y1: y1r, kind: 'rule' }));
          }
          r0 = null;
        }
      }
    }
  }
  // a picture drawn in lines (black on white, with few greys) is redrawn as lines: sharp at any size, and small
  const imgs = out.filter(f => f.kind === 'image');
  if (imgs.length) {
    const s2 = 150 / 72, vp2 = page.getViewport({ scale: s2 });
    const c2 = document.createElement('canvas'); c2.width = Math.ceil(vp2.width); c2.height = Math.ceil(vp2.height);
    const g2 = c2.getContext('2d'); g2.fillStyle = '#fff'; g2.fillRect(0, 0, c2.width, c2.height);
    await page.render({ canvasContext: g2, viewport: vp2 }).promise;
    for (const f of imgs) {
      const X0 = Math.floor(f.x0 * s2), Y0 = Math.floor(f.y0 * s2), w = Math.min(c2.width - X0, Math.ceil((f.x1 - f.x0) * s2)), h = Math.min(c2.height - Y0, Math.ceil((f.y1 - f.y0) * s2));
      if (w < 2 || h < 2) continue;
      const d = g2.getImageData(X0, Y0, w, h).data;
      let ink = 0, mid = 0, dark = 0;
      for (let q = 0; q < d.length; q += 4) { const l = (d[q] * 299 + d[q + 1] * 587 + d[q + 2] * 114) / 1000; if (l < 235) { ink++; if (l < 110) dark++; else mid++; } }
      // (a light ground over most of it, too, is a photograph or a tint)
      if (ink && mid < ink * 0.3 && ink < w * h * 0.6) f.kind = 'art';
    }
    c2.width = c2.height = 0;
  }
  return out;
}

/** How far a word in a scan leans: the shear (0, 0.06 … 0.36) that stands its strokes most upright, measured by how
   sharply its ink gathers into columns once sheared back. → { t, gain } (gain: how much better than upright), or null */
function peSlant(px, W, x0, y0, x1, y1) {
  x0 = Math.max(0, Math.floor(x0)); y0 = Math.max(0, Math.floor(y0)); x1 = Math.min(W, Math.ceil(x1)); y1 = Math.ceil(y1);
  const w = x1 - x0, h = y1 - y0;
  if (w < 10 || h < 10 || w > 4000) return null;
  const xs = [], ys = [];
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    const q = ((y0 + y) * W + x0 + x) * 4;
    if (px[q] * 0.3 + px[q + 1] * 0.59 + px[q + 2] * 0.11 < 140) { xs.push(x); ys.push(h - 1 - y); }
  }
  if (xs.length < 30) return null;
  const score = t => {
    const cols = new Float32Array(w + h + 2);
    for (let k = 0; k < xs.length; k++) cols[Math.round(xs[k] - t * ys[k] + t * h)]++;
    let s = 0; for (const c of cols) s += c * c; return s;
  };
  const s0 = score(0); let bt = 0, bs = s0;
  for (const t of [0.06, 0.12, 0.18, 0.24, 0.3, 0.36]) { const v = score(t); if (v > bs) { bs = v; bt = t; } }
  // (a leftward lean is a scan's skew or a stray mark, never italic)
  return { t: bt, gain: bs / s0 };
}

/** Italic words in a scan: those that lean clearly more than the page's upright text. Short words (too few strokes
   to measure) go with the words beside them in their line. */
function peItalics(items) {
  const m = items.filter(it => it.slant && it.s.length >= 4);
  if (m.length < 8) return;
  const base = peMedian(m.map(it => it.slant.t));
  const lean = it => it.slant && it.slant.t - base >= 0.12 && it.slant.gain > 1.08;
  const own = items.map(it => it.s.replace(/[^\p{L}]/gu, '').length >= 3 ? (lean(it) ? 1 : 0) : null);
  items.forEach((it, k) => {
    if (it.bigInitial) return;
    if (own[k] != null) { it.i = own[k] === 1; return; }
    // a short word: italic when the words either side of it in its line are (or the one it stands next to, at a line's end)
    const sameLine = j => items[j] && items[j].tl != null && items[j].tl === it.tl && own[j] != null;
    const prev = sameLine(k - 1) ? own[k - 1] : null, next = sameLine(k + 1) ? own[k + 1] : null;
    it.i = (prev === 1 || prev == null) && (next === 1 || next == null) && (prev === 1 || next === 1) && (!it.slant || lean(it) || it.slant.t - base >= 0.09);
  });
}

/** A scanned page read with text recognition: its words as text items (top-left origin, PDF units), each
   with the box of its line (oy0, oy1) for cutting the word out of the page. */
async function peOcrItems(page, langs) {
  const w = await ensureOcr(langs);
  const scale = 200 / 72;
  const vp = page.getViewport({ scale });
  const cv = document.createElement('canvas'); cv.width = Math.ceil(vp.width); cv.height = Math.ceil(vp.height);
  const g = cv.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, cv.width, cv.height);
  await page.render({ canvasContext: g, viewport: vp }).promise;
  const { data } = await w.recognize(cv, {}, { blocks: true, text: false });
  const PW = cv.width, px = g.getImageData(0, 0, cv.width, cv.height).data;
  cv.width = cv.height = 0;
  const items = [];
  let lineNo = 0;
  for (const b of data.blocks || []) for (const par of b.paragraphs || []) for (const ln of par.lines || []) {
    lineNo++;
    const t = (ln.text || '').replace(/\s+/g, ' ').trim();
    if (!t || (ln.confidence != null && ln.confidence < 30 && t.length < 4)) continue;   // specks read as letters
    if (ln.confidence != null && ln.confidence < 45) continue;   // rules, ornaments and stains read as letters
    const words0 = (ln.words || []).filter(x => x.text && x.text.trim());
    if (!words0.length) continue;
    // a drop cap (a big first letter, often read in pieces: "W" as "\ A /"): its pieces make one item of its own,
    // measured by itself, so that it neither stretches the line nor joins two lines into one
    const h0 = peMedian(words0.map(x => x.bbox.y1 - x.bbox.y0));
    const tallW = x => x.bbox.y1 - x.bbox.y0 > h0 * 2.2 && x.text.trim().length <= 3;
    const tall = words0.filter(tallW), words = words0.filter(x => !tallW(x));
    if (tall.length && words.length) {
      const x0 = Math.min(...tall.map(x => x.bbox.x0)), x1 = Math.max(...tall.map(x => x.bbox.x1)), y0 = Math.min(...tall.map(x => x.bbox.y0)), y1 = Math.max(...tall.map(x => x.bbox.y1));
      let text = tall.map(x => x.text.trim()).join('');
      if (/^[\\/|]*[AÅÄVv]{1,2}[\\/|]*$/.test(text) && text.length > 1) text = 'W';   // the usual misreadings of a big W: "\A/", "\Å/", "VV"
      items.push({ s: peLig(text), x: x0 / scale, y: y1 / scale, w: (x1 - x0) / scale, size: (y1 - y0) * 0.8 / scale, i: false, b: false, sc: false, mono: false, gl: false,
        oy0: y0 / scale, oy1: y1 / scale, wt: y0 / scale, wb: y1 / scale, conf: Math.min(...tall.map(x => x.confidence)), bigInitial: true });
    }
    if (!words.length) continue;
    // the baseline, which slopes when the page was scanned a little askew; without one from the reading,
    // a level line where most words stand (letters with descenders go below it)
    const bl = ln.baseline;
    const baseAt = bl && bl.has_baseline !== false && bl.x1 > bl.x0 ? x => (bl.y0 + (bl.y1 - bl.y0) * (x - bl.x0) / (bl.x1 - bl.x0)) : (() => { const m = peMedian(words.map(x => x.bbox.y1)); return () => m; })();
    // how far the line's letters reach above and below it, the same for all its words (so they line up)
    const mid = x => (x.bbox.x0 + x.bbox.x1) / 2;
    const asc = Math.max(...words.map(x => baseAt(mid(x)) - x.bbox.y0)), desc = Math.max(0, ...words.map(x => x.bbox.y1 - baseAt(mid(x))));
    const ra = ln.rowAttributes || {};
    // the line's size: its row height, unless a small raised figure (a note's number) made the row look taller than its words
    const wordH = peMedian(words.map(x => x.bbox.y1 - x.bbox.y0));
    // (a line of a few words may have no tall letters or tails: its row height is the better guess; Tesseract's
    // row height runs large on small type, so a longer line is measured by its letters too)
    // a small raised figure (a note's number: "1The", "mauris[T]", "word¹") makes the row look taller: such a line is
    // measured by its other words
    const isRaised = (x, k) => (k === 0 && (PE_OCR_MARK.test(x.text) || /^[0-9¹²³⁴⁵⁶⁷⁸⁹⁰’'`‘"“”*°[\]]{1,3}$/.test(x.text.trim()))) || PE_OCR_REF.test(x.text.trim()) || /[¹²³⁴⁵⁶⁷⁸⁹⁰]/.test(x.text);
    const plain = words.filter((x, k) => !isRaised(x, k));
    const raised = plain.length < words.length;
    const rowH = ra.rowHeight || ra.row_height;
    const rh = (!tall.length && rowH) || (asc + desc) * 0.9;   // (a drop cap stretched the row: then its letters)
    let size;
    if (raised && plain.length) {
      const a2 = Math.max(...plain.map(x => baseAt(mid(x)) - x.bbox.y0)), d2 = Math.max(0, ...plain.map(x => x.bbox.y1 - baseAt(mid(x))));
      size = Math.min(rh, (a2 + d2) * 0.95, peMedian(plain.map(x => x.bbox.y1 - x.bbox.y0)) * 1.05);   // (its baseline may be thrown off too)
    } else size = words.length >= 4 ? Math.min(rh, (asc + desc) * 0.9) : rh;
    // best of all, the x-height Tesseract measured (row height less ascenders and descenders): the same on every line
    // set in one size, whatever its letters; type's x-height is about 0.45 of its size
    const xh = rowH && ra.ascenders != null && ra.descenders != null ? rowH - Math.abs(ra.ascenders) - Math.abs(ra.descenders) : 0;
    if (xh > 2 && !tall.length) size = xh / 0.45;
    size /= scale;
    const near = x => Math.abs(x.bbox.y1 - baseAt(mid(x))) < wordH * 0.45;
    const mixed = words.filter(near).length < words.length * 0.6;   // the reading put two lines into one (beside a drop cap, say)
    for (const x of words) {
      const own = mixed && !near(x);
      const b = own ? x.bbox.y1 : baseAt(mid(x));
      const top = own ? x.bbox.y0 : b - asc, bottom = own ? x.bbox.y1 + (desc > 0 ? desc * 0.2 : 0) : b + desc;
      items.push({ s: peLig(x.text.trim()), x: x.bbox.x0 / scale, y: b / scale, w: (x.bbox.x1 - x.bbox.x0) / scale, size: own ? (x.bbox.y1 - x.bbox.y0) / scale : size, i: false, b: false, sc: false, mono: false, gl: false,
        oy0: top / scale, oy1: bottom / scale, wt: x.bbox.y0 / scale, wb: x.bbox.y1 / scale, conf: x.confidence, tl: own ? null : lineNo,
        slant: peSlant(px, PW, x.bbox.x0, x.bbox.y0, x.bbox.x1, x.bbox.y1) });
    }
  }
  peItalics(items);
  // words are items of their own: a space between each, as the gaps say
  return items;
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
  let ocrDone = 0, ocrTime = 0, layerPages = 0;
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
    let items = [];
    for (const it of tc.items) {
      if (!it.str || !it.str.trim()) continue;
      const t = pdfjsLib.Util.transform(vp.transform, it.transform);
      const size = Math.hypot(t[2], t[3]);
      if (!size || Math.abs(t[1]) > size * 0.2) continue;   // turned text (a label up the margin) is left out
      const f = fontOf(it.fontName);
      items.push({ s: peLig(it.str), x: t[4], y: t[5], w: it.width * (vp.scale || 1), size, i: f.i, b: f.b, sc: f.sc, mono: f.mono, gl: f.glyphless });
    }
    let figs = peFigureBoxes(ops, vp.transform, W, H);
    // a scanned page: a picture over most of the page, and no text, or only an invisible text layer from text recognition
    const textWords0 = items.reduce((n, it) => n + (it.s.match(/\p{L}+/gu) || []).length, 0);
    const big = figs.find(f => (f.x1 - f.x0) * (f.y1 - f.y0) > W * H * 0.5);
    // a text layer that is not seen (drawn in render mode 3, as JSTOR's and the Internet Archive's are, or in Tesseract's
    // glyphless font) lies over the picture of the page: the page is a scan, whatever its font
    const invisible = peInvisibleShare(ops) > 0.8;
    const scanned = !!big && (textWords0 < 5 || invisible || items.filter(it => it.gl).length > items.length / 2);
    const layer = scanned && textWords0 >= 5;
    if (layer) layerPages++;
    let ocr = false;
    // a scan is read again with text recognition (its own layer is often poor: letters spread out, words split),
    // unless the PDF's own layer is asked for (faster)
    if (scanned && opts.ocr && (textWords0 < 5 || opts.scanText !== 'layer')) {
      const left = ocrDone ? Math.round(ocrTime / ocrDone * (pdf.numPages - i + 1) / 60000) : null;
      progress(`Reading scanned page ${i} of ${pdf.numPages} (text recognition)${left != null ? ` · about ${left < 1 ? 'a minute' : left + ' min'} left` : '…'}`);
      const t0 = performance.now();
      items = await peOcrItems(page, opts.ocrLangs || ['nor', 'eng']);
      ocrTime += performance.now() - t0; ocrDone++;
      ocr = items.length > 0;
    } else if (layer) {   // its own text layer: the words' places are known already
      ocr = true;
      items.forEach(it => { it.oy0 = it.y - it.size * 0.85; it.oy1 = it.y + it.size * 0.28; it.conf = 100; });
    }
    if (ocr) {
      const dots = figs.dots;
      // the scan itself is not a picture; the pictures on it are what no word covers
      figs = figs.filter(f => f !== big).concat(await peScanFigures(page, W, H, items));
      figs.dots = dots;
      // what text recognition read inside a picture is not text
      const inPic = it => figs.some(f => { const t = it.oy0 != null ? it.oy0 : it.y - it.size, bt = it.oy1 != null ? it.oy1 : it.y;
        const ox = Math.min(it.x + it.w, f.x1) - Math.max(it.x, f.x0), oy = Math.min(bt, f.y1) - Math.max(t, f.y0);
        return ox > 0 && oy > 0 && ox * oy > it.w * (bt - t) * 0.3; });
      items = items.filter(it => !inPic(it));
    }
    const lines = peLines(items, figs, W, H);
    // each word of a scanned line is cut out from the line's top to its foot, measured from its own baseline
    if (ocr) for (const ln of lines) ln.items.forEach(it => { it.ocr = { n: i, W, top: it.oy0, bottom: it.oy1 }; });
    // a line with a small drawn dot just before it is a list item (its bullet is a shape, not a letter)
    for (const ln of lines) if (figs.dots.some(d => d.x1 <= ln.x0 + 0.5 && ln.x0 - d.x1 < ln.size * 2.5 && (d.y0 + d.y1) / 2 < ln.y && (d.y0 + d.y1) / 2 > ln.y - ln.size)) ln.dot = true;
    const scan = scanned && !ocr;   // a scan with no words to go by: it comes in as a picture of the page
    pages.push({ n: i, W, H, lines, figs, scan, ocr, glyphless: items.length && items.filter(it => it.gl).length > items.length / 2, pdfLabel: labels ? labels[i - 1] || '' : '' });
    page.cleanup();
    if (opts.stop && opts.stop.stop) { await pdf.destroy(); throw new Error('Stopped.'); }
  }
  // the size of the body text: what most letters are set in
  const all = pages.flatMap(p => p.lines);
  let B = peMode(all.map(l => [l.size, l.text.length]), 0.25) || 10;
  // on scanned pages each line's size is an estimate: lines near the scans' body size are given that size, so
  // that all the body text's words are shown at one scale (and its paragraphs hold together)
  // On scanned pages each line's size is an estimate, and the pages may have been scanned at different scales (the
  // left and the right pages, say). Each page's body size is found from its longer lines; lines near it get it (a
  // note's smaller lines, a heading's bigger ones stay apart). The word pictures keep the page's own scale (osize);
  // for finding paragraphs, headings and notes all pages are brought to one size.
  const scanPages = pages.filter(p => p.ocr);
  if (scanPages.length) {
    const wmed = ls => { const v = ls.flatMap(l => Array(Math.max(1, Math.round(l.text.length / 10))).fill(l.size)).sort((a, b) => a - b); return v.length ? v[v.length >> 1] : 0; };
    const all0 = wmed(scanPages.flatMap(p => p.lines.filter(l => l.items.length >= 4)));
    for (const p of scanPages) {
      const longs = p.lines.filter(l => l.items.length >= 4);
      const Bp = longs.length >= 5 ? wmed(longs) : all0;
      p.bodySize = Bp;
      for (const ln of p.lines) {
        const r = ln.size / Bp, short = ln.items.length <= 3;
        // (a long line is not a heading; beside a drop cap its size is a poor guess)
        if (ln.besideCap || (short ? (r > 0.92 && r < 1.45) : (r > 0.92 && r < 1.5))) { ln.size = Bp; ln.items.forEach(it => { if (!it.dropcap) it.size = Bp; }); }
      }
      // a short line right under body text, at the usual spacing (a paragraph's last word or two), is body text too
      const ls = p.lines.slice().sort((a, b) => a.y - b.y);
      ls.forEach((ln, k) => {
        if (ln.size === Bp || ln.items.length > 3) return;
        const up = ls.slice(0, k).reverse().find(u => u.col === ln.col);
        if (up && up.size === Bp && ln.y - up.y > Bp * 0.8 && ln.y - up.y < Bp * 1.7 && Math.abs(ln.x0 - up.x0) < Bp * 3) { ln.size = Bp; ln.items.forEach(it => { if (!it.dropcap) it.size = Bp; }); }
      });
    }
    const Bs = [...scanPages.map(p => p.bodySize)].sort((a, b) => a - b)[scanPages.length >> 1];
    for (const p of scanPages) {
      const f = Bs / p.bodySize;
      for (const ln of p.lines) { ln.size *= f; ln.items.forEach(it => { it.osize = it.osize || it.size; it.size *= f; }); }
    }
    if (scanPages.length > pages.length / 2) B = Bs;
  }
  const doc = { pdf, pages, B, outline, meta, labels, stop: opts.stop, layerPages, scanText: opts.scanText };
  peAnalyse(doc, opts, []);
  return doc;
}

const peShape = t => new Set(String(t).toLowerCase().replace(/[0-9]+/g, '#').replace(/\b[ivxlcdm]{1,7}\b/g, '#').split(/[^\p{L}#]+/u).filter(Boolean));
const peLike = (a, b) => { const A = peShape(a), Bs = peShape(b); if (!A.size && !Bs.size) return 1; let n = 0; A.forEach(w => { if (Bs.has(w)) n++; }); return n / (A.size + Bs.size - n); };
const PE_FOLIO = /^(\d{1,4}|[ivxlcdm]{1,7})$/i;

/** Which lines are running heads, feet and stamps, and which printed page each PDF page is. Run again
   whenever the person teaches it (rules from the workshop):
   { kind: 'folio', parity, x, y, size }: the printed page number stands here on pages of this parity;
   { kind: 'drop', scope: 'book' | 'page', page, x0, x1, y, size, text }: lines like this one, here, are left out. */
function peAnalyse(doc, opts, rules) {
  const { pages, B, labels } = doc;
  const folios = rules.filter(r => r.kind === 'folio'), drops = rules.filter(r => r.kind === 'drop');
  // how each page comes into the EPUB: as text, as its words' pictures reflowed (a scan), or as one picture
  // a rule drawn on every page (under the running head, over the notes) is the page's furniture, not the book's
  const ruleKey = f => Math.round(f.y0 / 6) + ':' + Math.round((f.x1 - f.x0) / 12);
  const ruleCount = new Map();
  pages.forEach(p => new Set((p.figs || []).filter(f => f.kind === 'rule').map(ruleKey)).forEach(k => ruleCount.set(k, (ruleCount.get(k) || 0) + 1)));
  pages.forEach(p => { const f = p.figs || []; for (let k = f.length - 1; k >= 0; k--) if (f[k].kind === 'rule' && ruleCount.get(ruleKey(f[k])) >= 3) f.splice(k, 1); });
  // scanned pages: word images, unless the book is asked for as text (rule 'scanmode'); one page can still differ ('pagemode')
  const scanAs = (rules.find(r => r.kind === 'scanmode') || {}).mode === 'text' ? 'text' : 'words';
  doc.scanAs = scanAs;
  doc.pageMode = new Map(pages.map(p => [p.n, p.ocr ? scanAs : p.scan ? 'picture' : 'text']));
  rules.filter(r => r.kind === 'pagemode').forEach(r => { if (r.mode !== 'words' || pages[r.page - 1].ocr) doc.pageMode.set(r.page, r.mode); });
  pages.forEach(p => {
    const edge = Math.max(p.H * 0.08, 40);
    // the top and the foot of the printed area too (a scan can sit well inside its page)
    const byY0 = p.lines.slice().sort((a, b) => a.y - b.y), first = byY0[0], last = byY0[byY0.length - 1];
    p.lines.forEach(ln => {
      ln.running = false; ln.taught = false;
      const small = ln.size <= B * 1.12;
      ln.zone = small && (ln.y < edge || ln === first) ? 'head' : small && (ln.y > p.H - edge || ln === last) ? 'foot' : '';
    });
    // the top line, with the page number at one end and a gap below it, is a running head even when it is found only once
    const byY = p.lines.slice().sort((a, b) => a.y - b.y), t = byY[0], u = byY[1];
    if (t && t.zone === 'head' && t.text.length < 90 && /^\s*(\d{1,4}|[ivxlcdm]{1,7})\s+\S|\S\s+(\d{1,4}|[ivxlcdm]{1,7})\s*$/i.test(t.text) && (!u || u.y - t.y > t.size * 1.6)) t.running = true;
    // taught: lines like a line the person left out, in the same place
    for (const r of drops) {
      if (r.scope === 'page' && r.page !== p.n) continue;
      for (const ln of p.lines) {
        const near = Math.abs(ln.y - r.y) < Math.max(ln.size, r.size) * 1.2 && ln.x0 < r.x1 + 20 && ln.x1 > r.x0 - 20 && Math.abs(ln.size - r.size) < 1;
        if (near && (r.scope === 'page' || peLike(ln.text, r.text) >= 0.4)) { ln.zone = ln.zone || (ln.y < p.H / 2 ? 'head' : 'foot'); ln.running = true; ln.taught = 'drop'; }
      }
    }
    // taught: where the page number stands (left-hand and right-hand pages apart; a parity not taught tries the other's place, and its mirror)
    if (folios.length) {
      const own = folios.filter(r => r.parity === p.n % 2);
      const tries = own.length ? own : folios.flatMap(r => [r, Object.assign({}, r, { x: p.W - r.x })]);
      p.taughtFolio = null;
      for (const r of tries) {
        for (const ln of p.lines) {
          const it = ln.items.find(i => PE_FOLIO.test(i.s.trim()) && Math.abs(i.x + i.w / 2 - r.x) < Math.max(14, r.size * 2) && Math.abs(i.y - r.y) < Math.max(i.size, r.size) * 1.3);
          if (!it) continue;
          p.taughtFolio = it.s.trim();
          // the line it stands in is a running head or foot when it stands near the edge, or is only the number
          if (PE_FOLIO.test(ln.text.trim()) || ln.y < p.H * 0.15 || ln.y > p.H * 0.85) { ln.zone = ln.zone || (ln.y < p.H / 2 ? 'head' : 'foot'); ln.running = true; ln.taught = 'folio'; }
          break;
        }
        if (p.taughtFolio) break;
      }
    }
  });
  pgRunning(pages);
  if (folios.length) pages.forEach(p => { p.folios = p.taughtFolio ? [p.taughtFolio] : []; });
  doc.source = pgLabelPages(pages, folios.length && !(opts.pdfPage && opts.printedPage) ? null : labels, opts);
  if (folios.length) doc.source = doc.source.replace('from the page numbers in the margins', 'from the page numbers where you showed them');
  return doc;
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

  // the book's own words, to tell a hyphen that breaks a word at the line's end from a real one ("self-evident")
  const vocab = new Set();
  pages.forEach(p => p.body.forEach(l => { const ws = l.text.toLowerCase().match(/\p{L}+(?:[-‐]\p{L}+)*/gu) || []; ws.slice(0, /[-‐­]$/.test(l.text) ? -1 : undefined).forEach(w => vocab.add(w.replace(/‐/g, '-'))); }));
  const keepHyphen = (before, after) => { const a = before.toLowerCase(), b = after.toLowerCase(); return !vocab.has(a + b) && vocab.has(a + '-' + b); };
  const blocks = [];
  const notes = [];   // footnotes: { page, mark, runs }
  let pendingPages = [];   // markers waiting for the next thing on a page (blank pages before it)
  let para = null;   // the paragraph being built
  const runsOf = (ln, out) => {
    for (const it of ln.items) {
      const s = it.s;
      const mark = it.sup && PE_MARK.test(s.trim());
      if (mark && out.kind !== 'fn') { out.runs.push({ ref: s.trim(), refPage: ln.page, x: it.x, w: it.w, size: it.size }); continue; }
      out.runs.push({ s, i: it.i, b: it.b, sc: it.sc, mono: it.mono, sup: it.sup && !mark, sub: it.sub, x: it.x, w: it.w, size: it.size, y: it.y, ocr: it.ocr, ox: it.ox, ow: it.ow, oy: it.oy, conf: it.conf, osize: it.osize, wb: it.wb, wt: it.wt, dc: !!it.dropcap });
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
      const nextWord = ((firstItem && firstItem.s.match(/^\p{L}+/u)) || [''])[0];
      if (lower && /\p{L}[-‐­‑¬]$/u.test(lt.s)) { if (!keepHyphen((lt.s.match(/(\p{L}+)[-‐­‑¬]$/u) || ['', ''])[1], nextWord)) { if (lt.ocr) { lt.trim = 1 / lt.s.length; lt.glue = true; } lt.s = lt.s.slice(0, -1); } else lt.s = lt.s.slice(0, -1) + '-'; joined = true; }
      else if (lower && /^[-‐­‑¬]$/.test(lt.s) && pt && /\p{L}$/u.test(pt.s)) { lt.s = keepHyphen((pt.s.match(/(\p{L}+)$/u) || ['', ''])[1], nextWord) ? '-' : ''; if (pt.ocr && !lt.s) pt.glue = true; joined = true; }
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
    // (on a scanned page the number is often read stuck to the note's first word: "1The")
    const startsWithMark = l => (l.items[0] && l.items[0].sup) || /^([0-9]{1,3}|[*†‡§¶]{1,3})[.\s)]/.test(l.text) || (p.ocr && PE_OCR_MARK.test(l.text));
    const fnSet = new Set();
    for (const col of [...new Set(body.map(l => l.col))]) {
      const cl = body.filter(l => l.col === col);
      const foot = [];
      for (let k = cl.length - 1; k >= 0; k--) {
        const l = cl[k], up = cl[k - 1], below = foot[0];
        const small = x => x && x.size < B * 0.93;
        // (one line that measured a little big, between note lines and as close as they are, is a note line too)
        const between = !small(l) && small(up) && below && below.y - l.y < G * 0.95;
        if ((small(l) || between) && l.y > p.H * 0.5) foot.unshift(l); else break;
      }
      if (!foot.length) continue;
      const above = cl[cl.length - foot.length - 1];
      // a note from the page before that had not ended goes on here, at the top of the foot, without a mark of its own
      const lastNote = notes[notes.length - 1];
      const runsOn = lastNote && lastNote.page === p.n - 1 && !PE_END.test(lastNote.lines[lastNote.lines.length - 1].text.trim()) && !startsWithMark(foot[0]);
      if (above ? (foot[0].y - above.y > G * 1.25 || startsWithMark(foot[0])) && (foot.some(startsWithMark) || runsOn) : (startsWithMark(foot[0]) || runsOn)) foot.forEach(l => fnSet.add(l));
    }
    const main = body.filter(l => !fnSet.has(l)), fns = body.filter(l => fnSet.has(l));
    // pictures, put among the lines by where they stand
    const mode = (doc.pageMode && doc.pageMode.get(p.n)) || (p.scan ? 'picture' : 'text');
    const figs = mode === 'picture' ? [{ x0: 0, y0: 0, x1: p.W, y1: p.H, full: true, kind: 'page' }] : p.figs.filter(f => !f.full);
    if (mode === 'picture') { main.length = 0; fns.length = 0; }   // the page as a picture: its text is not used
    const flow = main.map(l => ({ line: l }));
    for (const f of figs) {
      const col = p.lines.some(l => l.col) ? ((f.x0 + f.x1) / 2 < p.W / 2 ? 1 : 2) : 0;
      let at = flow.findIndex(x => x.line && x.line.col === col && x.line.y - x.line.size > f.y0);
      if (at < 0) at = flow.findIndex(x => x.line && x.line.col > col);
      flow.splice(at < 0 ? flow.length : at, 0, { fig: f });
    }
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
      // a note in the margin (outside the text block): its own little block, and the paragraph goes on
      if (!e.guess && (ln.x1 < e.L - 6 || ln.x0 > e.R + 6) && ln.text.length < 200) {
        const last = blocks[blocks.length - 1], pl = last && last.kind === 'margin' && last.lines[last.lines.length - 1];
        if (pl && pl.page === p.n && ln.y - pl.y < ln.size * 1.8) append(last, ln);
        else { const keep = para; const m = Object.assign({ kind: 'margin', runs: [], lines: [], page: p.n }); append(m, ln); blocks.push(m); para = keep; }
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
        else if (samePage && pl.besideCap && ln.y > pl.y && ln.y - pl.y < Math.max(G, s * 1.15) * 1.45) cont = true;   // on from a line beside a drop cap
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
      const m = first && first.sup && PE_MARK.test(first.s.trim()) ? first.s.trim() : (/^([0-9]{1,3}|[*†‡§¶]{1,3})[.\s)]/.exec(l.text) || (p.ocr && PE_OCR_MARK.exec(l.text)) || [])[1];
      if (m) {
        fn = { page: p.n, mark: m, runs: [], lines: [], kind: 'fn' };
        notes.push(fn);
        append(fn, l);
        // the mark itself is not part of the note's text
        const r = fn.runs.find(r2 => r2.s != null && r2.s.trim());
        if (r) {
          const was = r.s;
          r.s = r.s.trim() === m ? '' : r.s.replace(new RegExp('^\\s*' + m.replace(/[*.?+^$()[\]{}|\\]/g, '\\$&') + '[.)]?\\s*'), '');
          if (r.ocr && r.s && r.s.length < was.length) {   // a scanned word: its picture loses the number too
            const L = was.length, kk = L - r.s.length, x = r.ox != null ? r.ox : r.x, w = r.ow != null ? r.ow : r.w;
            r.ox = x + w * kk / L; r.ow = w * (L - kk) / L; r.oy = r.oy != null ? r.oy : r.y;
          }
        }
      } else if (fn) append(fn, l);
      else if (notes.length) append(notes[notes.length - 1], l);   // a note that runs on from the page before
    }
    // a scanned page: a note's number is read stuck to the word before it ("mauris.1", or "mauris[T]" when the small
    // raised figure is misread); it is cut off the word and becomes the link. The page's notes and these numbers are
    // paired in order when there are as many of each; otherwise only numbers read as the note's own number count.
    if (p.ocr) {
      const pageNotes = notes.filter(n => n.page === p.n && n.lines.length && n.lines[0].page === p.n);
      if (pageNotes.length) {
        const cands = [];
        for (const b of blocks.slice(-40)) for (let k = 0; k < b.runs.length; k++) {
          const r = b.runs[k];
          if (!r.ocr || r.ocr.n !== p.n || r.s == null || b.kind === 'h' || b.kind === 'label') continue;
          const m = PE_OCR_REF.exec(r.s), ms = !m && PE_OCR_REF_SYM.exec(r.s);
          if (m && !/\d[.,]?$/.test(m[1])) cands.push({ b, r, m });   // not a number like 1.1 or 1990,
          else if (ms && !/^[.,;:!?)]?\?$/.test(ms[2])) cands.push({ b, r, m: ms });   // (a plain "?" ends a question)
          else if (/^[0-9¹²³⁴⁵⁶⁷⁸⁹⁰]{1,2}$/.test(r.s) && r.wb != null && r.wt != null && r.wb < r.y - (r.osize || r.size) * 0.08 && r.wb - r.wt < (r.osize || r.size) * 0.55)
            cands.push({ b, r, m: [r.s, '', r.s], whole: true });   // a small raised number standing alone (not a figure of the text's own size)
        }
        const digits = c => /^\d+$/.test(peSupDigits(c.m[2]));
        const pairs = cands.length === pageNotes.length ? cands.map((c, i) => [c, pageNotes[i]])
          : cands.filter(digits).map(c => [c, pageNotes.find(n => n.mark === peSupDigits(c.m[2]))]).filter((x, i, all) => x[1] && all.findIndex(y => y[1] === x[1]) === i);
        pageNotes.forEach((n, i) => { n.mark = /^\d+$/.test(peSupDigits(n.mark)) ? peSupDigits(n.mark) : String(i + 1); });
        for (const [c, n] of pairs) {
          const { b, r, m } = c, L = r.s.length, kk = m[2].length, x = r.ox != null ? r.ox : r.x, w = r.ow != null ? r.ow : r.w;
          if (c.whole) { delete r.s; Object.assign(r, { ref: n.mark, refPage: p.n }); continue; }   // the number read as a word of its own
          const ref = { ref: n.mark, refPage: p.n, ocr: r.ocr, ox: x + w * (L - kk) / L, ow: w * kk / L, oy: r.oy != null ? r.oy : r.y, x: r.x, w: r.w, y: r.y, size: r.size, osize: r.osize };
          r.s = m[1]; r.trim = (r.trim || 0) + kk / L;
          b.runs.splice(b.runs.indexOf(r) + 1, 0, ref);
        }
      }
    }
  }
  // scanned notes are numbered in order: a number read with a letter stuck to it ("81 am" for "8 I am") is put right
  for (let k = 1; k < notes.length - 1; k++) {
    const n = notes[k], a = +notes[k - 1].mark, c = +notes[k + 1].mark, want = String(a + 1);
    if (!n.lines.length || !pages[n.page - 1].ocr || !/^\d+$/.test(n.mark) || n.mark === want || c !== a + 2 || !n.mark.startsWith(want)) continue;
    const rest = n.mark.slice(want.length).replace(/1/g, 'I').replace(/0/g, 'O');
    n.mark = want;
    const r = n.runs.find(x => x.s != null);
    if (r) r.s = rest + r.s;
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
      const flushRight = !centred && b.lines.length <= 3 && b.lines.every(l => Math.abs(e.R - l.x1) < b.size * 0.8 && l.x0 - e.L > (e.R - e.L) * 0.3);   // an epigraph's source, a signature
      b.kind = centred ? 'center' : flushRight ? 'right' : 'quote';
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
  let out = '', open = null, glued = 0;
  const tagsOf = r => [r.mono && /\p{L}/u.test(r.s) && 'code', r.b && 'strong', r.i && /\p{L}/u.test(r.s) && 'em', r.sc && 'span class="smallcaps"', r.sup && 'sup', r.sub && 'sub'].filter(Boolean);
  const close = () => { if (open) { out += open.slice().reverse().map(t => '</' + t.split(' ')[0] + '>').join(''); open = null; } };
  const same = (a, b) => a && b && a.join('|') === b.join('|');
  // the text of a run, with the trailing spaces taken out of styled runs (so "<em>word </em>" becomes "<em>word</em> ")
  for (let k = 0; k < runs.length; k++) {
    const r = runs[k];
    if (r.page) { close(); out += ctx.marker(r.page); continue; }
    if (r.ref != null) { close(); out += ctx.ref(r); continue; }
    if (!r.s) continue;
    if (r.ocr && ctx.word && r.s.trim()) {
      const wd = ctx.word(r);
      if (wd) {
        // the two halves of a word broken over two lines of the scan stay together on one line
        close();
        if (r.glue && !glued) { out += '<span class="owj">'; glued = 1; }
        out += wd;
        if (glued && !r.glue) { out += '</span>'; glued = 0; }
        continue;
      }
    }
    if (r.dc && r.s.trim()) { close(); out += `<span class="dropcap">${peEsc(r.s.trim())}</span>`; continue; }   // a big first letter, as a big first letter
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
  if (glued) out += '</span>';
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

  // page references as links to the page markers: "see p. 45", the contents' page numbers, the index's
  const labels = new Set(); blocks.forEach(b => b.runs.forEach(r => { if (r.page && r.page.label) labels.add(r.page.label); }));
  const pid = l => 'page-' + l.replace(/[^A-Za-z0-9]/g, '_');
  const linkPages = (html, mode) => {
    let inA = 0;
    return html.split(/(<[^>]+>)/).map(seg => {
      if (seg.startsWith('<')) { if (/^<a[\s>]/i.test(seg)) inA++; else if (/^<\/a>/i.test(seg)) inA = Math.max(0, inA - 1); return seg; }
      if (inA || !seg.trim()) return seg;
      const a = l => labels.has(l) ? `<a href="#${pid(l)}">${l}</a>` : l;
      if (mode === 'text') return seg.replace(/\b(pp?\.|pages?|sidene?|s\.)(\s|&nbsp;| )?(\d{1,4}|[ivxlcdm]{1,6})\b/gi, (m0, w, sp, n) => labels.has(n) ? `${w}${sp || ''}${a(n)}` : m0);
      if (mode === 'toc') return seg.replace(/(^|\s)(\d{1,4}|[ivxlcdm]{1,7})(\s*)$/i, (m0, pre, n, post) => pre + a(n) + post);
      if (mode === 'index') return seg.replace(/(^|[\s,;–-])(\d{1,4})\b/g, (m0, pre, n) => pre + a(n));
      return seg;
    }).join('');
  };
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
        return `<span class="pagenum" epub:type="pagebreak" role="doc-pagebreak" id="${id}" aria-label="${peEsc(pg.label)}" data-page="${peEsc(pg.label)}" data-pdf="${pg.n}">${peEsc(opts.label || '')}${peEsc(pg.label)}</span>`;
      },
      word: r => doc.pageMode.get(r.ocr.n) === 'words' ? peWordSpan(r) : null,
      ref: r => {
        const n = noteFor.get(r);
        const mark = r.ocr && doc.pageMode.get(r.ocr.n) === 'words' ? peWordSpan(r) : `<sup>${peEsc(r.ref)}</sup>`;   // a scanned page: the number as printed
        if (!n) return mark;
        chNotes.push(n);
        return `<a epub:type="noteref" role="doc-noteref" id="${r.id}" href="#${n.id}">${mark}</a>`;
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
      else if (b.kind === 'right') html.push(`<p class="right">${inner()}</p>`);
      else if (b.kind === 'margin') html.push(`<aside class="marginnote">${inner()}</aside>`);
      else if (b.kind === 'p') { const t = inner(); html.push(`<p${b.indented && !/^(<[^>]+>)*<span class="dropcap">/.test(t) ? '' : ' class="noindent"'}>${t}</p>`); }
      else if (b.kind === 'fig') {
        const name = `fig-${String(++fig).padStart(3, '0')}`;
        b.imageName = name;
        const lead = b.runs.filter(r => r.page).map(r => ctx.marker(r.page)).join('');
        const cap = b.caption ? `<figcaption>${peRunsHtml(b.caption.runs, ctx)}</figcaption>` : '';
        const ext = b.fig.kind === 'image' || b.fig.kind === 'page' ? 'jpg' : b.fig.kind === 'rule' || b.fig.kind === 'art' ? 'svg' : 'png';
        // a rule or an ornament: as wide, against the text, as it is on the page
        const pg = doc.pages[b.pdfPage - 1], tw = pg && pg.lines.length ? Math.max(...pg.lines.map(l => l.x1)) - Math.min(...pg.lines.map(l => l.x0)) : 0;
        const deco = b.fig.kind === 'rule';
        const wide = deco && tw > 0 ? ` style="width:${Math.min(100, Math.round((b.fig.x1 - b.fig.x0) / tw * 100))}%"` : '';
        html.push(lead + `<figure id="${name}"${deco ? ' class="decoration"' : ''}><img src="images/${name}.${ext}"${wide} alt="${b.caption ? peEsc(b.caption.runs.filter(r => r.s).map(r => r.s).join('').trim().slice(0, 200)) : ''}"/>${cap}</figure>`);
      } else if (b.kind === 'table') {
        const lead = b.runs.filter(r => r.page).map(r => ctx.marker(r.page)).join('');
        const cell = (c, tag) => `<${tag}>${peRunsHtml(peCellRuns(c), ctx)}</${tag}>`;
        const rows = b.rows.map((r, i) => `<tr>${r.map(c => cell(c, b.head && i === 0 ? 'th' : 'td')).join('')}</tr>`);
        const cap = b.caption ? `<caption>${peRunsHtml(b.caption, ctx)}</caption>` : '';
        html.push(lead + `<div class="table-wrap"><table>${cap}${b.head ? `<thead>${rows[0]}</thead><tbody>${rows.slice(1).join('')}</tbody>` : `<tbody>${rows.join('')}</tbody>`}</table></div>`);
      }
    }
    if (list) html.push('</ul>');
    // page references become links (the contents and the index have numbers alone)
    const kindOfPart = /^\s*((table of )?contents|innhold(sliste)?|indhold)\b/i.test(title || firstHead || pt.title || '') ? 'toc'
      : /^\s*((subject |name |author )?index|register|stikkord(register)?|personregister|saksregister)\b/i.test(title || firstHead || pt.title || '') ? 'index' : 'text';
    for (let k = 0; k < html.length; k++) if (!/^<h\d/.test(html[k].replace(/^(<span class="pagenum"[^>]*>[^<]*<\/span>)+/, ''))) html[k] = linkPages(html[k], kindOfPart);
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

/** A scanned word as its picture: a piece of the page's image (images/scan-N.png), measured in ems of its own
   text size so that it grows with the reader's text; its recognised text is inside, invisible, for search,
   selection and notes. */
function peWordSpan(r) {
  const k = 1 / (r.osize || r.size), f = v => String(Math.round(v * k * 1000) / 1000).replace(/^-0$/, '0') + 'em';
  const pad = (r.osize || r.size) * 0.05;
  const x = r.ox != null ? r.ox : r.x, w0 = r.ow != null ? r.ow : r.w, y = r.oy != null ? r.oy : r.y;
  const w = w0 * (1 - (r.trim || 0)) + 2 * pad, top = r.ocr.top - pad, hgt = r.ocr.bottom - r.ocr.top + 2 * pad;
  const below = r.ocr.bottom + pad - y;
  return `<span class="ow sc${r.ocr.n}${r.conf != null && r.conf < 70 ? ' lc' : ''}" style="width:${f(w)};height:${f(hgt)};background-size:${f(r.ocr.W)} auto;background-position:${f(-(x - pad))} ${f(-top)};vertical-align:${f(-below)}">${peEsc(r.s != null ? r.s : r.ref)}</span>`;
}

/** A PNG with four shades of ink (2 bits a pixel, a palette with clearness): a quarter of what the canvas makes. */
let peCrc = null;
async function pePng2(shade, w, h) {
  if (typeof CompressionStream === 'undefined') return null;
  if (!peCrc) { peCrc = new Uint32Array(256); for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; peCrc[n] = c >>> 0; } }
  const crc = (bytes) => { let c = 0xffffffff; for (let i = 0; i < bytes.length; i++) c = peCrc[(c ^ bytes[i]) & 255] ^ (c >>> 8); return (c ^ 0xffffffff) >>> 0; };
  const chunk = (type, data) => {
    const out = new Uint8Array(12 + data.length), dv = new DataView(out.buffer);
    dv.setUint32(0, data.length); for (let i = 0; i < 4; i++) out[4 + i] = type.charCodeAt(i);
    out.set(data, 8); dv.setUint32(8 + data.length, crc(out.subarray(4, 8 + data.length)));
    return out;
  };
  const stride = Math.ceil(w / 4), raw = new Uint8Array((stride + 1) * h);
  for (let y = 0; y < h; y++) {
    const o = y * (stride + 1) + 1, row = y * w;   // filter byte 0 (none) at o - 1
    for (let x = 0; x < w; x++) raw[o + (x >> 2)] |= shade[row + x] << (6 - 2 * (x & 3));
  }
  const z = new Uint8Array(await new Response(new Blob([raw]).stream().pipeThrough(new CompressionStream('deflate'))).arrayBuffer());
  const ihdr = new Uint8Array(13), dv = new DataView(ihdr.buffer);
  dv.setUint32(0, w); dv.setUint32(4, h); ihdr[8] = 2; ihdr[9] = 3; ihdr[10] = 0; ihdr[11] = 0; ihdr[12] = 0;
  return new Blob([new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', ihdr), chunk('PLTE', new Uint8Array([20, 20, 20, 20, 20, 20, 20, 20, 20, 20, 20, 20])),
    chunk('tRNS', new Uint8Array([0, 85, 170, 255])), chunk('IDAT', z), chunk('IEND', new Uint8Array(0))], { type: 'image/png' });
}

/** The CSS that gives each scanned page's words their picture. */
function peScanCss(images, urlOf) {
  return images.filter(im => im.scan).map(im => `.sc${im.scan}{background-image:url("${urlOf(im)}")}`).join('\n');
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

/** The workshop's styles (alignment, size, spacing, fonts): also put into an EPUB the workshop opened as it was. */
const PE_STYLE_CSS = `
.align-left { text-align: left; } .align-center { text-align: center; text-indent: 0; } .align-right { text-align: right; text-indent: 0; } .align-justify { text-align: justify; }
.size-xs { font-size: .75em; } .size-s { font-size: .875em; } .size-l { font-size: 1.2em; } .size-xl { font-size: 1.5em; }
.space-before { margin-top: 1.2em; } .space-after { margin-bottom: 1.2em; } p.indent { text-indent: 1.3em; }
.font-serif { font-family: Georgia, "Times New Roman", serif; } .font-sans { font-family: "Helvetica Neue", Arial, sans-serif; } .font-mono { font-family: Menlo, Consolas, monospace; }
.font-garamond { font-family: "EB Garamond", Garamond, Georgia, serif; } .font-baskerville { font-family: "Libre Baskerville", Baskerville, Georgia, serif; } .font-inter { font-family: Inter, "Helvetica Neue", Arial, sans-serif; }
span.smallcaps { font-variant: small-caps; } p.noindent { text-indent: 0; }
`;
const PE_CSS = `
p.noindent { text-indent: 0; }
p.center { text-align: center; text-indent: 0; margin: .4em 0; }
p.right { text-align: right; text-indent: 0; margin: .3em 0; }
aside.marginnote { float: right; clear: right; width: 30%; margin: .2em 0 .6em 1em; padding-left: .6em; border-left: 2px solid #ccc; font-size: .8em; line-height: 1.35; text-align: left; }
code { font-family: Menlo, Consolas, monospace; font-size: .9em; }
span.ow { display: inline-block; overflow: hidden; color: transparent; background-repeat: no-repeat; white-space: nowrap; text-indent: 0; line-height: 1; letter-spacing: -.08em; font-style: normal; font-weight: normal; }
span.owj { white-space: nowrap; }
span.ow::selection { color: transparent; background: rgba(60, 120, 220, .3); }
.table-wrap { overflow-x: auto; }
${PE_STYLE_CSS}
`;

/** The fonts the workshop can put into a book (free, SIL Open Font License; the Latin set, with æ, ø and å):
   class → family and its files (weight, style). */
const PE_FONTS = {
  'font-garamond': { family: 'EB Garamond', file: 'eb-garamond', faces: [[400, 'normal'], [400, 'italic'], [700, 'normal'], [700, 'italic']] },
  'font-baskerville': { family: 'Libre Baskerville', file: 'libre-baskerville', faces: [[400, 'normal'], [400, 'italic'], [700, 'normal']] },
  'font-inter': { family: 'Inter', file: 'inter', faces: [[400, 'normal'], [400, 'italic'], [700, 'normal'], [700, 'italic']] },
};
const peFontFile = (f, [w, st]) => `${f.file}-latin-${w}-${st}.woff2`;
/** @font-face rules for the fonts (classes) given, their files under the prefix. */
function peFontFaces(prefix, classes) {
  return classes.filter(c => PE_FONTS[c]).map(c => { const f = PE_FONTS[c];
    return f.faces.map(fc => `@font-face { font-family: "${f.family}"; font-weight: ${fc[0]}; font-style: ${fc[1]}; src: url("${prefix}${peFontFile(f, fc)}") format("woff2"); }`).join('\n'); }).join('\n');
}

/** Pictures: each figure cut out of the page, drawn at twice its size; and the scanned pages whose words are
   shown as pictures, as ink on a clear ground (so the reader's paper shows through). */
async function peImages(doc, st, progress) {
  const list = [];
  const scans = doc.pages.filter(p => doc.pageMode.get(p.n) === 'words');
  let k = 0;
  for (const p of scans) {
    progress(`Preparing the scanned pages: ${++k} of ${scans.length}`);
    const page = await doc.pdf.getPage(p.n);
    const scale = Math.min(2000 / p.W, 30 / (doc.B || 10));   // about 30 pixels to the body text's size: sharp on a tablet, not too big
    const vp = page.getViewport({ scale });
    const cv = document.createElement('canvas'); cv.width = Math.round(vp.width); cv.height = Math.round(vp.height);
    const g = cv.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, cv.width, cv.height);
    await page.render({ canvasContext: g, viewport: vp }).promise;
    const img = g.getImageData(0, 0, cv.width, cv.height), d = img.data, CW = cv.width;
    // only the words are kept (specks, stains and the page's edges go), as ink in four shades on a clear ground:
    // small, and the reader's paper shows through
    const keep = new Uint8Array(cv.width * cv.height);
    for (const ln of p.lines) for (const it of ln.items) {
      if (!it.ocr) continue;
      const x0 = Math.max(0, Math.floor(((it.ox != null ? it.ox : it.x) - it.size * 0.1) * scale)), x1 = Math.min(CW, Math.ceil(((it.ox != null ? it.ox : it.x) + (it.ow != null ? it.ow : it.w) + it.size * 0.1) * scale));
      const y0 = Math.max(0, Math.floor((it.ocr.top - it.size * 0.1) * scale)), y1 = Math.min(cv.height, Math.ceil((it.ocr.bottom + it.size * 0.1) * scale));
      for (let y = y0; y < y1; y++) keep.fill(1, y * CW + x0, y * CW + x1);
    }
    const shade = new Uint8Array(cv.width * cv.height);
    for (let q = 0, k2 = 0; q < d.length; q += 4, k2++) {
      if (!keep[k2]) continue;
      const a = (225 - (d[q] * 299 + d[q + 1] * 587 + d[q + 2] * 114) / 1000) * 255 / 165;
      shade[k2] = a < 48 ? 0 : a < 128 ? 1 : a < 200 ? 2 : 3;
    }
    let blob = null;
    try { blob = await pePng2(shade, cv.width, cv.height); } catch (e) { console.warn('png', e); }
    if (!blob) {   // without a deflate stream in this browser: the canvas's own PNG
      for (let q = 0, k2 = 0; q < d.length; q += 4, k2++) { d[q] = d[q + 1] = d[q + 2] = 20; d[q + 3] = shade[k2] * 85; }
      g.putImageData(img, 0, 0);
      blob = await new Promise(r => cv.toBlob(r, 'image/png'));
    }
    cv.width = cv.height = 0;
    list.push({ name: `scan-${String(p.n).padStart(4, '0')}.png`, blob, type: 'image/png', scan: p.n });
    page.cleanup();
    if (doc.stop && doc.stop.stop) throw new Error('Stopped.');
  }
  const figs = st.blocks.filter(b => b.kind === 'fig');
  const byPage = new Map(); figs.forEach(b => { if (!byPage.has(b.pdfPage)) byPage.set(b.pdfPage, []); byPage.get(b.pdfPage).push(b); });
  let done = 0;
  for (const [n, bs] of byPage) {
    progress(`Cutting out the pictures: ${++done} of ${byPage.size} pages`);
    const page = await doc.pdf.getPage(n);
    // (lines to be redrawn are read finely: four pixels to the point)
    const scale = bs.some(b => b.fig.kind === 'page') ? 1600 / page.getViewport({ scale: 1 }).width : bs.some(b => b.fig.kind === 'rule' || b.fig.kind === 'art') ? 4 : 2;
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
      if (f.kind === 'rule' || f.kind === 'art') {
        list.push({ name: `${b.imageName}.svg`, blob: new Blob([await peSvg(c2, w, hgt, scale)], { type: 'image/svg+xml' }), type: 'image/svg+xml' });
        continue;
      }
      const jpg = f.kind === 'image' || f.kind === 'page';
      const blob = await new Promise(r => c2.toBlob(r, jpg ? 'image/jpeg' : 'image/png', 0.88));
      list.push({ name: `${b.imageName}.${jpg ? 'jpg' : 'png'}`, blob, type: jpg ? 'image/jpeg' : 'image/png' });
    }
    page.cleanup();
  }
  return list;
}

/** A picture in black lines as an SVG: its ink as shapes (runs of dark pixels, stacked where they line up), drawn
   at the size of the picture on the page. Too intricate a picture (a halftone photograph) goes in as it is. */
async function peSvg(cv, w, h, scale) {
  const d = cv.getContext('2d').getImageData(0, 0, w, h).data;
  const dark = (x, y) => { const q = (y * w + x) * 4; return (d[q] * 299 + d[q + 1] * 587 + d[q + 2] * 114) / 1000 < 150; };
  const rects = []; let open = new Map(), sum = 0, n = 0;
  for (let y = 0; y < h && rects.length <= 12000; y++) {
    const next = new Map();
    for (let x = 0; x < w;) {
      if (!dark(x, y)) { x++; continue; }
      let e = x; while (e < w && dark(e, y)) e++;
      const key = x * 65536 + e, o = open.get(key);
      if (o) { o.h++; next.set(key, o); } else { const r = { x, y, w: e - x, h: 1 }; rects.push(r); next.set(key, r); }
      x = e;
    }
    open = next;
  }
  for (let q = 0; q < d.length; q += 4) { const l = (d[q] * 299 + d[q + 1] * 587 + d[q + 2] * 114) / 1000; if (l < 150) { sum += l; n++; } }
  const ink = n ? Math.round(Math.min(60, sum / n)) : 30, col = '#' + ink.toString(16).padStart(2, '0').repeat(3);
  const W = +(w / scale * 2).toFixed(1), H = +(h / scale * 2).toFixed(1);   // (the size a picture of it would have: two pixels to the point)
  const head = `<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" width="${W}" height="${H}" viewBox="0 0 ${w} ${h}" preserveAspectRatio="none">`;
  if (rects.length > 12000) {
    const png = await new Promise(r => cv.toBlob(r, 'image/png'));
    const b64 = await new Promise(r => { const fr = new FileReader(); fr.onload = () => r(fr.result); fr.readAsDataURL(png); });
    return `${head}<image width="${w}" height="${h}" xlink:href="${b64}"/></svg>`;
  }
  return `${head}<path fill="${col}" d="${rects.map(r => `M${r.x} ${r.y}h${r.w}v${r.h}h-${r.w}z`).join('')}"/></svg>`;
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
  const list = result.images || await peImages(doc, st, progress);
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
  // the fonts the book was given in the workshop go into it (only those used)
  const used = Object.keys(PE_FONTS).filter(c => chapters.some(ch => ch.html.includes(c)));
  const fontFiles = [];
  for (const c of used) for (const fc of PE_FONTS[c].faces) {
    const name = peFontFile(PE_FONTS[c], fc);
    try { const r = await fetch('fonts/' + name); if (r.ok) fontFiles.push({ name, blob: await r.blob(), type: 'font/woff2' }); } catch (e) { console.warn('font', name, e); }
  }
  const blob = await wcEpub(chs, { title: meta.title, authors: meta.authors || [], lang, publisher: meta.publisher || '', date: meta.date || '', isbn: '', doi: '' },
    { list: list.concat(fontFiles) }, { cover, showPages: opts.showPages, noTitlePage: true, extraCss: PE_CSS + '\n' + peFontFaces('images/', used) + '\n' + peScanCss(list, im => 'images/' + im.name) });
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

/** The PDF → EPUB conversion has a page of its own now: the book workshop (workshop.js). */
function pdfToEpubDialog() { location.hash = '#/workshop'; }
