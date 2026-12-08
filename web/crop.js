// The crop frame of an upload, shared by the catalog page (web/index.html) and the moderation page
// (server/admin/index.html, server/install.sh copies this file there). The head unit screen is 1920x720 (8:3):
// WallpaperCrop.pick(file) loads the picture or the video in the browser and, when its frame is not 8:3, opens a
// window with an 8:3 frame over it to move and resize. The frame is in pixels of the frame as displayed (rotation and
// EXIF orientation applied), as the server expects in crop=x,y,w,h (docs/API.md).
window.WallpaperCrop = (() => {
  const W = 1920, H = 720, RATIO = W / H, MIN_W = 160;

  const style = document.createElement('style');
  style.textContent = `
    .wpc-box { position: relative; display: inline-block; max-width: 100%; overflow: hidden; line-height: 0;
               vertical-align: top; background: #000; border-radius: 6px; }
    .wpc-box > img, .wpc-box > video { display: block; max-width: 100%; max-height: var(--wpc-max-h, 420px);
                                       width: auto; height: auto; user-select: none; -webkit-user-drag: none; }
    .wpc-frame { position: absolute; outline: 2px solid #ffc865; box-shadow: 0 0 0 9999px rgba(3, 6, 14, .7);
                 pointer-events: none; }
    .wpc-frame::before, .wpc-frame::after { content: ""; position: absolute; border: 0 dashed rgba(255, 200, 101, .45); }
    .wpc-frame::before { left: 33.33%; right: 33.33%; top: 0; bottom: 0; border-width: 0 1px; }
    .wpc-frame::after { top: 33.33%; bottom: 33.33%; left: 0; right: 0; border-width: 1px 0; }
    .wpc-edit .wpc-frame { pointer-events: auto; cursor: move; touch-action: none; }
    .wpc-h { position: absolute; width: 22px; height: 22px; background: #ffc865; border: 2px solid #1b1405;
             border-radius: 50%; touch-action: none; z-index: 1; }
    .wpc-h.nw { left: -11px; top: -11px; cursor: nwse-resize; }
    .wpc-h.ne { right: -11px; top: -11px; cursor: nesw-resize; }
    .wpc-h.sw { left: -11px; bottom: -11px; cursor: nesw-resize; }
    .wpc-h.se { right: -11px; bottom: -11px; cursor: nwse-resize; }
    dialog.wpc { border: 1px solid #22304f; border-radius: 12px; background: #121a30; color: #e6ecf8; padding: 18px 20px;
                 max-width: 96vw; font: 15px/1.45 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }
    dialog.wpc::backdrop { background: rgba(3, 6, 14, .82); }
    .wpc h2 { margin: 0 0 4px; font-size: 19px; font-weight: 650; color: #e6ecf8; text-transform: none; letter-spacing: normal; }
    .wpc p { margin: 0 0 14px; color: #8fa0c2; font-size: 13px; }
    .wpc-stage { text-align: center; --wpc-max-h: min(62vh, 620px); }
    .wpc-stage .wpc-box > img, .wpc-stage .wpc-box > video { max-width: min(1040px, 90vw); }
    .wpc-foot { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; margin-top: 14px; }
    .wpc-info { color: #8fa0c2; font-size: 13px; margin-right: auto; }
    .wpc button { border-radius: 8px; padding: 8px 16px; font: inherit; font-weight: 600; cursor: pointer; }
    .wpc .wpc-ok { background: #ffc865; color: #1b1405; border: 0; }
    .wpc .wpc-ghost { background: none; color: #e6ecf8; border: 1px solid #22304f; }
  `;
  document.head.append(style);

  const el = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; };
  const clamp = (v, lo, hi) => Math.min(Math.max(v, lo), hi);

  /** Proportions other than 8:3 (by more than 1 %) need a frame. */
  function needed(width, height) { return Math.abs(width / height - RATIO) / RATIO > 0.01; }

  /** The largest centred 8:3 frame, as the server cuts without one. */
  function centre(width, height) {
    const w = Math.min(width, height * RATIO);
    return whole({x: (width - w) / 2, y: (height - w / RATIO) / 2, w}, width, height);
  }

  /** [x, y, w, h] in whole pixels inside the frame, 8:3 within a pixel of the height (the server's tolerance). */
  function whole(f, width, height) {
    let w = Math.min(Math.round(f.w), width), h = Math.round(w / RATIO);
    if (h > height) { h = height; w = Math.min(Math.round(h * RATIO), width); }
    const x = clamp(Math.round(f.x), 0, width - w), y = clamp(Math.round(f.y), 0, height - h);
    return [x, y, w, h];
  }

  function media(type, src) {
    if (type === 'video') {
      const v = el('video'); v.muted = true; v.loop = true; v.autoplay = true; v.playsInline = true; v.preload = 'auto'; v.src = src;
      return v;
    }
    const img = el('img'); img.alt = ''; img.draggable = false; img.src = src;
    return img;
  }

  /** The media in a box with the frame [x, y, w, h] of the width x height picture drawn over it (none: no frame). */
  function framed(m, frame, width, height) {
    const box = el('div', 'wpc-box');
    box.append(m);
    if (frame) {
      const f = el('div', 'wpc-frame');
      place(f, {x: frame[0], y: frame[1], w: frame[2]}, width, height);
      box.append(f);
    }
    return box;
  }

  function place(f, r, width, height) {
    f.style.left = `${r.x * 100 / width}%`; f.style.top = `${r.y * 100 / height}%`;
    f.style.width = `${r.w * 100 / width}%`; f.style.height = `${r.w / RATIO * 100 / height}%`;
  }

  /** The picture or the video of the file as the browser shows it: {type, url, width, height, duration} or null. */
  function load(file) {
    const type = file.type.startsWith('video/') ? 'video' : 'image';
    const url = URL.createObjectURL(file);
    return new Promise((resolve) => {
      const m = media(type, url);
      const fail = () => { URL.revokeObjectURL(url); resolve(null); };
      const timer = setTimeout(fail, 15000);
      const ok = (width, height, duration) => {
        clearTimeout(timer);
        if (width && height) resolve({type, url, width, height, duration}); else fail();
      };
      if (type === 'video') {
        m.onloadedmetadata = () => ok(m.videoWidth, m.videoHeight, m.duration);
        m.onerror = () => { clearTimeout(timer); fail(); };
        m.load();
      } else {
        m.onload = () => ok(m.naturalWidth, m.naturalHeight, null);
        m.onerror = () => { clearTimeout(timer); fail(); };
      }
    });
  }

  /** The window with the frame; resolves to [x, y, w, h], or undefined when cancelled. */
  function ask(info, start) {
    const {width, height} = info;
    const maxW = Math.min(width, height * RATIO), minW = Math.min(MIN_W, maxW);
    const s = start || centre(width, height);
    const r = {x: s[0], y: s[1], w: s[2]};
    const dlg = el('dialog', 'wpc');
    const m = media(info.type, info.url);
    const box = framed(m, null, width, height);
    box.classList.add('wpc-edit');
    const frame = el('div', 'wpc-frame');
    for (const c of ['nw', 'ne', 'sw', 'se']) { const h = el('div', 'wpc-h ' + c); h.dataset.c = c; frame.append(h); }
    box.append(frame);
    const stage = el('div', 'wpc-stage'); stage.append(box);
    const infoLine = el('span', 'wpc-info');
    const reset = el('button', 'wpc-ghost', 'По центру'), cancel = el('button', 'wpc-ghost', 'Отмена'), done = el('button', 'wpc-ok', 'Готово');
    [reset, cancel, done].forEach(b => { b.type = 'button'; });
    const foot = el('div', 'wpc-foot'); foot.append(infoLine, reset, cancel, done);
    dlg.append(el('h2', '', 'Что оставить на экране'),
               el('p', '', `Экран магнитолы — ${W}×${H}, а у файла ${width}×${height}. Подвиньте рамку и потяните за угол: что внутри, то и будет заставкой.`),
               stage, foot);

    function draw() {
      place(frame, r, width, height);
      const [, , w, h] = whole(r, width, height);
      const up = W / w;
      infoLine.textContent = `кадр ${w}×${h}` + (up > 1.05 ? ` · растянется в ${up.toFixed(1).replace('.', ',')} раза` : '');
    }

    let drag = null;
    frame.addEventListener('pointerdown', (e) => {
      e.preventDefault();
      const c = e.target.dataset.c;
      drag = {c, px: e.clientX, py: e.clientY, r0: {...r}, k: width / box.getBoundingClientRect().width};
      frame.setPointerCapture(e.pointerId);
    });
    frame.addEventListener('pointermove', (e) => {
      if (!drag) return;
      const dx = (e.clientX - drag.px) * drag.k, dy = (e.clientY - drag.py) * drag.k, r0 = drag.r0;
      if (!drag.c) {
        r.x = clamp(r0.x + dx, 0, width - r0.w); r.y = clamp(r0.y + dy, 0, height - r0.w / RATIO);
      } else {
        const sx = drag.c[1] === 'e' ? 1 : -1, sy = drag.c[0] === 's' ? 1 : -1;
        const ax = sx > 0 ? r0.x : r0.x + r0.w, ay = sy > 0 ? r0.y : r0.y + r0.w / RATIO;
        const room = Math.min(sx > 0 ? width - ax : ax, (sy > 0 ? height - ay : ay) * RATIO);
        // the axis the pointer moved along more decides the new width
        const byX = r0.w + sx * dx, byY = (r0.w / RATIO + sy * dy) * RATIO;
        const w = clamp(Math.abs(byX - r0.w) >= Math.abs(byY - r0.w) ? byX : byY, minW, room);
        r.w = w; r.x = sx > 0 ? ax : ax - w; r.y = sy > 0 ? ay : ay - w / RATIO;
      }
      draw();
    });
    const stop = () => { drag = null; };
    frame.addEventListener('pointerup', stop);
    frame.addEventListener('pointercancel', stop);

    return new Promise((resolve) => {
      let result;
      reset.onclick = () => { const c = centre(width, height); r.x = c[0]; r.y = c[1]; r.w = c[2]; draw(); };
      cancel.onclick = () => dlg.close();
      done.onclick = () => { result = whole(r, width, height); dlg.close(); };
      dlg.addEventListener('close', () => { m.removeAttribute('src'); m.load?.(); dlg.remove(); resolve(result); });
      document.body.append(dlg);
      draw();
      dlg.showModal();
    });
  }

  /**
   * Loads the file and asks for the frame when it is needed. Resolves to undefined when cancelled, otherwise to
   * {crop: [x, y, w, h] or null (no frame: the picture is 8:3, or the browser cannot show it and the server cuts the
   * centre), url, type, width, height, duration (videos), shown (false when the browser cannot show the file)}.
   * start is the frame to begin with, e.g. the one chosen before.
   */
  async function pick(file, start) {
    const info = await load(file);
    if (!info) return {crop: null, shown: false};
    const out = {...info, crop: null, shown: true};
    if (!needed(info.width, info.height) || Math.min(info.width, info.height * RATIO) < MIN_W) return out;
    const crop = await ask(info, start);
    if (!crop) { URL.revokeObjectURL(info.url); return undefined; }
    return {...out, crop};
  }

  /** The chosen frame again, over the same loaded file; resolves to the new frame or undefined when cancelled. */
  function adjust(info, frame) { return ask(info, frame); }

  return {needed, centre, framed, media, pick, adjust, RATIO};
})();
