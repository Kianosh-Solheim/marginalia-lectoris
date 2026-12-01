/* Marginalia Lectoris — dictation. A small microphone beside a text field: click, talk, click again.
 *
 * The browser may not use the computer's microphone on a plain-http page, so it is the TABLET that
 * listens (it is the one serving this page) and turns the speech into text with its offline Whisper.
 * The text arrives when you stop. While you talk, the bars follow the loudness the tablet hears.
 */
const dictation = { active: null };   // { key, field, ui, phase, level, seconds, gone }
const dictLang = () => (localGet('ml.dictLang', 'no') === 'en' ? 'en' : 'no');
const DICT_MIC = '<svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><path fill="currentColor" d="M12 15a3 3 0 0 0 3-3V6a3 3 0 0 0-6 0v6a3 3 0 0 0 3 3Zm5-3a5 5 0 0 1-10 0H5a7 7 0 0 0 6 6.92V22h2v-3.08A7 7 0 0 0 19 12h-2Z"/></svg>';

/**
 * Shows the text of the running dictation in its field. It is called again and again while the text
 * grows (and once more if the whole is rewritten at the end): the stretch it wrote before is replaced.
 * The text starts at the cursor when the field has been used, else at the end.
 */
function dictApply(a, said, last) {
  const f = a.field; if (!f || !f.isConnected) return;
  if (f.dictApply) return f.dictApply(a, said, last);   // the writing program's editor
  let text = String(said || '').replace(/\s+/g, ' ').trim();
  if (a.oneLine) text = text.replace(/[.。]$/, '');
  if (text === (a.shown || '') && !last) return;
  let v = f.value;
  if (a.start == null) {
    if (!text) return;
    const used = f._dictTouched, s0 = used && f.selectionStart != null ? f.selectionStart : v.length, e0 = used && f.selectionEnd != null ? f.selectionEnd : v.length;
    const before = v.slice(0, s0), after = v.slice(e0);
    a.lead = before && !/\s$/.test(before) ? ' ' : ''; a.trail = after && !/^\s/.test(after) ? ' ' : '';
    v = before + after; a.start = before.length; a.block = '';
  }
  if (text !== (a.shown || '')) {
    if (v.slice(a.start, a.start + a.block.length) === a.block) {
      const block = text ? a.lead + text + a.trail : '';
      v = v.slice(0, a.start) + block + v.slice(a.start + a.block.length); a.block = block;
    } else if (text.startsWith(a.shown || '')) {
      // You have edited what was written so far: only what is new is added, at the end.
      const more = text.slice((a.shown || '').length).trim(); if (more) v = v + (v && !/\s$/.test(v) ? ' ' : '') + more;
      a.loose = true;
    }
    a.shown = text; f.value = v; f._dictTouched = true;
    f.dispatchEvent(new Event('input', { bubbles: true }));
  }
  if (last || document.activeElement === f) { const pos = a.loose ? f.value.length : a.start + (a.block ? (a.lead + text).length : 0); try { if (last) f.focus(); f.setSelectionRange(pos, pos); } catch (_) {} }
}

/**
 * The writing program's editor as a place to dictate into: the text appears at the cursor and grows
 * while you talk. Edits elsewhere in the document meanwhile are fine; the place moves with them.
 */
function editorDictTarget(editor) {
  let from = null, to = null, block = '', lead = '', hooked = false;
  const follow = ({ transaction }) => { if (from == null || transaction.getMeta('dictation')) return; from = transaction.mapping.map(from, -1); to = transaction.mapping.map(to, 1); };
  const t = {
    get isConnected() { return !editor.isDestroyed && editor.view.dom.isConnected; },
    addEventListener() {},
    reset() { from = to = null; block = lead = ''; if (hooked) { editor.off('transaction', follow); hooked = false; } },
    dictApply(a, said, last) {
      const text = String(said || '').replace(/\s+/g, ' ').trim();
      const view = editor.view;
      if (from == null) {
        if (!text) { if (last) t.reset(); return; }
        const sel = editor.state.selection; from = sel.from; to = sel.to;
        const $f = editor.state.doc.resolve(from), $t = editor.state.doc.resolve(to);
        const before = $f.parent.textBetween(0, $f.parentOffset, '', ' '), after = $t.parent.textBetween($t.parentOffset, $t.parent.content.size, '', ' ');
        lead = before && !/\s$/.test(before) ? ' ' : '';
        t.trail = after && !/^[\s.,;:!?)\]]/.test(after) ? ' ' : '';
        if (to > from) { const tr = editor.state.tr.delete(from, to).setMeta('dictation', true); view.dispatch(tr); to = from; }
        block = ''; editor.on('transaction', follow); hooked = true;
      }
      if (text !== (a.shown || '')) {
        const now = editor.state.doc.textBetween(from, to, '\n', ' ');
        if (now === block) {
          const next = text ? lead + text + t.trail : '';
          const tr = editor.state.tr.setMeta('dictation', true);
          if (next) tr.insertText(next, from, to); else tr.delete(from, to);
          view.dispatch(tr); to = from + next.length; block = next;
        } else if (text.startsWith(a.shown || '')) {
          // You changed what was written so far: only what is new is added, after it.
          const more = text.slice((a.shown || '').length).trim();
          if (more) { const at = to; const tr = editor.state.tr.insertText(' ' + more, at).setMeta('dictation', true); view.dispatch(tr); to = at + more.length + 1; block = editor.state.doc.textBetween(from, to, '\n', ' '); }
        }
        a.shown = text;
      }
      if (last) {
        const end = Math.min(to - (block.endsWith(t.trail) ? t.trail.length : 0), editor.state.doc.content.size);
        try { editor.chain().focus().setTextSelection(end).run(); } catch (_) {}
        t.reset();
      }
    },
  };
  return t;
}

/** After a dictation: where the time went. */
function dictTiming(a, t) {
  if (!t) return;
  const sec = ms => (ms / 1000).toFixed(1) + ' s', mine = a.stopAt ? performance.now() - a.stopAt : 0;
  const parts = [`Wait after stop: ${sec(mine || t.afterStop)}`, `tablet ${sec(t.afterStop)}`, `written by ${t.service}`];
  if (t.pieces) parts.push(`${t.pieces} piece${t.pieces === 1 ? '' : 's'}, ${sec(t.pieceAvg)} each` + (t.pieceMax > t.pieceAvg * 1.5 ? ` (slowest ${sec(t.pieceMax)})` : ''));
  if (t.whole) parts.push(`the whole in one go ${sec(t.whole)}`);
  if (t.piecesFailed) parts.push('a piece failed, so the whole was written again');
  dictation.last = parts.join(' · ');
  toast(dictation.last, 9000);
}

function dictRelease() { const a = dictation.active; dictation.active = null; if (a && a.ui) a.ui.show(); if (a && a.field && a.field.reset && !a.shown) a.field.reset(); }
async function dictCancel() { try { await api('dictation/cancel', { method: 'POST', json: {} }); } catch (_) {} }

async function dictPoll() {
  const a = dictation.active; if (!a) return;
  // The field went away (the dialog was closed): give up. A redraw gets a moment to bring it back.
  if (!a.field || !a.field.isConnected) { a.gone = (a.gone || 0) + 1; if (a.gone > 6) { dictRelease(); dictCancel(); return; } } else a.gone = 0;
  let st = null;
  try { st = await api('dictation'); } catch (e) { a.fails = (a.fails || 0) + 1; if (a.fails > 8) { dictRelease(); toast('Lost contact with the tablet; the dictation was dropped.'); return; } }
  if (dictation.active !== a) return;
  if (st) {
    a.fails = 0;
    if (st.phase === 'recording') { a.phase = a.stopAt ? 'work' : 'rec'; a.level = st.level || 0; a.seconds = st.seconds || 0; if (st.text) dictApply(a, st.text, false); }
    else if (st.phase === 'transcribing') { a.phase = 'work'; a.online = !!st.writingOnline; if (st.text) dictApply(a, st.text, false); }
    else if (st.phase === 'done') { const said = st.text; dictRelease(); dictCancel(); if ((said && said.trim()) || a.shown) { dictApply(a, said, true); dictTiming(a, st.timing); } else toast('No words were heard.'); return; }
    else if (st.phase === 'error') { dictRelease(); dictCancel(); if (a.field && a.field.reset) a.field.reset(); modal((box, close) => box.append(h('h2', null, 'The dictation did not work'), h('p', null, st.error || 'Unknown fault.'), h('div', { class: 'foot' }, h('button', { class: 'btn fill', onclick: close }, 'Close')))); return; }
    else { dictRelease(); if (a.field && a.field.reset) a.field.reset(); return; }   // idle: stopped from the tablet
    if (a.ui) a.ui.show();
  }
  setTimeout(dictPoll, a.phase === 'rec' ? 180 : 150);
}

/** Asks before fetching the speech model (about 180 MB, once), then shows the download. */
function dictModelDialog(lang, already, st0) {
  modal((box, close) => {
    const name = lang === 'en' ? 'English' : 'Norwegian', line = h('p', { class: 'muted' }), bar = h('div', { class: 'dictbar' }, h('i'));
    const foot = h('div', { class: 'foot' });
    let stopped = false;
    const watch = async () => {
      if (stopped || !box.isConnected) return;
      try {
        const st = await api('dictation');
        if (st.models && st.models[lang]) { close(); toast('The speech model is on the tablet. Click the microphone to dictate.'); return; }
        if (st.phase === 'error') { line.textContent = st.error || 'The download failed.'; dictCancel(); clear(foot).append(h('button', { class: 'btn fill', onclick: close }, 'Close')); return; }
        line.textContent = `Downloading to the tablet… ${st.percent || 0}%`; bar.firstChild.style.width = (st.percent || 0) + '%';
      } catch (_) {}
      setTimeout(watch, 700);
    };
    const running = () => { clear(foot).append(h('button', { class: 'btn', onclick: () => { stopped = true; dictCancel(); close(); } }, 'Cancel the download'), h('button', { class: 'btn fill', onclick: close, title: 'The download goes on' }, 'Hide')); bar.hidden = false; watch(); };
    bar.hidden = true;
    box.append(h('h2', null, 'Download the speech model?'),
      h('p', null, `Dictation in ${name} needs a speech model on the tablet when it is written offline: about ${(st0 && st0.modelMb && st0.modelMb[lang]) || 180} MB, fetched once from huggingface.co. After that, dictation works without the internet.`), line, bar, foot);
    if (already) running();
    else foot.append(h('button', { class: 'btn', onclick: close }, 'Not now'), h('button', { class: 'btn fill', onclick: async () => { try { await api('dictation/model', { method: 'POST', json: { language: lang } }); running(); } catch (e) { fail(e); } } }, 'Download'));
  });
}

/**
 * The control for one field: a language switch (NO / EN) and the microphone.
 * [opt.oneLine]: for titles (no full stop at the end). [opt.key]: a name for the place, so that
 * a field which is redrawn while you talk (comments) still gets the text.
 */
function dictMic(field, opt = {}) {
  const lang = h('button', { type: 'button', class: 'dlang', title: 'The language you dictate in (remembered)' });
  const btn = h('button', { type: 'button', class: 'dmic' });
  const el = h('span', { class: 'dictctl' + (opt.cls ? ' ' + opt.cls : '') }, lang, btn);
  field.addEventListener('focus', () => { field._dictTouched = true; });
  const mine = () => dictation.active && dictation.active.ui === ui;
  const ui = {
    el,
    show() {
      const a = mine() ? dictation.active : null;
      lang.textContent = dictLang().toUpperCase(); lang.hidden = !!a;
      el.classList.toggle('dlive', !!a);
      btn.className = 'dmic' + (a ? (a.phase === 'work' ? ' dwork' : ' dtalk') : '');
      if (!a) { btn.innerHTML = DICT_MIC; btn.title = 'Dictate: the tablet listens and writes what you say'; return; }
      if (a.phase === 'work') { btn.innerHTML = '<span class="dspin"></span><span class="dtime">Writing…</span>'; btn.title = a.online ? 'An online service is turning what you said into text' : 'The tablet is turning what you said into text (offline; this can take a while)'; return; }
      if (!btn.querySelector('.dbars')) btn.innerHTML = '<span class="dstop"></span><span class="dbars"><i></i><i></i><i></i><i></i><i></i></span><span class="dtime"></span>';
      btn.title = 'Stop — the text is written when you stop';
      const lv = Math.max(0, Math.min(1, a.level || 0));
      btn.querySelectorAll('.dbars i').forEach((b, i) => { b.style.height = (4 + lv * 16 * (0.45 + 0.55 * Math.abs(Math.sin((a.seconds * 7 + i * 1.9 + Date.now() / 140))))) + 'px'; });
      const s = a.seconds || 0; btn.querySelector('.dtime').textContent = Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0');
    },
  };
  lang.addEventListener('click', e => { e.preventDefault(); e.stopPropagation(); localSet('ml.dictLang', dictLang() === 'en' ? 'no' : 'en'); document.querySelectorAll('.dlang').forEach(x => { x.textContent = dictLang().toUpperCase(); }); });
  btn.addEventListener('mousedown', e => e.preventDefault());   // keep the cursor where it is in the field
  btn.addEventListener('click', async e => {
    e.preventDefault(); e.stopPropagation();
    if (mine()) { if (dictation.active.phase === 'rec') { dictation.active.phase = 'work'; dictation.active.stopAt = performance.now(); ui.show(); try { await api('dictation/stop', { method: 'POST', json: {} }); } catch (er) { fail(er); } } return; }
    if (dictation.active) { toast('Another dictation is running. Stop it first.'); return; }
    const l = dictLang();
    let st; try { st = await api('dictation'); } catch (er) { return fail(er); }
    if (!st.available && !st.online) return toast('Speech recognition is not part of this build of the app.');
    if (st.phase === 'downloading') return dictModelDialog(st.language || l, true, st);
    if (!st.permission) return modal((box, close) => box.append(h('h2', null, 'The tablet has not allowed the microphone yet'), h('p', null, 'On the tablet: open a note, tap the microphone beside the title or the note, and allow the app to record sound. After that the microphone buttons here work.'), h('div', { class: 'foot' }, h('button', { class: 'btn fill', onclick: close }, 'Close'))));
    if (!st.online && (!st.models || !st.models[l])) return dictModelDialog(l, false, st);
    if (st.phase !== 'idle') await dictCancel();   // something left over from before
    try { await api('dictation/start', { method: 'POST', json: { language: l } }); } catch (er) { return fail(er); }
    dictation.active = { key: opt.key || null, field, ui, phase: 'rec', level: 0, seconds: 0, oneLine: !!opt.oneLine };
    ui.show(); dictPoll();
  });
  // A field that was redrawn while its dictation runs takes it over.
  const a = dictation.active;
  if (a && opt.key && a.key === opt.key) { a.field = field; a.ui = ui; a.gone = 0; }
  ui.show();
  return el;
}
/** The field with its microphone at the right-hand side. */
function withMic(field, opt = {}) {
  const area = field.tagName === 'TEXTAREA';
  return h('div', { class: 'dictwrap' + (area ? ' area' : '') }, field, dictMic(field, opt));
}
// Leaving the page while the tablet listens: tell it to stop listening.
window.addEventListener('pagehide', () => { if (dictation.active) { try { fetch('/api/dictation/cancel', { method: 'POST', keepalive: true, credentials: 'same-origin', headers: { 'X-Marginalia': '1', 'Content-Type': 'application/json' }, body: '{}' }); } catch (_) {} } });

/** Settings → Dictation: who writes what is said (online or the tablet itself), and the offline model. */
function dictationSettingsSection() {
  const sec = h('section', { class: 'set-group', id: 'set-voice' }, h('h2', null, 'Voice'));
  const body = h('div'); sec.append(h('h3', null, 'Dictation'), h('p', { class: 'muted', style: { fontSize: '13px' } }, 'The microphone beside a title, a note, a matrix cell or a comment. The tablet listens; the text is written when you stop.'), body);
  const save = async json => { try { draw(await api('dictation/settings', { method: 'POST', json })); toast('Saved on the tablet', 1400); } catch (e) { fail(e); } };
  const pick = (value, options, onPick) => { const s = h('select', null, options.map(([v, label]) => h('option', { value: v, selected: v === value }, label))); s.addEventListener('change', () => onPick(s.value)); return s; };
  function draw(st) {
    clear(body);
    const now = st.online ? `Right now: written online by ${st.provider}.` : st.mode === 'offline' ? 'Right now: written offline, on the tablet.'
      : !st.provider ? 'Right now: written offline — no online service has an API key yet (Gemini, OpenAI or Other under AI, or ElevenLabs below).' : !st.internet ? 'Right now: the tablet has no internet' + (st.mode === 'online' ? ', so dictation will not work.' : ', so it is written offline.') : 'Right now: written offline.';
    const sm = h('input', { value: st.speechModel || '', placeholder: 'Leave empty for the usual one', style: { maxWidth: '300px' } });
    sm.addEventListener('change', () => save({ speechModel: sm.value.trim() }));
    const el = st.elevenlabs || {}, key = h('input', { type: 'password', placeholder: el.saved ? 'Paste a new key to replace it' : 'Paste key', autocomplete: 'off', spellcheck: 'false', style: { maxWidth: '260px' } });
    const sendKey = async k => { try { let d = await api('dictation/key', { method: 'POST', json: { key: k } }); if (!k && d.service === 'ELEVENLABS') d = await api('dictation/settings', { method: 'POST', json: { service: 'ai' } }); draw(d); toast(k ? 'Key saved on the tablet' : 'Key removed', 1600); } catch (e) { fail(e); } };
    key.addEventListener('keydown', e => { if (e.key === 'Enter' && key.value.trim()) sendKey(key.value.trim()); });
    body.append(
      h('div', { class: 'set-row' }, h('div', { class: 'set-label' }, h('b', null, 'Who writes the text'), h('div', { class: 'muted' }, 'Online is quick, but the sound of what you say is sent to the service. Offline, nothing leaves the tablet.')),
        h('div', null, pick(st.mode, [['auto', 'Online when the tablet has internet, otherwise offline'], ['online', 'Always online'], ['offline', 'Always offline']], v => save({ mode: v })), h('div', { class: 'muted', style: { fontSize: '12px', marginTop: '4px' } }, now))),
      h('div', { class: 'set-row' }, h('div', { class: 'set-label' }, h('b', null, 'When the text is written (online)'), h('div', { class: 'muted' }, 'In pieces: at each pause, what you just said is sent off, so little is left to wait for when you stop. Going over the whole once more gives better punctuation across the pauses, but you wait for it after stop.')),
        h('div', null, pick(st.stream ? 'pieces' : 'end', [['pieces', 'In pieces while I talk'], ['end', 'All at once when I stop']], v => save({ stream: v === 'pieces' })),
          h('div', { style: { height: '6px' } }), pick(st.polish ? 'yes' : 'no', [['no', 'Leave the pieces as they are'], ['yes', 'Go over the whole once more after stop']], v => save({ polish: v === 'yes' })),
          dictation.last ? h('div', { class: 'muted', style: { fontSize: '12px', marginTop: '4px' } }, 'Last dictation — ' + dictation.last) : null)),
      h('div', { class: 'set-row' }, h('div', { class: 'set-label' }, h('b', null, 'Online service'), h('div', { class: 'muted' }, 'Only services with a saved API key are listed. Claude cannot write speech.')),
        pick(st.service, [['ai', `As under AI (${st.aiProvider || '—'})`], ...(st.providers || []).map(p => [p.id, p.label])], v => save({ service: v }))),
      h('div', { class: 'set-row' }, h('div', { class: 'set-label' }, h('b', null, 'Speech model at the service'), h('div', { class: 'muted' }, 'For OpenAI, Other and ElevenLabs, e.g. whisper-large-v3-turbo at Groq or scribe_v2 at ElevenLabs.')), sm),
      h('div', { class: 'set-row' }, h('div', { class: 'set-label' }, h('b', null, 'ElevenLabs API key'), h('div', { class: 'muted' }, 'For ElevenLabs speech-to-text (Scribe). Stored encrypted on the tablet and never included in backups. After saving, choose ElevenLabs under Online service.')),
        h('div', { class: 'row', style: { gap: '8px', alignItems: 'center', flexWrap: 'wrap' } }, h('span', { class: 'mono', style: { fontSize: '12px' } }, el.saved ? `Saved  ••••${el.last4 || ''}` : 'No key'), key,
          h('button', { class: 'btn fill', onclick: () => { if (key.value.trim()) sendKey(key.value.trim()); else toast('Paste a key first'); } }, 'Save'),
          el.saved ? h('button', { class: 'btn', onclick: () => confirmBox('Remove this key?', 'The ElevenLabs key is deleted from the tablet. Dictation falls back to the other services or to offline.', 'Remove', () => sendKey('')) }, 'Remove') : null)),
      h('div', { class: 'set-row' }, h('div', { class: 'set-label' }, h('b', null, 'Offline model'), h('div', { class: 'muted' }, 'Fast is several times quicker and makes more mistakes. Each model is downloaded once, when you first dictate with it.')),
        pick(st.fast ? 'fast' : 'accurate', [['accurate', 'Accurate (Small, about 180 MB)'], ['fast', 'Fast (Base, about 60 MB)']], v => save({ fast: v === 'fast' }))));
  }
  api('dictation').then(draw).catch(() => body.append(h('p', { class: 'muted' }, 'Needs a newer version of the app on the tablet.')));
  voiceLibrarySections(sec);
  return sec;
}

/**
 * Settings → Voice, the part after Dictation (as on the tablet): the offline speech models, a field to try
 * dictation in, and the read-aloud voices with a preview played here, on the computer.
 */
function voiceLibrarySections(sec) {
  const models = h('div'), voices = h('div');
  const trial = h('textarea', { rows: 2, placeholder: 'Click the microphone, speak, click again', style: { width: '100%' } });
  const samples = {};
  let timer = 0, audio = null, playing = '';
  const mb = b => b >= 1e9 ? (b / 1e9).toFixed(1) + ' GB' : Math.round(b / 1e6) + ' MB';
  const small = (t, extra) => h('div', { class: 'muted', style: Object.assign({ fontSize: '12px' }, extra || {}) }, t);
  const act = async (path, json) => { try { draw(await api('voice/' + path, { method: 'POST', json })); } catch (e) { fail(e); } };
  const stopAudio = () => { if (audio) { audio.pause(); URL.revokeObjectURL(audio.src); audio = null; } playing = ''; };
  async function preview(v, btn, d) {
    if (playing === v.id) { stopAudio(); draw(d); return; }
    stopAudio(); playing = v.id; btn.textContent = 'Preparing…'; btn.disabled = true;
    try {
      const r = await fetch('/api/voice/preview', { method: 'POST', credentials: 'same-origin', headers: { 'X-Marginalia': '1', 'Content-Type': 'application/json' }, body: JSON.stringify({ id: v.id, text: samples[v.lang].value }) });
      if (r.status === 401) { showLogin(); return; }
      if (!r.ok) { let m = 'Error ' + r.status; try { m = (await r.json()).error || m; } catch (_) {} throw new Error(m); }
      if (playing !== v.id) return;
      audio = new Audio(URL.createObjectURL(await r.blob()));
      audio.onended = () => { stopAudio(); draw(d); };
      await audio.play();
    } catch (e) { stopAudio(); fail(e); }
    draw(d);
  }
  function draw(d) {
    clearTimeout(timer);
    clear(models); clear(voices);
    const status = (x, size) => x.downloading != null ? `Downloading… ${Math.round(x.downloading * 100)}%`
      : x.installed ? `On the tablet · ${mb(x.bytes)}` : `Not downloaded · about ${size} MB${x.kokoro ? ', once for all Kokoro voices' : ''}`;
    [['no', 'Norwegian'], ['en', 'English and other languages']].forEach(([lang, name]) => {
      models.append(h('h4', null, name));
      d.models.filter(m => m.lang === lang).forEach(m => {
        const chosen = m.fast === d.fast;
        models.append(h('div', { class: 'set-row' },
          h('div', { class: 'set-label' }, h('div', null, m.label + (chosen ? '  ·  chosen for dictation' : '')),
            small(`${status(m, m.sizeMb)} · ${m.usedFor}`), m.error ? small(m.error, { color: 'var(--danger, #b91c1c)' }) : null),
          h('div', { class: 'row', style: { gap: '6px' } },
            m.downloading != null ? h('button', { class: 'btn', onclick: () => act('cancel', { id: m.id }) }, 'Cancel')
              : m.installed ? h('button', { class: 'btn', onclick: () => confirmBox('Remove this speech model?', `${m.label} is deleted from the tablet (${mb(m.bytes)}). It is downloaded again when it is next needed.`, 'Remove', () => act('remove', { id: m.id })) }, 'Remove')
              : h('button', { class: 'btn', onclick: () => act('download', { id: m.id }) }, 'Download'))));
      });
    });
    const mTotal = d.models.reduce((a, m) => a + m.bytes, 0);
    models.append(small(mTotal ? `Speech models on the tablet: ${mb(mTotal)}.` : 'No speech models on the tablet yet.', { marginTop: '6px' }));
    if (d.busy) models.append(small(d.busy));

    [['en', 'English'], ['no', 'Norwegian']].forEach(([lang, name]) => {
      voices.append(h('h4', null, name));
      d.voices.filter(v => v.lang === lang).forEach(v => {
        const radio = h('input', { type: 'radio', name: 'voice-' + lang, checked: d.chosen[lang] === v.id });
        radio.addEventListener('change', () => act('choose', { id: v.id }));
        const btns = h('div', { class: 'row', style: { gap: '6px' } });
        if (v.installed) {
          const pb = h('button', { class: 'btn' + (playing === v.id ? ' fill' : '') }, playing === v.id ? 'Stop' : '▶ Preview');
          pb.onclick = () => preview(v, pb, d);
          btns.append(pb, v.kokoro
            ? h('button', { class: 'btn', onclick: () => confirmBox('Remove Kokoro?', `All Kokoro voices are deleted from the tablet (${mb(v.bytes)}). Books set to a Kokoro voice ask for it again.`, 'Remove', () => act('remove', { id: v.id })) }, 'Remove Kokoro')
            : h('button', { class: 'btn', onclick: () => confirmBox('Remove this voice?', `${v.label} is deleted from the tablet (${mb(v.bytes)}).`, 'Remove', () => act('remove', { id: v.id })) }, 'Remove'));
        } else if (v.downloading == null) btns.append(h('button', { class: 'btn', onclick: () => act('download', { id: v.id }) }, 'Download'));
        voices.append(h('div', { class: 'set-row' },
          h('label', { class: 'set-label', style: { display: 'flex', gap: '8px', alignItems: 'flex-start' } }, radio,
            h('span', null, h('div', null, v.label), small(status(v, v.sizeMb)), v.error ? small(v.error, { color: 'var(--danger, #b91c1c)' }) : null)),
          btns));
      });
      if (!samples[lang]) { samples[lang] = h('input', { style: { width: '100%' } }); samples[lang].value = d.samples[lang]; }
      voices.append(h('div', { class: 'set-row' }, h('div', { class: 'set-label' }, h('div', null, `Preview sentence (${name})`)), samples[lang]));
    });
    const vTotal = d.voicesBytes != null ? d.voicesBytes : d.voices.reduce((a, v) => a + v.bytes, 0);
    voices.append(small((vTotal ? `Voices on the tablet: ${mb(vTotal)}. ` : 'No voices on the tablet yet. ') + `Previews play here, on this computer, at the read-aloud speed (${d.speed}x).`, { marginTop: '6px' }));

    // Downloads run on the tablet; keep the numbers fresh while one is going and the page is open.
    if ([...d.models, ...d.voices].some(x => x.downloading != null) && document.body.contains(sec))
      timer = setTimeout(() => api('voice').then(draw).catch(() => {}), 1500);
  }
  sec.append(
    h('h3', null, 'Speech models (offline)'),
    h('p', { class: 'muted', style: { fontSize: '13px' } }, 'Used when dictation or transcription runs on the tablet. A missing model is still fetched the first time it is needed; here you can fetch it ahead of time or remove it to free space.'),
    models,
    h('h3', null, 'Try dictation'),
    h('div', { class: 'set-row wide' }, withMic(trial), small('Uses the settings above, so you can compare online and offline, or Accurate and Fast. Nothing written here is saved.')),
    h('h3', null, 'Read aloud'),
    h('p', { class: 'muted', style: { fontSize: '13px' } }, 'The voices that read books aloud on the tablet. They run on the tablet, so no text leaves it. The marked voice is used for books in that language. Kokoro voices (English) sound the most natural but take more work to make: reading starts a few seconds later, and on a slow tablet there can be short pauses between passages. They share one download, so removing Kokoro removes them all. Piper voices start at once.'),
    voices,
    small('Voices: Piper (rhasspy) and Kokoro-82M (hexgrad, Apache 2.0), packaged by sherpa-onnx.', { marginTop: '4px' }));
  api('voice').then(draw).catch(() => models.append(h('p', { class: 'muted' }, 'Needs a newer version of the app on the tablet.')));
}
