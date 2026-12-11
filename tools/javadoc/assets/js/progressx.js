/**
 * @module progressx
 * @file Top-of-page load bar for the generated documentation. Derived from
 *       ProgressX 1.1 (MIT, Ryad Pasha, https://github.com/ryadpasha/progressx),
 *       specialised for this use: it paints into the root element so it shows over
 *       the loading interstitial, creeps toward a ceiling on a pace tuned to a slow
 *       uncached load, keeps a held bar visibly alive with a sweeping highlight, and
 *       on load sweeps to full and hands off before fading out.
 * @license MIT
 */
(function (window, document) {
  "use strict";

  // Without requestAnimationFrame there is nothing to animate; expose inert stubs
  // so the bootstrap's show() and main.js's hide() calls stay harmless, and let
  // hide() reveal the page at once rather than wait on a bar that never paints.
  if (!window.requestAnimationFrame) {
    window.progressx = { show: function () {}, hide: function (onFull) { if (onFull) onFull(); } };
    return;
  }

  const CEILING = 0.85;   // creep here while loading, so a slow load never reads as done
  const THICKNESS = 3;    // px
  const EASE = 0.003;     // fraction of the remaining gap closed per frame; tuned so a
                        // ~15-20s uncached load is still climbing, not plateaued, at the end
  const FLOOR = 0.0001;   // per-frame minimum, so the tail never fully stops
  const SWEEP = 0.1;      // load completion: fraction added per frame up to full
  const FADE = 0.06;      // load completion: opacity lost per frame once full
  const PULSE_MS = 1200;  // period of the sweeping highlight
  const PULSE_BAND = 160; // width of the sweeping highlight, px
  const THEMES = {
    classic: ["rgba(48,64,192,.7)", "rgba(48,64,255,.7)"],
    midnight: ["rgba(72,0,72,.8)", "rgba(160,0,160,.8)"]
  };

  const reduceMotion = !!(window.matchMedia &&
                          window.matchMedia("(prefers-reduced-motion: reduce)").matches);
  // Framed by the router console, the bar has nothing to report. The host page is
  // already showing the frame and the reader asked for the documentation, so a bar
  // creeping across the top of it measures a wait the host is not in. Nothing is
  // painted and no frame is scheduled; hide() still reveals the page, as it does for
  // any show() that never ran.
  const framed = window.top !== window.self;
  let canvas, ctx, gradient, colors = THEMES.classic;
  let progress = 0, visible = false, raf = 0;

  function makeCanvas() {
    canvas = document.createElement("canvas");
    canvas.id = "pageloader";
    canvas.style.cssText = "position:fixed;top:0;left:0;right:0;z-index:100001;" +
                           "margin:0;padding:0;display:none";
    // Into the root element, not the body: the body is hidden during the
    // interstitial, and the bar has to be the one thing visible over it.
    const html = document.documentElement;
    html.insertBefore(canvas, html.firstChild);
    ctx = canvas.getContext("2d");
    window.addEventListener("resize", function () { draw(); }, { passive: true });
  }

  function draw(now) {
    if (!canvas) { return; }
    const w = window.innerWidth;
    if (canvas.width !== w) { canvas.width = w; gradient = null; }
    if (canvas.height !== THICKNESS) { canvas.height = THICKNESS; }
    if (!gradient) {
      gradient = ctx.createLinearGradient(0, 0, w, 0);
      gradient.addColorStop(0, colors[0]);
      gradient.addColorStop(1, colors[1]);
    }
    const filled = Math.ceil(progress * w);
    ctx.clearRect(0, 0, w, THICKNESS);
    if (filled <= 0) { return; }
    ctx.lineWidth = THICKNESS;
    ctx.strokeStyle = gradient;
    ctx.beginPath();
    ctx.moveTo(0, THICKNESS / 2);
    ctx.lineTo(filled, THICKNESS / 2);
    ctx.stroke();
    // A bar that is holding still still has to read as working: sweep a soft
    // highlight across the filled part so a slow stretch looks like loading, not a
    // stall. Purely decorative, so it is dropped under reduced motion and while the
    // bar is fading out (visible is already false by then).
    if (visible && !reduceMotion) {
      const band = Math.min(filled, PULSE_BAND);
      const phase = ((now || 0) % PULSE_MS) / PULSE_MS;
      const x = -band + phase * (filled + band);
      const shine = ctx.createLinearGradient(x, 0, x + band, 0);
      shine.addColorStop(0, "rgba(255,255,255,0)");
      shine.addColorStop(0.5, "rgba(255,255,255,0.45)");
      shine.addColorStop(1, "rgba(255,255,255,0)");
      ctx.save();
      ctx.beginPath();
      ctx.rect(0, 0, filled, THICKNESS);
      ctx.clip();
      ctx.fillStyle = shine;
      ctx.fillRect(0, 0, filled, THICKNESS);
      ctx.restore();
    }
  }

  // Creep toward the ceiling: quick at first, then a long slow approach that is
  // still moving near the end of a slow load rather than pinned at the top. The
  // loop keeps running while visible so the highlight keeps sweeping; the load
  // event is what carries the bar the rest of the way to full.
  function frame(now) {
    if (!visible) { return; }
    if (progress < CEILING) {
      progress = Math.min(CEILING, progress + Math.max((CEILING - progress) * EASE, FLOOR));
    }
    draw(now);
    raf = requestAnimationFrame(frame);
  }

  function show(theme) {
    if (visible || framed) { return; }
    if (!canvas) { makeCanvas(); }
    colors = THEMES[theme] || THEMES.classic;
    gradient = null;
    progress = 0;
    visible = true;
    canvas.style.opacity = "1";
    canvas.style.display = "block";
    draw();
    raf = requestAnimationFrame(frame);
  }

  // Sweep the rest of the way to full and reveal the page on that first sweep
  // frame: the bar is fixed above the content, so it finishes its sweep over the
  // revealed page rather than making the reader wait on it. Then fade out, stop.
  function hide(onFull) {
    if (!visible) { if (onFull) onFull(); return; }
    visible = false;
    cancelAnimationFrame(raf);
    let signalled = false;
    function step() {
      if (progress < 1) {
        progress = Math.min(1, progress + SWEEP);
        draw();
        if (!signalled) { signalled = true; if (onFull) onFull(); }
      } else {
        const o = parseFloat(canvas.style.opacity) - FADE;
        if (o <= 0.15) { canvas.style.display = "none"; return; }
        canvas.style.opacity = o;
      }
      raf = requestAnimationFrame(step);
    }
    raf = requestAnimationFrame(step);
  }

  window.progressx = { show: show, hide: hide };
})(window, document);
