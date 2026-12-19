"""
The library window: every book on the tablet (as last seen, so also away from it), its audiobook and sync map,
and what the tray app is doing. Add an audiobook from this computer, or transcribe the one on the tablet;
the tray app does the work and sends the result when the tablet is on the same Wi-Fi.
"""
import os
import re
import socket
import sys
import threading
import time

import core
import store
import daemon
import autostart

INK, GREY, RULE, NOTICE, GREEN = "#000000", "#3f3f46", "#d4d4d8", "#fef3c7", "#15803d"


def _natural(p):
    return [int(t) if t.isdigit() else t.lower() for t in re.split(r"(\d+)", os.path.basename(p))]


def run():
    import tkinter as tk
    from tkinter import filedialog, messagebox, ttk
    import tkinter.font as tkfont
    import updater

    if not daemon.tell("wake"):  # the tray app does the work: start it if it isn't running
        import subprocess
        subprocess.Popen(core._self_command("--tray"), close_fds=True)

    info_build = updater.build_info(core.VERSION)
    root = tk.Tk()
    root.title(f"Marginalia Companion {info_build.get('version', core.VERSION)}")
    root.geometry("1120x720")
    root.minsize(860, 560)
    root.configure(bg="white")
    try:  # the window's icon: the tray icon
        import tray_icon
        ip = os.path.join(core._data_dir(), "icon.png")
        if not os.path.isfile(ip):
            os.makedirs(os.path.dirname(ip), exist_ok=True)
            tray_icon.image(None, size=128).save(ip)
        root._icon = tk.PhotoImage(file=ip)
        root.iconphoto(True, root._icon)
    except Exception:
        pass
    try:
        ttk.Style().theme_use("clam")
    except Exception:
        pass
    families = set(tkfont.families())
    base_font = tkfont.nametofont("TkDefaultFont").actual().get("family", "TkDefaultFont")
    serif = next((f for f in ("Iowan Old Style", "Palatino Linotype", "Palatino", "Georgia", "DejaVu Serif", "Times New Roman") if f in families), "Times")
    st = ttk.Style()
    st.configure(".", background="white")
    st.configure("TFrame", background="white")
    st.configure("TLabel", background="white", foreground=INK)
    st.configure("Muted.TLabel", foreground=GREY)
    st.configure("Notice.TLabel", background=NOTICE)
    st.configure("Notice.TFrame", background=NOTICE)
    st.configure("TButton", background="white", foreground=INK, bordercolor=INK, borderwidth=1.5, relief="solid", padding=(10, 5))
    st.map("TButton", background=[("active", "#f4f4f5")])
    st.configure("Fill.TButton", background=INK, foreground="white")
    st.map("Fill.TButton", background=[("active", "#27272a")])
    st.configure("Treeview", rowheight=34, background="white", fieldbackground="white", bordercolor=RULE)
    st.configure("Treeview.Heading", background="white", foreground=GREY, relief="flat")
    st.map("Treeview", background=[("selected", "#e4e4e7")], foreground=[("selected", INK)])
    st.configure("Ink.Horizontal.TProgressbar", troughcolor="#e4e4e7", background=INK, bordercolor=INK, lightcolor=INK, darkcolor=INK)

    state = {"filter": "all", "selected": None, "lib_m": -1, "rows": {}, "raise_m": store.mtime("raise.json"), "update": None}

    # --- top
    top = ttk.Frame(root, padding=(20, 14, 20, 10))
    top.pack(fill="x")
    ttk.Label(top, text="Library", font=(serif, 24, "bold")).pack(side="left")
    ttk.Button(top, text="Settings", command=lambda: open_settings()).pack(side="right")
    query = tk.StringVar()
    q = ttk.Entry(top, textvariable=query, width=36)
    q.pack(side="right", padx=10)
    ttk.Label(top, text="Find", style="Muted.TLabel").pack(side="right")
    query.trace_add("write", lambda *a: render(force=True))

    # --- notices (one at a time, most important first)
    notice = ttk.Frame(root, style="Notice.TFrame", padding=(20, 8))
    notice_text = ttk.Label(notice, text="", style="Notice.TLabel", wraplength=900, justify="left")
    notice_text.pack(side="left", fill="x", expand=True)
    notice_btn = ttk.Button(notice, text="")
    tk.Frame(root, height=1.5, bg=INK).pack(fill="x")

    body = ttk.Frame(root)
    body.pack(fill="both", expand=True)

    # --- filters
    nav = ttk.Frame(body, padding=(0, 10))
    nav.pack(side="left", fill="y")
    filter_buttons = {}
    for key, label in (("all", "All books"), ("audio", "With an audiobook"), ("need", "Needs a sync map"), ("wait", "Waiting for the tablet")):
        b = tk.Button(nav, text=label, anchor="w", relief="flat", bd=0, padx=18, pady=9, width=22, cursor="hand2",
                      command=lambda k=key: (state.update(filter=k), render(force=True)))
        b.pack(fill="x")
        filter_buttons[key] = b
    queue_btn = tk.Button(nav, text="Queue…", anchor="w", relief="flat", bd=0, padx=18, pady=9, width=22, cursor="hand2",
                          bg="white", activebackground="#f4f4f5", command=lambda: open_queue())
    tk.Frame(nav, height=1, bg=RULE).pack(fill="x", pady=8, padx=12)
    queue_btn.pack(fill="x")
    tk.Frame(body, width=1, bg=RULE).pack(side="left", fill="y")

    # --- detail pane (right)
    detail = ttk.Frame(body, padding=(20, 16), width=380)
    detail.pack(side="right", fill="y")
    detail.pack_propagate(False)
    tk.Frame(body, width=1, bg=RULE).pack(side="right", fill="y")

    # --- list
    mid = ttk.Frame(body)
    mid.pack(side="left", fill="both", expand=True)
    tree = ttk.Treeview(mid, columns=("audio", "map"), show="tree headings", selectmode="browse")
    tree.heading("#0", text="Book", anchor="w")
    tree.heading("audio", text="Audiobook", anchor="w")
    tree.heading("map", text="Sync map", anchor="w")
    tree.column("#0", width=220, minwidth=160, stretch=True)
    tree.column("audio", width=150, minwidth=110, stretch=False)
    tree.column("map", width=200, minwidth=140, stretch=False)
    sb = ttk.Scrollbar(mid, orient="vertical", command=tree.yview)
    tree.configure(yscrollcommand=sb.set)
    sb.pack(side="right", fill="y")
    tree.pack(fill="both", expand=True)
    tree.tag_configure("faint", foreground="#71717a")
    tree.bind("<<TreeviewSelect>>", lambda e: (state.update(selected=(tree.selection() or [None])[0]), render_detail()))

    # ------------------------------------------------------------------ data

    def library():
        return (store.read("library.json", {}) or {}).get("docs", [])

    def status():
        return store.read("status.json", {}) or {}

    def jobs_by_book():
        out = {}
        for j in store.jobs():
            out[j.get("uuid")] = j  # newest wins (sorted by created)
        return out

    def audio_text(d, j):
        if j and j.get("source") == "files" and j.get("state") != "done":
            return f"Added here, {len(j['files'])} file{'s' if len(j['files']) != 1 else ''}"
        return "On the tablet" if d.get("audiobook") else "None"

    def map_text(d, j):
        if j and j.get("state") not in ("done",):
            label = store.STATES.get(j.get("state"), j.get("state"))
            if j.get("state") in ("transcribing", "sending"):
                return f"{label}, {int(j.get('frac', 0) * 100)}%"
            return label
        m = d.get("map") or {}
        if m.get("exists"):
            return f"Synced, {round((m.get('coverage') or 0) * 100)}% of sentences read aloud"
        return "Not made yet" if d.get("audiobook") else "—"

    def visible(d, j):
        f = state["filter"]
        has_audio = d.get("audiobook") or (j and j.get("source") == "files")
        active = j and j.get("state") not in ("done", "error")
        needs = has_audio and not (d.get("map") or {}).get("exists")
        waiting = j and j.get("state") in ("send", "waiting", "conflict")
        ok = (f == "all" or (f == "audio" and has_audio) or (f == "need" and (needs or active)) or (f == "wait" and waiting))
        qq = query.get().strip().lower()
        return ok and (not qq or qq in (d.get("title") or "").lower() or qq in (d.get("displayAuthor") or d.get("author") or "").lower())

    # ------------------------------------------------------------------ rendering

    def render(force=False):
        docs = library()
        js = jobs_by_book()
        n = len([j for j in store.jobs() if j.get("state") not in ("done", "error")])
        queue_btn.configure(text=f"Queue ({n})…" if n else "Queue…")
        for k, b in filter_buttons.items():
            on = state["filter"] == k
            b.configure(bg=INK if on else "white", fg="white" if on else INK, activebackground="#27272a" if on else "#f4f4f5",
                        activeforeground="white" if on else INK, font=(base_font, 10, "bold" if on else "normal"))
        rows = {}
        for d in docs:
            j = js.get(d["uuid"])
            if not visible(d, j):
                continue
            who = d.get("displayAuthor") or d.get("author") or ""
            rows[d["uuid"]] = (f"{d.get('title') or '(untitled)'}" + (f"   ·   {who}" if who else ""), audio_text(d, j), map_text(d, j))
        if force or rows != state["rows"]:
            sel = state["selected"]
            existing = set(tree.get_children())
            for iid in existing - set(rows):
                tree.delete(iid)
            for i, (iid, (title, a, m)) in enumerate(rows.items()):
                if iid in existing:
                    tree.item(iid, text=title, values=(a, m))
                    tree.move(iid, "", i)
                else:
                    tree.insert("", i, iid=iid, text=title, values=(a, m))
            if sel in rows:
                tree.selection_set(sel)
            state["rows"] = rows
        render_notice(docs)
        render_detail()

    def render_notice(docs):
        s = status()
        settings = store.settings()
        msg, btn = None, None
        if not settings.get("key"):
            msg, btn = "Pair this computer with your tablet to see its library: on the tablet, Settings → Library in the browser → Pair a phone; then type the code here.", ("Pair with the tablet", open_settings)
        elif s.get("known") is False:
            msg, btn = "The tablet no longer knows this computer (it was removed there). Pair it again.", ("Pair again", open_settings)
        elif (s.get("gpu") or {}).get("busy") or ((s.get("gpu") or {}).get("msg") and not state.get("gpu_seen")):
            g = s["gpu"]
            msg = g.get("msg", "")
            if g.get("error"):
                btn = ("Try again", download_gpu)
            elif not g.get("busy"):
                btn = ("OK", lambda: (state.update(gpu_seen=True), render(True)))
        elif state["update"]:
            rel = state["update"]
            msg, btn = f"Version {rel['version']} is ready (you have {info_build.get('version', core.VERSION)}). It installs itself and starts again; your work is kept.", ("Update and restart", lambda: do_update(rel))
        elif s.get("reachable") is False:
            when = time.strftime("%H:%M", time.localtime(s.get("lastSync"))) if s.get("lastSync") else "the last time"
            msg = (f"The tablet is out of reach, so this is the library as it was at {when}. You can still add audiobooks and transcribe them. "
                   "The maps, and any audio the tablet doesn't have, are sent the next time it is on the same Wi-Fi.")
        elif state.get("gpu_offer") and not (s.get("gpu") or {}).get("done") and not state.get("gpu_asked"):
            msg, btn = "This computer has an NVIDIA graphics card. Download its support (about 1 GB, once) to transcribe many times faster.", ("Download", download_gpu)
        if msg:
            notice_text.configure(text=msg)
            if btn:
                notice_btn.configure(text=btn[0], command=btn[1], state="normal")
                notice_btn.pack(side="right", padx=(12, 0))
            else:
                notice_btn.pack_forget()
            if not notice.winfo_ismapped():
                notice.pack(fill="x", after=top)
        elif notice.winfo_ismapped():
            notice.pack_forget()

    def clear(w):
        for c in w.winfo_children():
            c.destroy()

    def render_detail():
        uuid = state["selected"]
        sig = None
        d = next((x for x in library() if x["uuid"] == uuid), None)
        j = jobs_by_book().get(uuid) if uuid else None
        ex = store.export_for(uuid) if uuid else None
        sig = (uuid, repr(d), repr(j and {k: j.get(k) for k in ("state", "frac", "msg", "files")}), status().get("reachable"),
               repr(ex and {k: ex.get(k) for k in ("state", "frac", "msg")}))
        if sig == state.get("detail_sig"):
            return
        state["detail_sig"] = sig
        clear(detail)
        if not d:
            ttk.Label(detail, text="Pick a book to add its audiobook or make its sync map.", style="Muted.TLabel", wraplength=330, justify="left").pack(anchor="w")
            s = status()
            if s.get("job"):
                ttk.Label(detail, text="Working on", style="Muted.TLabel").pack(anchor="w", pady=(24, 2))
                ttk.Label(detail, text=s["job"]["title"], font=(serif, 13, "bold"), wraplength=330).pack(anchor="w")
                pb = ttk.Progressbar(detail, style="Ink.Horizontal.TProgressbar", maximum=1000, value=int(s["job"]["frac"] * 1000))
                pb.pack(fill="x", pady=6)
                ttk.Label(detail, text=s["job"]["msg"], style="Muted.TLabel", wraplength=330).pack(anchor="w")
            return
        ttk.Label(detail, text=d.get("title") or "(untitled)", font=(serif, 17, "bold"), wraplength=330, justify="left").pack(anchor="w")
        who = d.get("displayAuthor") or d.get("author") or ""
        ttk.Label(detail, text=" · ".join(x for x in (who, d.get("fileType") or "") if x), style="Muted.TLabel", wraplength=330).pack(anchor="w", pady=(2, 12))
        has_text = bool(store.read(os.path.join("texts", d["uuid"] + ".json")))
        rows = [("Audiobook", audio_text(d, j)), ("Sync map", map_text(d, j)),
                ("Text kept here", "Yes" if has_text else "Not yet (fetched from the tablet)")]
        for k, v in rows:
            f = ttk.Frame(detail)
            f.pack(fill="x", pady=2)
            ttk.Label(f, text=k, style="Muted.TLabel", width=15).pack(side="left")
            ttk.Label(f, text=v, wraplength=220, justify="left").pack(side="left", fill="x")
        if j and j.get("state") not in ("done",):
            tk.Frame(detail, height=1, bg=RULE).pack(fill="x", pady=12)
            ttk.Label(detail, text=store.STATES.get(j["state"], j["state"]), font=(base_font, 10, "bold")).pack(anchor="w")
            if j.get("state") in ("transcribing", "matching", "sending"):
                ttk.Progressbar(detail, style="Ink.Horizontal.TProgressbar", maximum=1000, value=int(j.get("frac", 0) * 1000)).pack(fill="x", pady=6)
            if j.get("msg"):
                ttk.Label(detail, text=j["msg"], style="Muted.TLabel", wraplength=330, justify="left").pack(anchor="w")
            if j.get("source") == "files":
                ttk.Label(detail, text="\n".join(f"{i + 1}. {os.path.basename(p)}" for i, p in enumerate(j["files"][:8]))
                          + ("\n…" if len(j["files"]) > 8 else ""), style="Muted.TLabel", wraplength=330, justify="left").pack(anchor="w", pady=(8, 0))
            bar = ttk.Frame(detail)
            bar.pack(fill="x", pady=(12, 0))
            if j.get("state") == "conflict":
                ttk.Button(bar, text="Replace the tablet's audio", style="Fill.TButton", command=lambda: (j.update(replace=True, state="send"), store.save_job(j), daemon.tell("wake"), render(True))).pack(anchor="w", pady=2)
            if j.get("state") == "error":
                ttk.Button(bar, text="Try again", command=lambda: (j.update(state="queued", msg=""), store.save_job(j), daemon.tell("wake"), render(True))).pack(anchor="w", pady=2)
            if j.get("state") in ("transcribing", "matching"):
                ttk.Button(bar, text="Pause all transcribing", command=lambda: daemon.tell("pause")).pack(anchor="w", pady=2)
            if status().get("paused"):
                ttk.Button(bar, text="Resume transcribing", style="Fill.TButton", command=lambda: daemon.tell("resume")).pack(anchor="w", pady=2)
            ttk.Button(bar, text="Remove this job", command=lambda: remove_job(j)).pack(anchor="w", pady=2)
            return
        tk.Frame(detail, height=1, bg=RULE).pack(fill="x", pady=12)
        if d.get("audiobook"):
            ttk.Button(detail, text="Make the sync map from the tablet's audiobook", style="Fill.TButton",
                       command=lambda: start_tablet_job(d)).pack(anchor="w", pady=3)
        ttk.Button(detail, text="Add audiobook files from this computer…", style="TButton" if d.get("audiobook") else "Fill.TButton",
                   command=lambda: add_files(d)).pack(anchor="w", pady=3)
        if j and j.get("state") == "done" and j.get("msg"):
            ttk.Label(detail, text=j["msg"], style="Muted.TLabel", wraplength=330).pack(anchor="w", pady=(10, 0))
        render_export(d, ex)

    def render_export(d, ex):
        """The read-along EPUB (EPUB 3 Media Overlays, for Apple Books): build it here, and what became of it."""
        if (d.get("fileType") or "").upper() != "EPUB" or not (d.get("map") or {}).get("exists"):
            return
        tk.Frame(detail, height=1, bg=RULE).pack(fill="x", pady=12)
        busy = ex and ex.get("state") in ("queued", "waiting", "building", "send", "sending")
        if ex and ex.get("state") != "done" or (ex and time.time() - ex.get("updated", 0) < 3600):
            ttk.Label(detail, text="Read-along EPUB: " + store.EXPORT_STATES.get(ex["state"], ex["state"]), font=(base_font, 10, "bold"), wraplength=330, justify="left").pack(anchor="w")
            if ex.get("state") in ("building", "sending"):
                ttk.Progressbar(detail, style="Ink.Horizontal.TProgressbar", maximum=1000, value=int(ex.get("frac", 0) * 1000)).pack(fill="x", pady=6)
            if ex.get("msg"):
                ttk.Label(detail, text=ex["msg"], style="Muted.TLabel", wraplength=330, justify="left").pack(anchor="w")
            bar = ttk.Frame(detail)
            bar.pack(fill="x", pady=(8, 0))
            if ex.get("state") == "ready":
                ttk.Button(bar, text="Send back to the tablet", style="Fill.TButton", command=lambda: export_to_tablet(ex)).pack(anchor="w", pady=2)
                ttk.Button(bar, text="Save in a folder…", command=lambda: export_to_folder(ex)).pack(anchor="w", pady=2)
            if ex.get("state") in ("error", "ready", "waiting", "queued"):
                ttk.Button(bar, text="Remove", command=lambda: (store.remove_export(ex), render(True))).pack(anchor="w", pady=2)
        if not busy and not (ex and ex.get("state") == "ready"):
            ttk.Button(detail, text="Export read-along EPUB…", command=lambda: export_dialog(d)).pack(anchor="w", pady=3)
            ttk.Label(detail, text="The EPUB with the audio built in, read aloud with the text highlighted in Apple Books (iPhone, iPad, Mac) and other apps.",
                      style="Muted.TLabel", wraplength=330, justify="left").pack(anchor="w")

    def export_dialog(d):
        """Offers fixed pages (Apple Books only reads aloud fixed-layout books) and, when they apply, to upgrade an
        EPUB 2 book to EPUB 3 and to convert audio Apple Books can't play."""
        dlg = tk.Toplevel(root)
        dlg.title("Export read-along EPUB")
        dlg.configure(bg="white")
        dlg.transient(root)
        fr = ttk.Frame(dlg, padding=18)
        fr.pack(fill="both", expand=True)
        ttk.Label(fr, text="Export the EPUB with the audio built in", font=(serif, 15, "bold")).pack(anchor="w", pady=(0, 8))
        ttk.Label(fr, text="A copy of the book's EPUB with the audio and the sync inside (EPUB 3 Media Overlays), built on this computer. "
                           "Apple Books on iPhone, iPad and Mac, and other read-aloud apps, then read it aloud with each sentence highlighted. "
                           "When it is ready, you choose whether it goes back to the tablet or into a folder here.",
                  style="Muted.TLabel", wraplength=460, justify="left").pack(anchor="w")
        opts = ttk.Frame(fr)
        opts.pack(fill="x", pady=10)
        msg = ttk.Label(opts, text="Asking the tablet about the book…", style="Muted.TLabel", wraplength=460)
        msg.pack(anchor="w")
        up = tk.BooleanVar(value=True)
        conv = tk.BooleanVar(value=True)
        fixed = tk.BooleanVar(value=True)
        row = ttk.Frame(fr)
        row.pack(fill="x")
        go = ttk.Button(row, text="Build", style="Fill.TButton", state="disabled",
                        command=lambda: (store.new_export(d, up.get() or fixed.get(), conv.get(), None, fixed.get()), daemon.tell("wake"), dlg.destroy(), render(True)))
        go.pack(side="right")
        ttk.Button(row, text="Cancel", command=dlg.destroy).pack(side="right", padx=8)

        def show(info, err=None):
            if not dlg.winfo_exists():
                return
            msg.destroy()
            if err:
                ttk.Label(opts, text=err, foreground="#b91c1c", wraplength=460, justify="left").pack(anchor="w")
                return
            ttk.Checkbutton(opts, text="Fixed pages for Apple Books (it only reads aloud books with fixed pages; Readest and Thorium read either kind)",
                            variable=fixed).pack(anchor="w", pady=3)
            if info.get("needsUpgrade"):
                cb = ttk.Checkbutton(opts, text=f"Upgrade to EPUB 3 (this book is EPUB {info.get('epubVersion') or '2'}; apps only read aloud EPUB 3; fixed pages need it)", variable=up)
                cb.pack(anchor="w", pady=3)

                def lock(*_):
                    if fixed.get():
                        up.set(True)
                    cb.configure(state="disabled" if fixed.get() else "normal")
                fixed.trace_add("write", lock)
                lock()
            if info.get("unplayable"):
                ttk.Checkbutton(opts, text=f"Convert audio to M4A (Apple Books cannot play {', '.join(info['unplayable'])})", variable=conv).pack(anchor="w", pady=3)
            go.configure(state="normal")

        def fetch():
            t = core.Tablet(store.settings().get("address", core.DEFAULT_ADDRESS), store.settings().get("key"))
            t.tries = 1
            try:
                info = t.export_info(d["id"])
                root.after(0, lambda: show(info))
            except Exception as e:
                err = f"The tablet is needed to build the EPUB, and it does not answer ({e})." if isinstance(e, core.Unreachable) else str(e)
                root.after(0, lambda: show(None, err))
        threading.Thread(target=fetch, daemon=True).start()

    def export_to_tablet(ex):
        ex.update(dest="tablet", state="send", msg="Sending to the tablet…")
        store.save_export(ex)
        daemon.tell("wake")
        render(True)

    def export_to_folder(ex):
        s = store.settings()
        folder = filedialog.askdirectory(parent=root, title="Save the read-along EPUB in", initialdir=s.get("exportDir") or os.path.expanduser("~"))
        if not folder:
            return
        s["exportDir"] = folder
        store.save_settings(s)
        src = ex.get("file")
        ex.update(state="sending", msg="Saving…", frac=0.0)
        store.save_export(ex)
        render(True)

        def work():
            import shutil
            try:
                target = os.path.join(folder, os.path.basename(src))
                shutil.copyfile(src, target)
                shutil.rmtree(os.path.join(store.DIR, "exports", ex["id"]), ignore_errors=True)
                ex.update(state="done", frac=1.0, msg=f"Saved: {target}", file=None, dest="folder")
            except Exception as e:
                ex.update(state="ready", msg=f"Could not save it there ({e}). Try another folder.")
            store.save_export(ex)
            root.after(0, lambda: render(True))
        threading.Thread(target=work, daemon=True).start()

    def ask_exports():
        """A read-along EPUB that has just become ready: ask where it goes (once per EPUB while the window is open)."""
        asked = state.setdefault("asked_exports", set())
        for ex in store.exports():
            if ex.get("state") != "ready" or ex["id"] in asked:
                continue
            asked.add(ex["id"])
            dlg = tk.Toplevel(root)
            dlg.title("Read-along EPUB ready")
            dlg.configure(bg="white")
            dlg.transient(root)
            fr = ttk.Frame(dlg, padding=18)
            fr.pack(fill="both", expand=True)
            ttk.Label(fr, text="The read-along EPUB is ready", font=(serif, 15, "bold")).pack(anchor="w")
            ttk.Label(fr, text=ex.get("title") or "", wraplength=460).pack(anchor="w", pady=(4, 2))
            ttk.Label(fr, text=(ex.get("msg") or "") + f" {(ex.get('size') or 0) // 1_000_000} MB. Where should it go?", style="Muted.TLabel", wraplength=460, justify="left").pack(anchor="w", pady=(0, 12))
            row = ttk.Frame(fr)
            row.pack(fill="x")
            ttk.Button(row, text="Save in a folder…", style="Fill.TButton", command=lambda e=ex, w=dlg: (w.destroy(), export_to_folder(e))).pack(side="right")
            ttk.Button(row, text="Send back to the tablet", command=lambda e=ex, w=dlg: (w.destroy(), export_to_tablet(e))).pack(side="right", padx=8)
            ttk.Button(row, text="Later", command=dlg.destroy).pack(side="right")
            break

    # ------------------------------------------------------------------ actions

    def lang_warning(code, model):
        """A line when the chosen model's language doesn't fit the book's."""
        ml = core.MODELS[model]["lang"]
        if not code or not ml:
            return ""
        same = (ml == "no" and code in ("no", "nb", "nn")) or ml == code
        return "" if same else f"The book is in {store.LANGS.get(code, code)}, but this model listens for {store.LANGS.get(ml, ml)}: few sentences would be matched."

    def model_dialog(title, files=None, book_uuid=None):
        """Asks for the speech model (and the files' order). Returns (model, files) or None."""
        dlg = tk.Toplevel(root)
        dlg.title(title)
        dlg.configure(bg="white")
        dlg.transient(root)
        dlg.grab_set()
        fr = ttk.Frame(dlg, padding=18)
        fr.pack(fill="both", expand=True)
        ttk.Label(fr, text=title, font=(serif, 15, "bold")).pack(anchor="w", pady=(0, 10))
        lst = None
        order = list(files or [])
        if files is not None:
            ttk.Label(fr, text="The files, in reading order", style="Muted.TLabel").pack(anchor="w")
            lst = tk.Listbox(fr, height=min(12, max(4, len(order))), width=64, relief="solid", bd=1, highlightthickness=0, activestyle="none")
            lst.pack(fill="x", pady=4)
            for p in order:
                lst.insert("end", os.path.basename(p))

            def move(step):
                sel = lst.curselection()
                if not sel:
                    return
                i = sel[0]
                k = i + step
                if 0 <= k < len(order):
                    order[i], order[k] = order[k], order[i]
                    lst.delete(0, "end")
                    for p in order:
                        lst.insert("end", os.path.basename(p))
                    lst.selection_set(k)
            row = ttk.Frame(fr)
            row.pack(anchor="w", pady=(0, 10))
            ttk.Button(row, text="Up", command=lambda: move(-1)).pack(side="left")
            ttk.Button(row, text="Down", command=lambda: move(1)).pack(side="left", padx=6)
        code, lname, how = store.book_language(book_uuid) if book_uuid else (None, "Unknown", "")
        ttk.Label(fr, text=f"Language: {lname}" + (f" ({how})" if how else " (not known yet: pick the model yourself)"), style="Muted.TLabel").pack(anchor="w", pady=(0, 6))
        ttk.Label(fr, text="Speech model", style="Muted.TLabel").pack(anchor="w")
        keys = list(core.MODELS)
        s = store.settings()
        suggested = store.model_for(code) if code else (s.get("model") if s.get("model") in core.MODELS else "pc_en_exact")
        mv = tk.StringVar(value=core.MODELS[suggested]["label"])
        cb = ttk.Combobox(fr, textvariable=mv, values=[core.MODELS[k]["label"] for k in keys], state="readonly", width=52)
        cb.pack(anchor="w", pady=(2, 4))
        warn = ttk.Label(fr, text="", foreground="#b91c1c", wraplength=460, justify="left")
        warn.pack(anchor="w", pady=(0, 10))

        def check(*_):
            key = next(k for k in keys if core.MODELS[k]["label"] == mv.get())
            warn.configure(text=lang_warning(code, key))
        mv.trace_add("write", check)
        check()
        out = {}

        def ok():
            key = next(k for k in keys if core.MODELS[k]["label"] == mv.get())
            s["model"] = key
            store.save_settings(s)
            out["r"] = (key, order)
            dlg.destroy()
        row = ttk.Frame(fr)
        row.pack(fill="x")
        ttk.Button(row, text="Start", style="Fill.TButton", command=ok).pack(side="right")
        ttk.Button(row, text="Cancel", command=dlg.destroy).pack(side="right", padx=8)
        dlg.wait_window()
        return out.get("r")

    def start_tablet_job(d):
        r = model_dialog("Make the sync map", book_uuid=d["uuid"])
        if r:
            store.new_job(d, "tablet", model=r[0])
            daemon.tell("wake")
            render(True)

    def add_files(d):
        paths = filedialog.askopenfilenames(parent=root, title="The audiobook's files",
                                            filetypes=[("Audio", "*.mp3 *.m4a *.m4b *.aac *.ogg *.opus *.flac *.wav"), ("All files", "*.*")])
        if not paths:
            return
        r = model_dialog("Add the audiobook", sorted(paths, key=_natural), book_uuid=d["uuid"])
        if r:
            store.new_job(d, "files", files=r[1], model=r[0])
            daemon.tell("wake")
            render(True)

    def open_queue():
        """The queue: order, language and model of each job; the order and (before it starts) the model can change."""
        if state.get("queue_win") and state["queue_win"].winfo_exists():
            state["queue_win"].lift()
            return
        q = tk.Toplevel(root)
        state["queue_win"] = q
        q.title("Queue")
        q.configure(bg="white")
        q.geometry("900x420")
        fr = ttk.Frame(q, padding=16)
        fr.pack(fill="both", expand=True)
        ttk.Label(fr, text="Queue", font=(serif, 16, "bold")).pack(anchor="w")
        ttk.Label(fr, text="One book at a time, from the top. Change the order with Up and Down; the model can change until a book has started.",
                  style="Muted.TLabel", wraplength=820).pack(anchor="w", pady=(2, 10))
        tv = ttk.Treeview(fr, columns=("lang", "model", "state"), show="tree headings", selectmode="browse", height=9)
        tv.heading("#0", text="Book", anchor="w")
        tv.heading("lang", text="Language", anchor="w")
        tv.heading("model", text="Speech model", anchor="w")
        tv.heading("state", text="Status", anchor="w")
        tv.column("#0", width=300)
        tv.column("lang", width=150, stretch=False)
        tv.column("model", width=230, stretch=False)
        tv.column("state", width=170, stretch=False)
        tv.pack(fill="both", expand=True)
        warn = ttk.Label(fr, text="", foreground="#b91c1c", wraplength=820, justify="left")
        warn.pack(anchor="w", pady=(6, 0))
        bar = ttk.Frame(fr)
        bar.pack(fill="x", pady=(8, 0))
        keys = list(core.MODELS)
        mv = tk.StringVar()
        cb = ttk.Combobox(bar, textvariable=mv, values=[core.MODELS[k]["label"] for k in keys], state="readonly", width=44)

        def queue_jobs():
            return [j for j in store.jobs() if j.get("state") != "done"]

        def fill():
            sel = tv.selection()
            tv.delete(*tv.get_children())
            for i, j in enumerate(queue_jobs(), 1):
                code, lname, how = store.book_language(j.get("uuid") or "")
                lang = lname + (" (guessed)" if how.startswith("guessed") else "")
                label = store.STATES.get(j.get("state"), j.get("state"))
                if j.get("state") in ("transcribing", "sending"):
                    label += f", {int(j.get('frac', 0) * 100)}%"
                tv.insert("", "end", iid=j["id"], text=f"{i}.  {j.get('title')}",
                          values=(lang, core.MODELS.get(j.get("model"), {}).get("label", j.get("model")).split(" (")[0], label))
            if sel and tv.exists(sel[0]):
                tv.selection_set(sel[0])
            selected()

        def current():
            sel = tv.selection()
            return store.job(sel[0]) if sel else None

        def selected(*_):
            j = current()
            if not j:
                cb.configure(state="disabled")
                warn.configure(text="")
                return
            locked = store.started(j)
            cb.configure(state="disabled" if locked else "readonly")
            mv.set(core.MODELS.get(j.get("model"), core.MODELS["pc_en_exact"])["label"])
            code = store.book_language(j.get("uuid") or "")[0]
            w = lang_warning(code, j.get("model") or "pc_en_exact")
            warn.configure(text=("Started: the model stays as it is. " if locked else "") + w)

        def set_model(*_):
            j = current()
            if not j or store.started(j):
                return
            key = next((k for k in keys if core.MODELS[k]["label"] == mv.get()), None)
            if key and key != j.get("model"):
                j["model"] = key
                store.save_job(j)
                fill()

        def mv_job(step):
            j = current()
            if j:
                store.move(j["id"], step)
                daemon.tell("wake")
                fill()
        ttk.Button(bar, text="Up", command=lambda: mv_job(-1)).pack(side="left")
        ttk.Button(bar, text="Down", command=lambda: mv_job(1)).pack(side="left", padx=(6, 18))
        ttk.Label(bar, text="Model").pack(side="left", padx=(0, 6))
        cb.pack(side="left")
        cb.bind("<<ComboboxSelected>>", set_model)
        ttk.Button(bar, text="Remove", command=lambda: (current() and remove_job(current()), fill())).pack(side="right")
        tv.bind("<<TreeviewSelect>>", selected)

        def tick_q():
            if q.winfo_exists():
                if not cb.focus_get() == cb:
                    fill()
                q.after(3000, tick_q)
        fill()
        tick_q()

    def remove_job(j):
        if j.get("state") in ("transcribing", "matching", "sending") and not messagebox.askyesno("Remove the job", "Stop and remove this job? What is transcribed so far is lost.", parent=root):
            return
        if j.get("state") in ("transcribing", "matching", "sending"):
            daemon.tell("stop-job")
            time.sleep(0.5)
        for rel in (os.path.join("jobs", j["id"] + ".json"), os.path.join("transcripts", j["id"] + ".json"), os.path.join("maps", j["id"] + ".json")):
            store.remove(rel)
        import shutil
        shutil.rmtree(os.path.join(store.DIR, "audio", j["id"]), ignore_errors=True)  # a copy of the tablet's audiobook
        daemon.tell("wake")
        render(True)

    def open_settings():
        dlg = tk.Toplevel(root)
        dlg.title("Settings")
        dlg.configure(bg="white")
        dlg.transient(root)
        fr = ttk.Frame(dlg, padding=18)
        fr.pack(fill="both", expand=True)
        s = store.settings()
        ttk.Label(fr, text="The tablet", font=(serif, 15, "bold")).pack(anchor="w")
        ttk.Label(fr, text=("Paired with " + (s.get("tabletName") or "the tablet")) if s.get("key") else "Not paired yet.", style="Muted.TLabel").pack(anchor="w", pady=(2, 8))
        ttk.Label(fr, text="Address (as on the tablet: Settings → Library in the browser)").pack(anchor="w")
        addr = tk.StringVar(value=s.get("address", core.DEFAULT_ADDRESS))
        ttk.Entry(fr, textvariable=addr, width=44).pack(anchor="w", pady=(2, 8))
        ttk.Label(fr, text="Pairing code (on the tablet: Pair a phone)").pack(anchor="w")
        code = tk.StringVar()
        ttk.Entry(fr, textvariable=code, width=16).pack(anchor="w", pady=(2, 4))
        msg = ttk.Label(fr, text="", style="Muted.TLabel", wraplength=420)
        msg.pack(anchor="w")

        def pair():
            c = re.sub(r"[^A-Za-z0-9]", "", code.get()).upper()
            if len(c) != 8:
                msg.configure(text="The code has 8 letters and digits.")
                return
            msg.configure(text="Pairing…")

            def work():
                try:
                    t = core.Tablet(addr.get())
                    t.tries = 1
                    r = t.pair(c, f"Marginalia Companion on {socket.gethostname()}")
                    s2 = store.settings()
                    s2.update(address=t.base, key=r["key"], tabletName=r.get("tabletName", ""))
                    store.save_settings(s2)
                    daemon.tell("wake")
                    root.after(0, lambda: msg.configure(text=f"Paired with {r.get('tabletName') or 'the tablet'}. The library comes in a moment."))
                except Exception as e:
                    err = str(e)
                    root.after(0, lambda: msg.configure(text=err))
            threading.Thread(target=work, daemon=True).start()
        ttk.Button(fr, text="Pair", style="Fill.TButton", command=pair).pack(anchor="w", pady=(6, 14))
        tk.Frame(fr, height=1, bg=RULE).pack(fill="x", pady=6)
        copy_audio = tk.BooleanVar(value=s.get("copyAudio", True))

        def set_copy():
            s2 = store.settings()
            s2["copyAudio"] = copy_audio.get()
            store.save_settings(s2)
        ttk.Checkbutton(fr, text="Copy the tablet's audiobook to this computer before transcribing\n(goes on when the tablet leaves; the copy is removed once the map is sent)",
                        variable=copy_audio, command=set_copy).pack(anchor="w", pady=4)
        auto = tk.BooleanVar(value=autostart.enabled())
        ttk.Checkbutton(fr, text={"nt": "Start with Windows"}.get(os.name, "Open at login" if sys.platform == "darwin" else "Start with the computer"),
                        variable=auto, command=lambda: autostart.set_enabled(auto.get())).pack(anchor="w", pady=4)
        import nvidia
        if nvidia.card_present():
            gs = (status().get("gpu") or {})
            ttk.Label(fr, text="Graphics card: " + ("downloading its support now…" if gs.get("busy") else "support installed" if nvidia.installed() else "NVIDIA card found, support not downloaded"),
                      style="Muted.TLabel").pack(anchor="w", pady=(8, 2))
            if not nvidia.installed() and not gs.get("busy"):
                ttk.Button(fr, text="Download graphics-card support (about 1 GB, once)", command=lambda: (dlg.destroy(), download_gpu())).pack(anchor="w")
        tk.Frame(fr, height=1, bg=RULE).pack(fill="x", pady=10)
        ttk.Label(fr, text=f"Version {info_build.get('version', core.VERSION)} ({info_build.get('variant', 'source')})", style="Muted.TLabel").pack(anchor="w")

        def open_log():
            p = os.path.join(core._data_dir(), "companion.log")
            if not os.path.isfile(p):
                open(p, "a").close()
            if os.name == "nt":
                os.startfile(p)
            else:
                import subprocess
                subprocess.Popen(["open" if sys.platform == "darwin" else "xdg-open", p])
        ttk.Button(fr, text="Open the log", command=open_log).pack(anchor="w", pady=(6, 0))
        ttk.Button(fr, text="Close", command=dlg.destroy).pack(anchor="e", pady=(12, 0))

    def download_gpu():
        """The tray app downloads it (it goes on when this window is closed); its progress comes back in status.json."""
        state["gpu_offer"] = False
        state["gpu_asked"] = True
        if not daemon.tell("gpu-download"):
            notice_text.configure(text="The tray app is not running. Start Marginalia Companion again and retry.")
        render(True)

    def do_update(rel):
        variant = info_build.get("variant", "source")
        found = updater.asset_for(variant, rel["assets"]) if variant != "source" else None
        if not found:
            import webbrowser
            webbrowser.open(rel["url"])
            return
        notice_btn.configure(state="disabled")

        def work():
            try:
                new = updater.download_and_stage(found[0], found[1], lambda d, t: root.after(0, lambda: notice_text.configure(
                    text=f"Downloading version {rel['version']}… {d // 1_000_000} of {t // 1_000_000 or '?'} MB")))
                # The helper starts first and waits for this window and the tray app (which holds the app's files)
                # to close; then the tray app is asked to quit, which also closes this window.
                updater.swap_and_restart(new, [os.getpid(), status().get("pid")])
                root.after(0, lambda: notice_text.configure(text="Installing the update; the app opens again in a moment."))
                time.sleep(0.5)
                if not daemon.tell("quit"):
                    root.after(0, root.destroy)
                else:
                    root.after(4000, root.destroy)
            except Exception as e:
                err = str(e)
                root.after(0, lambda: notice_text.configure(text=f"The update could not be installed ({err}). Download it from GitHub instead."))
        threading.Thread(target=work, daemon=True).start()

    def check_updates():
        try:
            rel = updater.newer(info_build.get("version", core.VERSION))
            if rel:
                state["update"] = rel
        except Exception:
            pass
        try:
            import nvidia
            state["gpu_offer"] = nvidia.card_present() and not nvidia.installed()
        except Exception:
            pass

    def tick():
        try:
            if store.mtime("raise.json") != state["raise_m"]:
                state["raise_m"] = store.mtime("raise.json")
                root.deiconify()
                root.lift()
                root.attributes("-topmost", True)
                root.after(300, lambda: root.attributes("-topmost", False))
                root.focus_force()
            render()
            ask_exports()
        except Exception:
            import traceback
            traceback.print_exc()
        root.after(1500, tick)

    threading.Thread(target=check_updates, daemon=True).start()
    render(True)
    root.after(200, lambda: (root.lift(), root.focus_force()))
    tick()
    root.mainloop()
