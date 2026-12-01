// ------------------------------------------------------------------ the book workshop: a PDF → an EPUB, side by side
/* A page of its own (#/workshop, or #/workshop?doc=12 for a book's PDF). The PDF is on the left, the EPUB made
   from it (pdf2epub.js) on the right, and the two follow each other page by page. The EPUB can be edited
   freely; its page markers are labels that can be dragged to another word. On the PDF, the person can show
   where the printed page numbers stand (left-hand and right-hand pages apart) and which lines to leave out
   (a running head, "Downloaded from …"), on every page or one; the book is then read again with what was
   taught. Saved as another edition beside the PDF. Plan: "PDF to EPUB editions and book workshop", phase 3. */

const WS_CSS = `
html { background: #e9e9ec; }
body { max-width: 680px; margin: 0 auto; padding: 28px 44px 50vh; background: #fff; min-height: 100vh; box-sizing: border-box; font-size: 17px; }
section.ws-ch { outline: none; padding: 4px 0 18px; }
section.ws-ch + section.ws-ch { border-top: 2px dashed #c4c4c8; margin-top: 26px; padding-top: 22px; }
.pagenum { display: inline-block !important; font: 600 11px/1.5 ui-monospace, Menlo, Consolas, monospace !important; color: #6b5300 !important; background: #fff3c4 !important;
  border: 1px solid #d8b400 !important; border-radius: 4px !important; padding: 0 5px !important; margin: 0 3px !important; vertical-align: 2px; text-indent: 0; font-style: normal;
  cursor: grab; user-select: none; -webkit-user-select: none; white-space: nowrap; }
.pagenum.ws-here { background: #ffd84d !important; border-color: #8a6d00 !important; }
.pagenum[data-hand] { background: #dff3df !important; border-color: #3a8a3a !important; color: #255d25 !important; }
section.endnotes { font-size: .9em; }
span.ow { cursor: pointer; }
span.ow.lc { box-shadow: inset 0 -2px 0 rgba(220, 40, 40, .75); }
span.ow.ws-fixed { box-shadow: inset 0 -2px 0 rgba(40, 150, 60, .8); }
body.ws-showtext span.ow { color: #9b1c1c !important; background-image: none !important; width: auto !important; height: auto !important;
  vertical-align: baseline !important; letter-spacing: 0 !important; overflow: visible !important; line-height: inherit !important; font-family: inherit; }
body.ws-showtext span.ow.lc { background: #ffe1e1 !important; }
img { max-width: 100%; }
::selection { background: #cfe3ff; }
`;

let wsState = null;   // the workshop open now (one at a time)

async function showWorkshop(params) {
  const app = clear(document.getElementById('app'));
  state.tab = 'workshop';
  app.appendChild(header());
  document.title = 'Book workshop · Marginalia Lectoris';
  const opts = {
    showPages: localGet('ml.pg.show', '0') === '1', label: localGet('ml.wc.label', 'p. '),
    makeMain: false, download: localGet('ml.wc.dl', '0') === '1', toLibrary: true, pdfPage: '', printedPage: '',
    ocr: true, ocrLangs: localGet('ml.ws.ocr', 'nor+eng').split('+'), scanText: localGet('ml.ws.scantext', 'read'),
  };
  const S = wsState = { src: null, doc: null, st: null, chapters: null, images: null, rules: [], n: 1, mode: 'read', dirty: false, stop: { stop: false } };
  const main = h('main', { class: 'wspage' });
  app.appendChild(main);

  // ---- the bar along the top: which PDF, convert, save
  const status = h('span', { class: 'muted ws-status' });
  const srcName = h('span', { class: 'ws-src' }, 'No PDF yet');
  const libQ = h('input', { type: 'search', placeholder: 'Find a book in the library…' });
  const libHits = h('div', { class: 'pg-hits' });
  const pick = h('input', { type: 'file', accept: '.pdf,application/pdf', hidden: true });
  const convertBtn = h('button', { class: 'btn fill', disabled: true, onclick: () => convert() }, 'Convert');
  const saveBtn = h('button', { class: 'btn fill', disabled: true, onclick: e => { e.stopPropagation(); savePop.hidden = !savePop.hidden; drawSave(); } }, 'Save the EPUB ▾');
  const savePop = h('div', { class: 'ws-savepop', hidden: true, onclick: e => e.stopPropagation() });
  document.addEventListener('click', () => { savePop.hidden = true; });
  const top = h('div', { class: 'ws-top' },
    h('b', { class: 'ws-title' }, 'Book workshop'),
    h('div', { class: 'pg-libq ws-libq' }, libQ, libHits),
    h('button', { class: 'btn', onclick: () => pick.click() }, 'Choose a PDF…'), pick,
    srcName, convertBtn, status,
    h('div', { class: 'ws-savewrap' }, saveBtn, savePop));

  // ---- left: the PDF page, with its lines when teaching
  const pageInfo = h('span', { class: 'mono' }, '');
  const modeBtns = {};
  const modeBtn = (key, label, tip) => (modeBtns[key] = h('button', { class: 'chip', title: tip, onclick: () => setMode(S.mode === key ? 'read' : key) }, label));
  const rulesBar = h('div', { class: 'ws-rules' });
  const canvas = h('canvas');
  const overlay = h('div', { class: 'ws-overlay' });
  const pageBox = h('div', { class: 'ws-pagebox' }, canvas, overlay);
  const pdfScroll = h('div', { class: 'ws-pdf' }, pageBox);
  const hint = h('div', { class: 'ws-hint muted' });
  // how the page shown comes into the EPUB
  const pageModeBox = h('div', { class: 'ws-pagemode' });
  function drawPageMode() {
    clear(pageModeBox);
    if (!S.doc) return;
    const pg = S.doc.pages[S.n - 1], now = S.doc.pageMode.get(S.n);
    const set = mode => {
      S.rules = S.rules.filter(r => !(r.kind === 'pagemode' && r.page === S.n));
      const dflt = pg.ocr ? S.doc.scanAs : pg.scan ? 'picture' : 'text';
      if (mode !== dflt) S.rules.push({ kind: 'pagemode', page: S.n, mode });
      convert();
    };
    const chip = (mode, label, tip) => h('button', { class: 'chip' + (now === mode ? ' on' : ''), title: tip, onclick: () => { if (now !== mode) set(mode); } }, label);
    pageModeBox.append(...[h('span', { class: 'muted' }, 'This page as'),
      chip('text', 'Text', pg.ocr ? 'The recognised text, as ordinary text (it may have reading mistakes)' : 'The page\'s text, reflowed'),
      pg.ocr ? chip('words', 'Word images', 'Each word cut out of the scan and reflowed: the print as it is, with the recognised text hidden underneath for search and notes') : null,
      chip('picture', 'Picture', 'The whole page as one picture (for a map, a table or a page that does not reflow well)'),
      pg.ocr ? h('span', { class: 'muted ws-scanned' }, '· scanned page') : null].filter(Boolean));   // (append() would write "null")
    // every scanned page at once: as text, or as word images
    if (S.doc.pages.some(p => p.ocr)) {
      const asText = S.doc.scanAs === 'text';
      const setAll = mode => {
        S.rules = S.rules.filter(r => r.kind !== 'scanmode' && !(r.kind === 'pagemode' && S.doc.pages[r.page - 1] && S.doc.pages[r.page - 1].ocr && r.mode !== 'picture'));
        if (mode === 'text') S.rules.push({ kind: 'scanmode', mode: 'text' });
        convert();
      };
      pageModeBox.append(h('span', { class: 'spacer' }), h('span', { class: 'muted' }, 'All scanned pages'),
        h('button', { class: 'chip' + (asText ? ' on' : ''), title: 'The recognised text as ordinary text: small, sharp at any size, takes the reader\'s font; check it for reading mistakes', onclick: () => { if (!asText) setAll('text'); } }, 'Text'),
        h('button', { class: 'chip' + (!asText ? ' on' : ''), title: 'The words cut out of the scan: the print exactly as it is, with the recognised text hidden underneath', onclick: () => { if (asText) setAll('words'); } }, 'Word images'));
    }
    // a scan with its own text layer: read again (better), or that layer (faster)
    if (S.doc.layerPages) {
      const read = opts.scanText !== 'layer';
      pageModeBox.append(h('span', { class: 'spacer' }), h('span', { class: 'muted' }, 'Scanned text'),
        h('button', { class: 'chip' + (read ? ' on' : ''), title: 'Read the scanned pages again with text recognition: better than most text layers in scanned PDFs, but slower (a few seconds a page)', onclick: () => { if (!read) setScanText('read'); } }, 'Read again'),
        h('button', { class: 'chip' + (!read ? ' on' : ''), title: 'Use the text layer the PDF came with (JSTOR, the Internet Archive…): quick, but often with letters spread out and words split', onclick: () => { if (read) setScanText('layer'); } }, 'The PDF’s own'));
    }
  }
  function setScanText(v) {
    opts.scanText = v; localSet('ml.ws.scantext', v);
    S.doc = null;   // read the PDF again
    convert();
  }
  const left = h('div', { class: 'ws-left' },
    h('div', { class: 'ws-bar' },
      h('button', { class: 'btn quiet', title: 'Previous PDF page', onclick: () => go(S.n - 1, true) }, '‹'), pageInfo,
      h('button', { class: 'btn quiet', title: 'Next PDF page', onclick: () => go(S.n + 1, true) }, '›'),
      h('span', { class: 'spacer' }),
      modeBtn('folio', 'Show the page number', 'Click the printed page number on a left-hand page and on a right-hand page; it is looked for in the same place on every page'),
      modeBtn('drop', 'Leave out a line', 'Click a running head, a stamp ("Downloaded from …") or anything else that is not part of the text')),
    pageModeBox, hint, rulesBar, pdfScroll);

  // ---- right: the EPUB, editable
  const frame = h('iframe', { class: 'ws-frame', title: 'The EPUB' });
  const chapSel = h('select', { class: 'ws-chap', title: 'Go to a part of the book' });
  const fmt = (label, tip, fn) => h('button', { class: 'btn quiet', title: tip, onmousedown: e => e.preventDefault(), onclick: () => { fn(); markDirty(); } }, label);
  const exec = (c, v) => { const d = frame.contentDocument; if (d) { d.execCommand('styleWithCSS', false, false); d.execCommand(c, false, v); } };
  let showTextBtn = null;
  const right = h('div', { class: 'ws-right' },
    h('div', { class: 'ws-bar' }, chapSel,
      h('span', { class: 'rsep' }),
      fmt('¶', 'Paragraph', () => exec('formatBlock', 'p')), fmt('H1', 'Chapter heading', () => exec('formatBlock', 'h1')), fmt('H2', 'Section heading', () => exec('formatBlock', 'h2')),
      fmt('H3', 'Subheading', () => exec('formatBlock', 'h3')), fmt('“ ”', 'Quotation', () => exec('formatBlock', 'blockquote')), fmt('•', 'List', () => exec('insertUnorderedList')),
      fmt(h('i', null, 'I'), 'Italic (Ctrl+I)', () => exec('italic')), fmt(h('b', null, 'B'), 'Bold (Ctrl+B)', () => exec('bold')),
      h('span', { class: 'rsep' }),
      fmt('↶', 'Undo (Ctrl+Z)', () => exec('undo')), fmt('↷', 'Redo', () => exec('redo')),
      showTextBtn = h('button', { class: 'chip', hidden: true, title: 'Scanned pages: show the recognised text in place of the print, to read it through (words read with doubt are marked red); click a word to correct it', onclick: () => {
        const d = frame.contentDocument; if (!d) return;
        const on = d.body.classList.toggle('ws-showtext'); showTextBtn.classList.toggle('on', on);
      } }, 'Recognised text'),
      h('span', { class: 'spacer' }),
      h('span', { class: 'muted ws-tip' }, 'Drag a yellow page label to the word its page begins with. Click a scanned word to correct its text.')),
    styleBar(),
    frame);

  // ---- styles: alignment, font, size, spacing, small capitals, underline, colour. Kept as classes in the book
  // (align-*, font-*, size-*, space-*), so they can be changed again and the reader's own settings still apply.
  // With nothing selected a style is for the whole paragraph; with words selected, for those words.
  function styleBar() {
    const BLOCKS = 'p,h1,h2,h3,h4,h5,h6,li,blockquote,figcaption,aside,td,th,dt,dd';
    const GROUPS = { align: ['align-left', 'align-center', 'align-right', 'align-justify', 'center', 'right'], size: ['size-xs', 'size-s', 'size-l', 'size-xl'],
      font: ['font-serif', 'font-sans', 'font-mono', ...Object.keys(PE_FONTS)] };
    const OURS = [...GROUPS.align, ...GROUPS.size, ...GROUPS.font, 'space-before', 'space-after', 'indent'];
    const doc = () => frame.contentDocument;
    const range = () => { const d = doc(), sel = d && d.getSelection(); return sel && sel.rangeCount ? sel.getRangeAt(0) : null; };
    const elOf = n => n && (n.nodeType === 1 ? n : n.parentElement);
    const inBook = n => n && n.closest && n.closest('section.ws-ch');
    // the paragraphs the selection is in (the innermost: a paragraph inside a quotation, not the quotation)
    const blocks = () => {
      const r = range(); if (!r || !inBook(elOf(r.startContainer))) return [];
      if (r.collapsed) { const b = elOf(r.startContainer).closest(BLOCKS); return b ? [b] : []; }
      return [...doc().querySelectorAll('section.ws-ch :is(' + BLOCKS + ')')].filter(b => r.intersectsNode(b) && !b.querySelector(BLOCKS));
    };
    const words = () => { const r = range(); return r && !r.collapsed && inBook(elOf(r.commonAncestorContainer)) ? r : null; };
    const done = () => { markDirty(); show(); };
    // the selected words in a span of their own (through the editor's own wrapping, which copes with any selection)
    const wrap = make => {
      const d = doc(); d.execCommand('styleWithCSS', false, false); d.execCommand('fontName', false, 'ws-mark');
      const made = [];
      d.querySelectorAll('font[face="ws-mark"]').forEach(f => { const sp = make(); sp.append(...f.childNodes); f.replaceWith(sp); made.push(sp); });
      return made;
    };
    const setGroup = (group, cls) => {
      if (words()) {
        const made = wrap(() => { const sp = doc().createElement('span'); if (cls) sp.className = cls; return sp; });
        // the same kind of style inside: the new one is the one wanted
        made.forEach(sp => sp.querySelectorAll('span').forEach(x => { if (x.classList.contains('ow') || x.classList.contains('pagenum')) return; x.classList.remove(...GROUPS[group]); if (!x.className) x.replaceWith(...x.childNodes); }));
        made.forEach(sp => { if (!sp.className) sp.replaceWith(...sp.childNodes); });
      } else blocks().forEach(b => { b.classList.remove(...GROUPS[group]); if (cls) b.classList.add(cls); if (!b.className) b.removeAttribute('class'); });
      done();
    };
    const align = (cls, tip, lines) => h('button', { class: 'btn quiet ws-al', 'data-cls': cls, title: tip, onmousedown: e => e.preventDefault(),
      onclick: () => { blocks().forEach(b => { b.classList.remove(...GROUPS.align); if (cls !== 'align-left' || getComputedStyle(b).textAlign !== 'left') b.classList.add(cls); }); done(); } },
      svgIcon(lines));
    const svgIcon = lines => { const ns = 'http://www.w3.org/2000/svg', sv = document.createElementNS(ns, 'svg'); sv.setAttribute('viewBox', '0 0 16 14'); sv.setAttribute('width', '16'); sv.setAttribute('height', '14');
      lines.forEach(([x0, x1], k) => { const l = document.createElementNS(ns, 'line'); Object.entries({ x1: x0, x2: x1, y1: 2 + k * 3.3, y2: 2 + k * 3.3, stroke: 'currentColor', 'stroke-width': 1.6 }).forEach(([a, v]) => l.setAttribute(a, v)); sv.append(l); }); return sv; };
    const fontSel = h('select', { class: 'ws-sel', title: 'Font: for the selected words, or the whole paragraph. The three last are put into the EPUB, so they look the same in any reader', onchange: () => { setGroup('font', fontSel.value); } },
      h('option', { value: '' }, 'Book’s font'), h('option', { value: 'font-serif' }, 'Serif'), h('option', { value: 'font-sans' }, 'Sans serif'), h('option', { value: 'font-mono' }, 'Monospace'),
      ...Object.entries(PE_FONTS).map(([c, f]) => h('option', { value: c }, f.family + ' ◆')));
    const sizeSel = h('select', { class: 'ws-sel', title: 'Size: for the selected words, or the whole paragraph', onchange: () => { setGroup('size', sizeSel.value); } },
      ...[['size-xs', 'Smallest'], ['size-s', 'Small'], ['', 'Normal size'], ['size-l', 'Large'], ['size-xl', 'Largest']].map(([v, t]) => h('option', { value: v }, t)));
    const toggle = (cls, label, tip) => h('button', { class: 'chip ws-sp', 'data-cls': cls, title: tip, onmousedown: e => e.preventDefault(),
      onclick: () => { const bs = blocks(); const on = bs.length && bs.every(b => b.classList.contains(cls)); bs.forEach(b => b.classList.toggle(cls, !on)); done(); } }, label);
    const indentBtn = h('button', { class: 'chip', title: 'Indent the first line of the paragraph, or not', onmousedown: e => e.preventDefault(),
      onclick: () => { blocks().filter(b => b.tagName === 'P').forEach(b => { const ind = parseFloat(getComputedStyle(b).textIndent) > 0; b.classList.remove('indent', 'noindent'); b.classList.add(ind ? 'noindent' : 'indent'); }); done(); } }, 'Indent');
    const scBtn = h('button', { class: 'btn quiet', title: 'Small capitals (the selected words)', onmousedown: e => e.preventDefault(), onclick: () => {
      const r = words(); if (!r) return;
      const inSc = elOf(r.commonAncestorContainer).closest('span.smallcaps');
      if (inSc) inSc.replaceWith(...inSc.childNodes); else wrap(() => { const sp = doc().createElement('span'); sp.className = 'smallcaps'; return sp; });
      done(); } }, h('span', { style: 'font-variant: small-caps' }, 'Sc'));
    const uBtn = h('button', { class: 'btn quiet', title: 'Underline (Ctrl+U)', onmousedown: e => e.preventDefault(), onclick: () => { exec('underline'); done(); } }, h('u', null, 'U'));
    const colour = h('input', { type: 'color', class: 'ws-colour', value: '#8a1c1c', title: 'Colour of the selected words' });
    let colourRange = null;
    colour.addEventListener('pointerdown', () => { const r = words(); colourRange = r ? r.cloneRange() : null; });
    colour.addEventListener('change', () => {
      if (!colourRange) return;
      const sel = doc().getSelection(); sel.removeAllRanges(); sel.addRange(colourRange);
      wrap(() => { const sp = doc().createElement('span'); sp.className = 'tc'; sp.style.color = colour.value; return sp; });
      colourRange = null; done();
    });
    const clearBtn = h('button', { class: 'btn quiet', title: 'Take away the styles given here (alignment, font, size, spacing, small capitals, underline, colour) from the selected words, or the whole paragraph', onmousedown: e => e.preventDefault(), onclick: () => {
      const r = words(), bs = blocks();
      const spans = r ? [...doc().querySelectorAll('section.ws-ch span, section.ws-ch u')].filter(x => r.intersectsNode(x)) : bs.flatMap(b => [...b.querySelectorAll('span, u')]);
      spans.forEach(x => {
        if (x.classList.contains('ow') || x.classList.contains('owj') || x.classList.contains('pagenum') || x.classList.contains('dropcap')) return;
        if (x.tagName === 'U' || x.classList.contains('tc') || x.classList.contains('smallcaps')) { x.replaceWith(...x.childNodes); return; }
        x.classList.remove(...OURS); if (!x.className) x.replaceWith(...x.childNodes);
      });
      if (!r) bs.forEach(b => { b.classList.remove(...OURS); if (!b.className) b.removeAttribute('class'); });
      done(); } }, 'Clear style');
    // the bar shows the style where the caret is
    function show() {
      const r = range(); const at = r && elOf(r.startContainer); if (!at || !inBook(at)) return;
      const find = list => { for (let e = at; e && !e.matches('section.ws-ch'); e = e.parentElement) { const c = list.find(k => e.classList.contains(k)); if (c) return c; } return ''; };
      fontSel.value = find(GROUPS.font); sizeSel.value = find(GROUPS.size);
      const b = at.closest(BLOCKS), ta = b ? getComputedStyle(b).textAlign : '';
      bar.querySelectorAll('.ws-al').forEach(x => x.classList.toggle('on', ('align-' + (ta === 'start' ? 'left' : ta)) === x.dataset.cls));
      bar.querySelectorAll('.ws-sp').forEach(x => x.classList.toggle('on', !!b && b.classList.contains(x.dataset.cls)));
    }
    S.showStyle = show;
    const bar = h('div', { class: 'ws-bar ws-stylebar' },
      align('align-left', 'Align left', [[1, 15], [1, 10], [1, 13], [1, 8]]), align('align-center', 'Centre', [[1, 15], [4, 12], [2, 14], [5, 11]]),
      align('align-right', 'Align right', [[1, 15], [6, 15], [3, 15], [8, 15]]), align('align-justify', 'Justify', [[1, 15], [1, 15], [1, 15], [1, 9]]),
      h('span', { class: 'rsep' }), fontSel, sizeSel,
      h('span', { class: 'rsep' }), scBtn, uBtn, colour,
      h('span', { class: 'rsep' }), indentBtn, toggle('space-before', 'Space above', 'A blank line’s space above the paragraph'), toggle('space-after', 'Space below', 'A blank line’s space below the paragraph'),
      h('span', { class: 'spacer' }), clearBtn);
    return bar;
  }
  const cols = h('div', { class: 'ws-cols' }, left, right);
  main.append(top, cols);
  const fit = () => { const t = main.getBoundingClientRect().top; main.style.height = Math.max(300, window.innerHeight - t) + 'px'; };
  fit(); window.addEventListener('resize', fit);
  window.writingLeave = () => { window.removeEventListener('resize', fit); window.onbeforeunload = null; S.stop.stop = true; if (S.doc && S.doc.pdf) S.doc.pdf.destroy().catch(() => {}); (S.images || []).forEach(im => im.url && URL.revokeObjectURL(im.url)); wsState = null; };
  const markDirty = () => { S.dirty = true; window.onbeforeunload = () => 'The EPUB has changes that are not saved.'; };

  // ---- choosing the PDF
  const setSource = src => {
    S.src = src; S.doc = null; S.chapters = null; S.rules = []; S.dirty = false; window.onbeforeunload = null;
    srcName.textContent = src.lib ? `${src.name} · in “${src.title}”` : src.name;
    convertBtn.disabled = false; saveBtn.disabled = true;
    frame.srcdoc = ''; clear(overlay); clear(rulesBar); canvas.width = 0; pageInfo.textContent = '';
    convert();
  };
  const pickItem = async d => {
    clear(libHits); libQ.value = d.title;
    try {
      const fl = await api(`doc/${d.id}/files`);
      const pf = (fl.files || []).filter(x => !x.dir && x.readable && x.kind === 'PDF').sort((a, b) => b.main - a.main)[0];
      if (!pf) { toast(`“${d.title}” has no PDF.`, 4000); return; }
      setSource({ lib: true, docId: d.id, rel: pf.rel, name: pf.name, title: d.title, author: d.author || '' });
    } catch (e) { fail(e); }
  };
  libQ.addEventListener('input', () => {
    const q = libQ.value.trim().toLowerCase();
    clear(libHits);
    if (q.length < 2) return;
    const docs = (state.docs || []).filter(d => !/^(FOLDER|ZOTERO)$/i.test(d.fileType || '') && (d.title || '').toLowerCase().includes(q)).slice(0, 8);
    libHits.append(...(docs.length ? docs.map(d => h('div', { class: 'pg-hit', onclick: () => pickItem(d) }, h('b', null, d.title), h('span', { class: 'muted' }, [d.author, d.fileType].filter(Boolean).join(' · '))))
      : [h('div', { class: 'pg-hit muted' }, 'No book by that name.')]));
  });
  pick.addEventListener('change', () => { if (pick.files[0]) setSource(pick.files[0]); pick.value = ''; });
  wcDropTarget = fs => { const f = fs.find(x => /\.pdf$/i.test(x.name)); if (f) setSource(f); else toast('Drop a PDF.'); };
  const leaveDrop = window.writingLeave; window.writingLeave = () => { wcDropTarget = null; leaveDrop(); };

  // ---- converting, and converting again with what was taught
  async function convert() {
    if (!S.src) return;
    if (S.dirty && !confirm('Convert again? The changes you made in the EPUB will be lost.')) return;
    convertBtn.disabled = true; saveBtn.disabled = true;
    try {
      if (!S.doc) {
        status.textContent = S.src.lib ? 'Fetching the PDF…' : 'Reading the PDF…';
        let data;
        if (S.src.lib) {
          const r = await fetch(`/api/doc/${S.src.docId}/files?rel=${encodeURIComponent(S.src.rel)}`, { credentials: 'same-origin' });
          if (!r.ok) throw new Error(`Could not fetch “${S.src.name}” from the tablet (${r.status}).`);
          data = await r.arrayBuffer();
        } else data = await S.src.arrayBuffer();
        S.stop = { stop: false };
        S.doc = await peReadPdf(data, Object.assign({ stop: S.stop }, opts), m => { status.textContent = m; });
      }
      status.textContent = 'Finding paragraphs, headings and notes…';
      await new Promise(r => setTimeout(r, 0));
      peAnalyse(S.doc, opts, S.rules);
      S.st = peBlocks(S.doc);
      S.chapters = peChapters(S.doc, S.st, opts);
      (S.images || []).forEach(im => im.url && URL.revokeObjectURL(im.url));
      S.images = await peImages(S.doc, S.st, m => { status.textContent = m; });
      S.images.forEach(im => { im.url = URL.createObjectURL(im.blob); });
      S.dirty = false; window.onbeforeunload = null;
      const pages = S.chapters.reduce((n, c) => n + c.pageList.length, 0);
      status.textContent = `${S.chapters.length} ${S.chapters.length === 1 ? 'part' : 'parts'} · ${pages} printed pages · numbers ${S.doc.source}`;
      drawEditor(); drawRules(); go(Math.min(S.n, S.doc.pages.length), false);
      saveBtn.disabled = false;
    } catch (e) { console.error(e); status.textContent = e.message || String(e); }
    convertBtn.disabled = false;
    convertBtn.textContent = 'Convert again';
  }

  // ---- the EPUB side
  function drawEditor() {
    const imgUrl = new Map((S.images || []).map(im => [im.name, im.url]));
    const body = S.chapters.map((c, i) => `<section class="ws-ch" data-ch="${i}" contenteditable="true" spellcheck="false">${c.html}</section>`).join('');
    const scanCss = peScanCss(S.images || [], im => im.url);
    frame.srcdoc = `<!doctype html><html lang="${peLanguage(S.doc)}"><head><meta charset="utf-8"><style>${WC_CSS}${PE_CSS}${peFontFaces('fonts/', Object.keys(PE_FONTS))}${WS_CSS}${scanCss}</style></head><body>${body}</body></html>`;
    clear(chapSel).append(...S.chapters.map((c, i) => h('option', { value: i }, (c.title || `Part ${i + 1}`) + (c.pageList.length ? ` (p. ${c.pageList[0][0]})` : ''))));
    frame.onload = () => {
      const d = frame.contentDocument; if (!d) return;
      d.querySelectorAll('img').forEach(im => { const n = (im.getAttribute('src') || '').split('/').pop(); if (imgUrl.has(n)) { im.setAttribute('data-src', im.getAttribute('src')); im.src = imgUrl.get(n); } });
      d.querySelectorAll('.pagenum').forEach(m => { m.setAttribute('contenteditable', 'false'); m.setAttribute('draggable', 'true'); });
      const scanned = d.querySelectorAll('span.ow');
      scanned.forEach(x => x.setAttribute('contenteditable', 'false'));   // a scanned word is a picture: it can be deleted or moved, not typed into
      showTextBtn.hidden = !scanned.length; showTextBtn.classList.remove('on');
      // a scanned word clicked: its recognised text, to correct (what search, selection and notes see)
      d.addEventListener('click', e => {
        const w = e.target.closest && e.target.closest('span.ow'); if (!w) return;
        e.preventDefault(); e.stopPropagation();
        fixWord(w);
      }, true);
      d.querySelectorAll('section.endnotes, aside.note a.note-label').forEach(x => x.setAttribute('contenteditable', 'false'));
      let dragged = null;
      d.addEventListener('dragstart', e => { const m = e.target.closest && e.target.closest('.pagenum'); if (!m) { dragged = null; return; } dragged = m; e.dataTransfer.effectAllowed = 'move'; e.dataTransfer.setData('text/plain', ''); });
      d.addEventListener('dragover', e => { if (dragged) { e.preventDefault(); e.dataTransfer.dropEffect = 'move'; } });
      d.addEventListener('drop', e => {
        if (!dragged) return;
        e.preventDefault();
        let r = null;
        if (d.caretRangeFromPoint) r = d.caretRangeFromPoint(e.clientX, e.clientY);
        else if (d.caretPositionFromPoint) { const p = d.caretPositionFromPoint(e.clientX, e.clientY); if (p) { r = d.createRange(); r.setStart(p.offsetNode, p.offset); } }
        if (!r || !r.startContainer.parentElement || !r.startContainer.parentElement.closest('section.ws-ch') || r.startContainer.parentElement.closest('.pagenum')) { dragged = null; return; }
        // to the start of the word dropped on
        const n = r.startContainer;
        if (n.nodeType === 3) { let o = r.startOffset; while (o > 0 && /[\p{L}\p{N}]/u.test(n.nodeValue[o - 1])) o--; r.setStart(n, o); }
        r.collapse(true);
        r.insertNode(dragged);
        dragged.setAttribute('data-hand', '1');
        dragged = null; markDirty(); follow();
      });
      d.addEventListener('dragend', () => { dragged = null; });
      d.addEventListener('input', markDirty);
      d.addEventListener('selectionchange', () => { clearTimeout(followT); followT = setTimeout(() => { follow(true); if (S.showStyle) S.showStyle(); }, 120); });
      frame.contentWindow.addEventListener('scroll', () => { if (Date.now() < quietUntil) return; clearTimeout(followT); followT = setTimeout(() => follow(false), 150); }, { passive: true });
      d.addEventListener('keydown', e => { if (e.key === 'Escape' && S.mode !== 'read') setMode('read'); });
      showHere();
    };
  }
  /** The recognised text of a scanned word, corrected beside its picture. */
  function fixWord(w) {
    document.querySelectorAll('.ws-fix').forEach(x => x.remove());
    const fr = frame.getBoundingClientRect(), r = w.getBoundingClientRect();
    const pic = w.cloneNode(true); pic.removeAttribute('contenteditable'); pic.className = pic.className.replace(/\b(lc|ws-fixed)\b/g, '');
    const fontPx = parseFloat(frame.contentWindow.getComputedStyle(w).fontSize) || 17;
    const picBox = h('div', { class: 'ws-fixpic' }); picBox.style.fontSize = (fontPx * 1.6) + 'px';
    const style = frame.contentDocument.querySelector('style'); if (style) picBox.append(h('style', null, [...style.sheet.cssRules].filter(x => /^\.sc\d+|^span\.ow\b/.test(x.selectorText || '')).map(x => x.cssText).join('\n')));
    picBox.append(pic);
    const inp = h('input', { value: w.textContent, spellcheck: 'false' });
    const done = ok => {
      if (ok && inp.value.trim() && inp.value !== w.textContent) { w.textContent = inp.value.trim(); w.classList.remove('lc'); w.classList.add('ws-fixed'); markDirty(); }
      box.remove(); frame.contentWindow.focus();
    };
    inp.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); done(true); } else if (e.key === 'Escape') done(false); });
    const box = h('div', { class: 'ws-fix ws-pop' }, h('div', { class: 'muted' }, 'The word as printed, and as read:'), picBox, inp,
      h('div', { class: 'row', style: { gap: '6px' } }, h('button', { class: 'btn fill', onclick: () => done(true) }, 'Correct'), h('button', { class: 'btn quiet', onclick: () => done(false) }, 'Cancel')));
    Object.assign(box.style, { position: 'fixed', left: Math.max(8, Math.min(window.innerWidth - 300, fr.left + r.left - 20)) + 'px', top: Math.min(window.innerHeight - 200, fr.top + r.bottom + 8) + 'px' });
    document.body.append(box);
    inp.focus(); inp.select();
  }
  chapSel.addEventListener('change', () => {
    const d = frame.contentDocument; const sec = d && d.querySelector(`section.ws-ch[data-ch="${chapSel.value}"]`);
    if (sec) { quietUntil = Date.now() + 400; sec.scrollIntoView({ block: 'start' }); setTimeout(() => follow(false), 420); }
  });
  let followT = 0, quietUntil = 0;
  /** The PDF follows the EPUB: the page at the caret, or at the top of the view. */
  function follow(atCaret) {
    const d = frame.contentDocument; if (!d || !S.doc) return;
    const marks = [...d.querySelectorAll('.pagenum[data-pdf]')];
    if (!marks.length) return;
    let m = null;
    const sel = d.getSelection();
    if (atCaret && sel && sel.rangeCount && d.activeElement && d.activeElement.closest && d.activeElement.closest('section.ws-ch')) {
      const node = sel.getRangeAt(0).startContainer;
      for (const x of marks) { if (x === node || (x.compareDocumentPosition(node) & Node.DOCUMENT_POSITION_FOLLOWING)) m = x; else break; }
    } else {
      for (const x of marks) { if (x.getBoundingClientRect().top <= 60) m = x; else break; }
    }
    m = m || marks[0];
    const n = +m.getAttribute('data-pdf');
    // the section the reader is in, for the chapter list
    const sec = m.closest('section.ws-ch'); if (sec) chapSel.value = sec.getAttribute('data-ch');
    if (n && n !== S.n) go(n, false);
  }
  /** The EPUB follows the PDF: the label of the page shown is marked, and scrolled to when asked. */
  function showHere(scroll) {
    const d = frame.contentDocument; if (!d) return;
    d.querySelectorAll('.pagenum.ws-here').forEach(x => x.classList.remove('ws-here'));
    const marks = [...d.querySelectorAll('.pagenum[data-pdf]')];
    const m = marks.find(x => +x.getAttribute('data-pdf') === S.n) || marks.filter(x => +x.getAttribute('data-pdf') < S.n).pop();
    if (!m) return;
    m.classList.add('ws-here');
    if (scroll) { quietUntil = Date.now() + 500; const r = m.getBoundingClientRect(); frame.contentWindow.scrollBy({ top: r.top - 80 }); }
  }

  // ---- the PDF side
  let drawing = 0;
  async function go(n, scrollEpub) {
    if (!S.doc) return;
    S.n = Math.max(1, Math.min(S.doc.pages.length, n));
    const pg = S.doc.pages[S.n - 1];
    pageInfo.textContent = `PDF page ${S.n} of ${S.doc.pages.length}` + (pg.label ? ` · printed ${pg.label}` : '');
    drawPageMode();
    showHere(scrollEpub);
    const mine = ++drawing;
    const page = await S.doc.pdf.getPage(S.n); if (mine !== drawing) return;
    const vp0 = page.getViewport({ scale: 1 }), dpr = window.devicePixelRatio || 1;
    const scale = Math.max(0.3, Math.min((pdfScroll.clientWidth - 28) / vp0.width, (pdfScroll.clientHeight - 28) / vp0.height));   // the whole page in view
    const vp = page.getViewport({ scale: scale * dpr });
    const cv = document.createElement('canvas'); cv.width = Math.round(vp.width); cv.height = Math.round(vp.height);
    const g = cv.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, cv.width, cv.height);
    await page.render({ canvasContext: g, viewport: vp }).promise;
    if (mine !== drawing) return;
    canvas.width = cv.width; canvas.height = cv.height; canvas.getContext('2d').drawImage(cv, 0, 0);
    canvas.style.width = Math.round(vp.width / dpr) + 'px'; canvas.style.height = Math.round(vp.height / dpr) + 'px';
    pageBox.style.width = canvas.style.width; pageBox.style.height = canvas.style.height;
    drawLines(scale);
  }
  /** The page's lines over the picture: those left out are marked, and when teaching each can be clicked. */
  function drawLines(scale) {
    clear(overlay);
    overlay.classList.toggle('teach', S.mode !== 'read');
    const pg = S.doc.pages[S.n - 1];
    for (const ln of pg.lines) {
      const out = !pg.body.includes(ln);
      if (S.mode === 'read' && !out) continue;
      const box = h('div', { class: 'ws-line' + (out ? ' out' : '') + (ln.taught ? ' taught' : ''), title: out ? (ln.taught === 'folio' ? 'The page number (left out of the text)' : 'Left out of the text') : '' });
      Object.assign(box.style, { left: (ln.x0 - 2) * scale + 'px', top: (ln.y - ln.size * 0.95) * scale + 'px', width: (ln.x1 - ln.x0 + 4) * scale + 'px', height: ln.size * 1.25 * scale + 'px' });
      if (S.mode !== 'read') box.addEventListener('click', e => { e.stopPropagation(); teach(ln, e, scale); });
      overlay.append(box);
    }
  }
  function setMode(m) {
    S.mode = m;
    Object.entries(modeBtns).forEach(([k, b]) => b.classList.toggle('on', k === m));
    hint.textContent = m === 'folio' ? 'Click the printed page number on this page. Then do the same on a page facing it (left-hand and right-hand pages are learnt apart).'
      : m === 'drop' ? 'Click a line that is not part of the text: a running head, the author’s name, “Downloaded from …”. Lines like it in the same place are left out.' : '';
    hint.hidden = !hint.textContent;
    if (S.doc) go(S.n, false);
  }
  function teach(ln, e, scale) {
    const pg = S.doc.pages[S.n - 1];
    if (S.mode === 'folio') {
      const rect = overlay.getBoundingClientRect(), x = (e.clientX - rect.left) / scale;
      const nums = ln.items.filter(it => PE_FOLIO.test(it.s.trim()));
      const it = nums.sort((a, b) => Math.abs(a.x + a.w / 2 - x) - Math.abs(b.x + b.w / 2 - x))[0];
      if (!it) { toast('Click the page number itself.'); return; }
      S.rules = S.rules.filter(r => !(r.kind === 'folio' && r.parity === pg.n % 2));
      S.rules.push({ kind: 'folio', parity: pg.n % 2, x: it.x + it.w / 2, y: it.y, size: it.size, page: pg.n, num: it.s.trim() });
      convert();
      return;
    }
    // leaving a line out: on every page, or on this one
    const pop = h('div', { class: 'ws-pop' },
      h('div', { class: 'muted' }, '“' + ln.text.slice(0, 70) + (ln.text.length > 70 ? '…' : '') + '”'),
      h('button', { class: 'btn fill', onclick: () => add('book') }, 'Leave out lines like this on every page'),
      h('button', { class: 'btn', onclick: () => add('page') }, 'Only on this page'),
      h('button', { class: 'btn quiet', onclick: () => pop.remove() }, 'Cancel'));
    const add = scope => { pop.remove(); S.rules.push({ kind: 'drop', scope, page: pg.n, x0: ln.x0, x1: ln.x1, y: ln.y, size: ln.size, text: ln.text }); convert(); };
    const rect = pdfScroll.getBoundingClientRect();
    Object.assign(pop.style, { left: Math.max(4, Math.min(e.clientX - rect.left, rect.width - 300)) + 'px', top: Math.max(4, e.clientY - rect.top + pdfScroll.scrollTop + 14) + 'px' });
    pdfScroll.querySelectorAll('.ws-pop').forEach(x => x.remove());
    pdfScroll.append(pop);
  }
  function drawRules() {
    clear(rulesBar);
    S.rules.forEach((r, i) => rulesBar.append(h('span', { class: 'chip on ws-rule' },
      r.kind === 'folio' ? `Page number on ${r.parity ? 'odd' : 'even'} PDF pages (shown on p. ${r.num})`
        : r.kind === 'scanmode' ? `Scanned pages as ${r.mode === 'text' ? 'text' : 'word images'}`
        : r.kind === 'pagemode' ? `PDF page ${r.page} as ${{ text: 'text', words: 'word images', picture: 'a picture' }[r.mode]}`
        : `Left out: “${r.text.slice(0, 40)}${r.text.length > 40 ? '…' : ''}”${r.scope === 'page' ? ` on PDF page ${r.page}` : ''}`,
      h('button', { title: 'Take this back', onclick: () => { S.rules.splice(i, 1); convert(); } }, '×'))));
    rulesBar.hidden = !S.rules.length;
  }
  window.addEventListener('keydown', function keys(e) {
    if (wsState !== S) { window.removeEventListener('keydown', keys); return; }
    if (e.target.closest && e.target.closest('input, textarea, select, [contenteditable="true"]')) return;
    if (e.key === 'ArrowRight' || e.key === 'PageDown') { e.preventDefault(); go(S.n + 1, true); }
    else if (e.key === 'ArrowLeft' || e.key === 'PageUp') { e.preventDefault(); go(S.n - 1, true); }
    else if (e.key === 'Escape' && S.mode !== 'read') setMode('read');
  });

  // ---- saving
  function drawSave() {
    const chip = (label, on, fn, tip) => h('button', { class: 'chip' + (on() ? ' on' : ''), title: tip || null, onclick: () => { fn(); drawSave(); } }, label);
    clear(savePop).append(
      S.src && S.src.lib
        ? h('div', null, 'Added to “' + S.src.title + '” beside the PDF, as another edition.')
        : chip('Add to the library, with the PDF', () => opts.toLibrary, () => { opts.toLibrary = !opts.toLibrary; }),
      h('div', { class: 'row', style: { gap: '6px', flexWrap: 'wrap' } },
        (S.src && S.src.lib) || opts.toLibrary ? chip('Make it the main file', () => opts.makeMain, () => { opts.makeMain = !opts.makeMain; }, 'The book then opens in the EPUB. You can also do this later in the book’s files.') : null,
        chip('Show page numbers in the text', () => opts.showPages, () => { opts.showPages = !opts.showPages; localSet('ml.pg.show', opts.showPages ? '1' : '0'); }, 'Off: the markers are invisible in other readers; this app’s reader shows the printed pages as you choose'),
        chip('Download it too', () => opts.download, () => { opts.download = !opts.download; localSet('ml.wc.dl', opts.download ? '1' : '0'); })),
      h('button', { class: 'btn fill', onclick: () => { savePop.hidden = true; save(); } }, 'Save'));
  }
  /** The edited book back into chapters: its text, headings, and page markers in their new places. */
  function collect() {
    const d = frame.contentDocument;
    return [...d.querySelectorAll('section.ws-ch')].map((sec, i) => {
      const c = sec.cloneNode(true);
      c.querySelectorAll('.pagenum').forEach(m => { m.removeAttribute('contenteditable'); m.removeAttribute('draggable'); m.removeAttribute('data-hand'); m.classList.remove('ws-here'); m.textContent = (opts.label || '') + (m.getAttribute('data-page') || ''); });
      c.querySelectorAll('[contenteditable]').forEach(x => x.removeAttribute('contenteditable'));
      c.querySelectorAll('span.ow.lc, span.ow.ws-fixed').forEach(x => x.classList.remove('lc', 'ws-fixed'));
      c.querySelectorAll('img[data-src]').forEach(im => { im.setAttribute('src', im.getAttribute('data-src')); im.removeAttribute('data-src'); });
      const swap = (sel, tag) => c.querySelectorAll(sel).forEach(x => { const y = d.createElement(tag); y.append(...x.childNodes); x.replaceWith(y); });
      swap('i', 'em'); swap('b', 'strong');
      c.querySelectorAll('span[style]:not([class]):not([id]), font').forEach(x => x.replaceWith(...x.childNodes));   // what the editor put in, not the book's own spans (page markers…)
      c.querySelectorAll('[style]:not(span.ow):not(span.tc):not(figure.decoration img)').forEach(x => x.removeAttribute('style'));
      c.querySelectorAll('span.tc').forEach(x => { const col = x.style.color; x.removeAttribute('style'); if (col) x.style.color = col; else x.replaceWith(...x.childNodes); });   // a colour, and nothing else
      // headings: ids for the contents, and the part's title
      let k = 0;
      c.querySelectorAll('h1, h2').forEach(x => { if (!x.id) { while (c.querySelector('#hw' + i + '-' + (++k))) {} x.id = 'hw' + i + '-' + k; } });
      const toc = [...c.querySelectorAll('h1, h2')].map(x => [+x.tagName[1], x.textContent.replace(/\s+/g, ' ').trim(), x.id]).filter(t => t[1]);
      const h1 = toc.find(t => t[0] === 1);
      const pageList = [...c.querySelectorAll('.pagenum')].map(m => [m.getAttribute('data-page'), m.id, +m.getAttribute('data-pdf') || null]);
      const old = S.chapters[i] || {};
      return Object.assign({}, old, { html: c.innerHTML, toc, pageList, title: (h1 && h1[1]) || old.title || (toc[0] && toc[0][1]) || '' });
    });
  }
  S.collect = () => collect();
  async function save() {
    saveBtn.disabled = true;
    const say = m => { status.textContent = m; };
    try {
      const chapters = collect();
      const src = S.src;
      const fallback = src.lib ? src.title : src.name.replace(/\.pdf$/i, '');
      const meta = peMeta(S.doc, fallback, src.lib ? src.author : '');
      if (src.lib && src.title) meta.title = src.title;
      const made = await peWrite({ doc: S.doc, st: S.st, chapters, images: S.images }, meta, opts, say);
      made.source = S.doc.source;
      const file = new File([made.blob], src.name.replace(/\.pdf$/i, '') + '.epub', { type: 'application/epub+zip' });
      if (opts.download) { const a = h('a', { href: URL.createObjectURL(file), download: file.name }); document.body.append(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(a.href), 60000); }
      let msg = `Made “${file.name}” (${made.pages.length} printed pages)`;
      if (src.lib) {
        const r = await peSaveToBook(src.docId, file, made, src, opts, say);
        msg = `Added “${r.added.name}” to “${src.title}”` + (opts.makeMain ? ', now its main file' : ' as another edition') + (r.mapKept ? '' : ' (the book’s page map, made from another PDF, is kept)');
      } else if (opts.toLibrary) {
        say('Adding the PDF to the library…');
        const r = await fetch(`/api/upload?name=${encodeURIComponent(src.name)}&category=BOOK`, { method: 'POST', credentials: 'same-origin', headers: { 'X-Marginalia': '1', 'Content-Type': 'application/octet-stream' }, body: src });
        if (r.status === 401) { showLogin(); throw new Error('Please sign in.'); }
        let dd = {}; try { dd = await r.json(); } catch (_) {}
        if (!r.ok) throw new Error(dd.error || 'The tablet said ' + r.status);
        const fl = await api(`doc/${dd.id}/files`);
        const pf = (fl.files || []).find(f => f.main) || (fl.files || []).find(f => f.kind === 'PDF') || { rel: src.name, name: src.name };
        await peSaveToBook(dd.id, file, made, pf, opts, say);
        S.src = { lib: true, docId: dd.id, rel: pf.rel, name: pf.name, title: meta.title, author: (meta.authors || [])[0] || '' };
        srcName.textContent = `${S.src.name} · in “${S.src.title}”`;
        msg = `Added “${meta.title}” to the library with its PDF and EPUB`;
      }
      loadLibrary().catch(() => {});
      S.dirty = false; window.onbeforeunload = null;
      say(msg); toast(msg, 6000);
    } catch (e) { console.error(e); say('Could not save the EPUB: ' + (e.message || e)); }
    saveBtn.disabled = false;
  }

  // ---- start: a book from the address (#/workshop?doc=12), or an empty workshop
  setMode('read');
  if (!state.docs || !state.docs.length) { try { await loadLibrary(); } catch (_) {} }
  const want = params && params.get('doc');
  if (want) { const d = (state.docs || []).find(x => String(x.id) === want); if (d) pickItem(d); else { try { pickItem(await api(`doc/${want}`)); } catch (e) { fail(e); } } }
  else status.textContent = 'Choose a PDF from the library, or from this computer.';
}
