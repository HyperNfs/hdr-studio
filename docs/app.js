// HDR Studio Web — same tone mapping shader as the Android build, run in WebGL.
// Two export paths:
//   1. WebCodecs + HEVC Main10 + mp4-muxer  -> real PQ/BT.2020 HDR10 (needs a 10-bit encoder)
//   2. MediaRecorder over the canvas         -> tone-mapped SDR, audio kept
import { Muxer, ArrayBufferTarget } from "./vendor/mp4-muxer.js";

const $ = (id) => document.getElementById(id);
const SDR_TO_HDR = 0;
const HDR_TO_SDR = 1;

const state = {
  url: null,
  video: null,
  mode: SDR_TO_HDR,
  hdrCodec: null,   // a working Main10 codec string, or null
  mime: null,       // working MediaRecorder mime, or null
  running: null,    // { cancel() } while exporting
};

/* ---------------------------------------------------------------- shaders */

const VERT = `
attribute vec2 aPos;
varying vec2 vTex;
void main() {
  gl_Position = vec4(aPos, 0.0, 1.0);
  vTex = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5); // video rows start at the top
}`;

// Copied verbatim from GlRenderer.java so the site and the app render the same picture.
const FRAG = `
precision highp float;
uniform sampler2D uTex;
uniform float uMode;      // 0 = SDR->HDR, 1 = HDR->SDR
uniform float uStrength;
varying vec2 vTex;
float pqOetf(float nits) {
  float y = clamp(nits / 10000.0, 0.0, 1.0);
  float p = pow(y, 0.1593017578125);
  return pow((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p), 78.84375);
}
float pqEotf(float e) {
  float p = pow(clamp(e, 0.0, 1.0), 1.0 / 78.84375);
  float num = max(p - 0.8359375, 0.0);
  float den = 18.8515625 - 18.6875 * p;
  return 10000.0 * pow(num / max(den, 1e-6), 1.0 / 0.1593017578125);
}
vec3 invOetf709(vec3 c) {
  return mix(c / 4.5, pow((c + 0.099) / 1.099, vec3(1.0 / 0.45)), step(0.081, c));
}
vec3 oetf709(vec3 c) {
  return mix(c * 4.5, 1.099 * pow(max(c, 0.0), vec3(0.45)) - 0.099, step(0.018, c));
}
void main() {
  vec3 s = texture2D(uTex, vTex).rgb;
  if (uMode < 0.5) {
    vec3 lin = invOetf709(clamp(s, 0.0, 1.0));
    vec3 lin2020 = vec3(
      dot(lin, vec3(0.6274, 0.3293, 0.0433)),
      dot(lin, vec3(0.0691, 0.9195, 0.0114)),
      dot(lin, vec3(0.0164, 0.0880, 0.8956)));
    float y = dot(lin2020, vec3(0.2627, 0.6780, 0.0593));
    // white is pinned at the BT.2408 reference (203 nits) so an SDR pixel keeps its exact
    // brightness; the slider only moves the peak (400..4000 nits, 10 per percent) and the
    // last tenth of the range stretches into it
    float peak = 400.0 + 3600.0 * uStrength;
    float t = smoothstep(0.90, 1.0, clamp(y, 0.0, 1.0));
    float gain = 1.0 + (peak / 203.0 - 1.0) * t;
    vec3 nits = lin2020 * 203.0 * gain;
    vec3 code = vec3(pqOetf(nits.r), pqOetf(nits.g), pqOetf(nits.b));
    float d = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);
    gl_FragColor = vec4(code + (d - 0.5) / 255.0, 1.0);
  } else {
    vec3 nits2020 = vec3(pqEotf(s.r), pqEotf(s.g), pqEotf(s.b));
    vec3 lin = vec3(
      dot(nits2020, vec3(1.6605, -0.5876, -0.0728)),
      dot(nits2020, vec3(-0.1246, 1.1329, -0.0083)),
      dot(nits2020, vec3(-0.0182, -0.1006, 1.1187)));
    vec3 x = max(lin, 0.0) / 203.0;
    vec3 toned = clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
    gl_FragColor = vec4(oetf709(toned), 1.0);
  }
}`;

/* ------------------------------------------------------------ gl pipeline */

function createRenderer(canvas) {
  const opts = { alpha: false, antialias: false, preserveDrawingBuffer: true, powerPreference: "high-performance" };
  const gl = canvas.getContext("webgl2", opts) || canvas.getContext("webgl", opts);
  if (!gl) throw new Error("This browser has no WebGL.");

  const compile = (type, src) => {
    const s = gl.createShader(type);
    gl.shaderSource(s, src);
    gl.compileShader(s);
    if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(s) || "shader");
    return s;
  };
  const prog = gl.createProgram();
  gl.attachShader(prog, compile(gl.VERTEX_SHADER, VERT));
  gl.attachShader(prog, compile(gl.FRAGMENT_SHADER, FRAG));
  gl.linkProgram(prog);
  if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(prog) || "link");
  gl.useProgram(prog);

  const buf = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, buf);
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]), gl.STATIC_DRAW);
  const aPos = gl.getAttribLocation(prog, "aPos");
  gl.enableVertexAttribArray(aPos);
  gl.vertexAttribPointer(aPos, 2, gl.FLOAT, false, 0, 0);

  const tex = gl.createTexture();
  gl.bindTexture(gl.TEXTURE_2D, tex);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
  gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false);

  const uTex = gl.getUniformLocation(prog, "uTex");
  const uMode = gl.getUniformLocation(prog, "uMode");
  const uStrength = gl.getUniformLocation(prog, "uStrength");
  gl.uniform1i(uTex, 0);

  return {
    draw(video) {
      gl.viewport(0, 0, canvas.width, canvas.height);
      gl.bindTexture(gl.TEXTURE_2D, tex);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, video);
      gl.uniform1f(uMode, state.mode === SDR_TO_HDR ? 0 : 1);
      gl.uniform1f(uStrength, pctToStrength(Number($("strength").value)));
      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
    },
  };
}

/* -------------------------------------------------------------- helpers */

const even = (n) => Math.max(2, Math.round(n / 2) * 2);
const fmtBytes = (n) => n > 1e9 ? (n / 1e9).toFixed(2) + " GB" : n > 1e6 ? (n / 1e6).toFixed(1) + " MB" : Math.round(n / 1e3) + " KB";
// the slider reads as a percentage of the peak: 100% is the old 1000-nit ceiling
const pctToStrength = (p) => (p - 40) / 360;

const fmtTime = (s) => isFinite(s) ? `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, "0")}` : "—";

function outputSize() {
  const scale = Number($("scale").value);
  const v = state.video;
  return { w: even(v.videoWidth * scale), h: even(v.videoHeight * scale) };
}

function bitrate(w, h, factor) {
  return Math.min(80e6, Math.max(2e6, Math.round(w * h * 30 * factor)));
}

/* --------------------------------------------------------------- source */

function loadFile(file) {
  if (state.running) return;
  if (state.url) URL.revokeObjectURL(state.url);
  state.url = URL.createObjectURL(file);
  state.name = file.name.replace(/\.[^.]+$/, "");

  const v = state.video;
  v.src = state.url;
  v.load();
  $("drop-title").textContent = file.name;
  $("meta").textContent = `${fmtBytes(file.size)} · reading metadata…`;

  v.onloadedmetadata = () => {
    $("meta").textContent = `${fmtBytes(file.size)} · ${v.videoWidth}×${v.videoHeight} · ${fmtTime(v.duration)}`;
    $("view").hidden = false;
    resizeCanvas();
    $("go").disabled = false;
    refreshHint();
  };
  v.onerror = () => {
    $("meta").textContent = "This browser cannot decode that file. Try MP4 (H.264/HEVC) or WebM.";
    $("go").disabled = true;
  };
}

function resizeCanvas() {
  const c = $("view");
  const { w, h } = outputSize();
  if (c.width !== w || c.height !== h) { c.width = w; c.height = h; }
}

/* --------------------------------------------------------------- preview */

let renderer = null;
function previewLoop() {
  const v = state.video;
  if (renderer && v.readyState >= 2 && v.videoWidth) {
    if (!state.running) renderer.draw(v);   // the export loop draws while running
  }
  requestAnimationFrame(previewLoop);
}

/* ------------------------------------------------------------ capability */

async function probeCodec(codec, w, h) {
  try {
    const r = await VideoEncoder.isConfigSupported({ codec, width: w, height: h, bitrate: 8e6, framerate: 30 });
    return !!r.supported;
  } catch { return false; }
}

async function probe() {
  const hasWC = "VideoEncoder" in window && "VideoFrame" in window;
  $("chip-codecs").textContent = hasWC ? "WebCodecs · yes" : "WebCodecs · no";
  $("chip-codecs").className = "chip " + (hasWC ? "ok" : "no");

  if (hasWC) {
    for (const c of ["hvc1.2.4.L150.B0", "hvc1.2.4.L120.B0", "hev1.2.4.L150.B0"]) {
      if (await probeCodec(c, 1920, 1080)) { state.hdrCodec = c; break; }
    }
  }
  $("chip-hdr").textContent = state.hdrCodec ? "HDR10 encode · yes" : "HDR10 encode · no";
  $("chip-hdr").className = "chip " + (state.hdrCodec ? "ok" : "no");

  if ("MediaRecorder" in window) {
    for (const m of [
      "video/mp4;codecs=avc1.42E01E,mp4a.40.2",
      "video/mp4;codecs=avc1,mp4a.40.2",
      "video/mp4",
      "video/webm;codecs=vp9,opus",
      "video/webm;codecs=vp8,opus",
      "video/webm",
    ]) {
      if (MediaRecorder.isTypeSupported(m)) { state.mime = m; break; }
    }
  }
  refreshHint();
}

function refreshHint() {
  const h = $("export-hint");
  h.className = "hint";
  if (state.mode === SDR_TO_HDR) {
    if (!state.hdrCodec) {
      h.classList.add("warn");
      h.textContent = "This browser exposes no 10-bit HEVC encoder, so it cannot write a real HDR10 file. Switch to HDR → SDR, or use the Android app.";
    } else {
      h.textContent = `Exports HEVC Main10 (${state.hdrCodec}) tagged PQ · BT.2020 · MP4. Video only — the web build drops audio in this path.`;
    }
  } else {
    h.textContent = state.mime
      ? `Exports a BT.709 clip through ${state.mime.split(";")[0]}${state.mime.includes("mp4") ? " with AAC audio" : " with Opus audio"}.`
      : "No MediaRecorder support — this browser cannot export SDR.";
  }
  const ok = state.mode === SDR_TO_HDR ? !!state.hdrCodec && !!state.video.videoWidth : !!state.mime && !!state.video.videoWidth;
  $("go").disabled = !ok;
}

/* ---------------------------------------------------------------- export */

function setProgress(f) {
  const pct = Math.max(0, Math.min(1, f)) * 100;
  $("pct").textContent = Math.round(pct) + "%";
  $("bar").style.width = pct + "%";
}

function finish(blob, label) {
  state.running = null;
  $("progress-card").hidden = true;
  $("result-card").hidden = false;
  $("result-meta").textContent = `${label} · ${fmtBytes(blob.size)}`;

  const url = URL.createObjectURL(blob);
  const a = $("download");
  a.href = url;
  a.download = blob.name;
  a.textContent = "Download " + blob.name;

  const sh = $("share");
  const file = new File([blob], blob.name, { type: blob.type });
  if (navigator.canShare && navigator.canShare({ files: [file] })) {
    sh.hidden = false;
    sh.onclick = (e) => { e.preventDefault(); navigator.share({ files: [file] }).catch(() => {}); };
  }
  state.video.pause();
}

function cancel() {
  if (state.running) state.running.cancel();
}

async function runExport() {
  const v = state.video;
  if (!v.videoWidth) return;
  resizeCanvas();
  $("result-card").hidden = true;
  $("progress-card").hidden = false;
  setProgress(0);
  $("go").disabled = true;
  v.currentTime = 0;

  const job = state.mode === SDR_TO_HDR ? exportHDR : exportSDR;
  state.running = { cancel: () => { state.cancelled = true; v.pause(); } };
  state.cancelled = false;
  try {
    await job();
  } catch (err) {
    $("progress-card").hidden = true;
    $("export-hint").textContent = "Export failed: " + (err && err.message ? err.message : err);
    $("export-hint").className = "hint warn";
    v.pause();
  } finally {
    state.running = null;
    $("go").disabled = false;
  }
}

// Path 1 — WebCodecs: canvas frames -> HEVC Main10 -> mp4-muxer -> HDR10 MP4 (video only).
async function exportHDR() {
  const v = state.video;
  const { w, h } = outputSize();
  const muxer = new Muxer({
    target: new ArrayBufferTarget(),
    video: { codec: "hevc", width: w, height: h, frameRate: 30 },
    fastStart: "in-memory",
    firstTimestampBehavior: "offset",
  });

  let encoder;
  let frames = 0;
  let encError = null;

  encoder = new VideoEncoder({
    output: (chunk, meta) => {
      // mp4-muxer only reads the first chunk's decoderConfig, and it reads colour info from it.
      const patched = meta && meta.decoderConfig ? { ...meta, decoderConfig: {
        ...meta.decoderConfig,
        colorSpace: { primaries: "bt2020", transfer: "pq", matrix: "bt2020-ncl", fullRange: false },
      } } : meta;
      muxer.addVideoChunk(chunk, patched);
      frames++;
    },
    error: (e) => { encError = e; },
  });

  encoder.configure({
    codec: state.hdrCodec,
    width: w,
    height: h,
    bitrate: bitrate(w, h, Number($("quality").value)),
    framerate: 30,
    latencyMode: "quality",
  });

  let lastTs = -1;
  const pump = () => {
    if (state.cancelled || encError) return;
    renderer.draw(v);
    const ts = Math.round(v.currentTime * 1e6);
    if (ts > lastTs) {
      lastTs = ts;
      const frame = new VideoFrame($("view"), { timestamp: ts, duration: 33333 });
      encoder.encode(frame, { keyFrame: frames % 30 === 0 });
      frame.close();
    }
    setProgress(v.currentTime / v.duration);
  };

  await playAndPump(v, pump);
  if (state.cancelled) { encoder.close(); throw new Error("cancelled"); }
  if (encError) { try { encoder.close(); } catch {} throw encError; }

  await encoder.flush();
  encoder.close();
  muxer.finalize();

  const blob = new Blob([muxer.target.buffer], { type: "video/mp4" });
  blob.name = `${state.name}_HDR10.mp4`;
  finish(blob, "HDR10 · HEVC Main10 · PQ · BT.2020");
}

// Element audio routed into a stream (silent locally) so the export keeps sound.
let audioGraph = null;
function ensureAudio(v) {
  if (audioGraph !== null) return audioGraph;
  try {
    const ctx = new (window.AudioContext || window.webkitAudioContext)();
    const dest = ctx.createMediaStreamDestination();
    ctx.createMediaElementSource(v).connect(dest);
    audioGraph = { ctx, dest };
  } catch { audioGraph = false; }
  return audioGraph || null;
}

// Path 2 — MediaRecorder: canvas + element audio -> SDR MP4/WebM with sound.
async function exportSDR() {
  const v = state.video;
  const { w, h } = outputSize();
  const canvas = $("view");
  const stream = canvas.captureStream(30);

  // Built once per page: a second createMediaElementSource on the same element throws.
  const audio = ensureAudio(v);
  if (audio) {
    if (audio.ctx.state === "suspended") await audio.ctx.resume();
    const track = audio.dest.stream.getAudioTracks()[0];
    if (track) stream.addTrack(track);
  }

  const rec = new MediaRecorder(stream, {
    mimeType: state.mime,
    videoBitsPerSecond: bitrate(w, h, Number($("quality").value)),
    audioBitsPerSecond: 128000,
  });
  const chunks = [];
  rec.ondataavailable = (e) => { if (e.data.size) chunks.push(e.data); };

  const stopped = new Promise((res) => { rec.onstop = res; });
  rec.start(1000);

  const pump = () => {
    if (state.cancelled) return;
    renderer.draw(v);
    setProgress(v.currentTime / v.duration);
  };

  await playAndPump(v, pump);
  rec.stop();
  await stopped;

  if (state.cancelled) throw new Error("cancelled");

  const type = state.mime.split(";")[0];
  const blob = new Blob(chunks, { type });
  blob.name = `${state.name}_SDR.${type.includes("mp4") ? "mp4" : "webm"}`;
  finish(blob, "Tone mapped · BT.709" + (stream.getAudioTracks().length ? " · with audio" : " · no audio"));
}

// Plays the clip and calls pump() once per animation frame (real-time render).
function playAndPump(v, pump) {
  return new Promise((resolve) => {
    let done = false;
    const stop = () => {
      if (done) return;
      done = true;
      v.removeEventListener("ended", stop);
      v.removeEventListener("pause", stop); // cancel() pauses the clip
      resolve();
    };
    v.addEventListener("ended", stop);
    v.addEventListener("pause", stop);
    v.play().then(() => {
      const tick = () => {
        if (done) return;
        if (v.ended) { stop(); return; }
        pump();
        requestAnimationFrame(tick);
      };
      requestAnimationFrame(tick);
    }).catch(() => stop());
  });
}

/* ----------------------------------------------------------------- wiring */

function boot() {
  const v = document.createElement("video");
  v.playsInline = true;
  v.preload = "metadata";
  v.crossOrigin = "anonymous";
  state.video = v;

  $("view").hidden = true;
  renderer = createRenderer($("view"));
  requestAnimationFrame(previewLoop);

  $("file").addEventListener("change", (e) => { if (e.target.files[0]) loadFile(e.target.files[0]); });

  const drop = $("drop");
  drop.addEventListener("dragover", (e) => { e.preventDefault(); drop.classList.add("over"); });
  drop.addEventListener("dragleave", () => drop.classList.remove("over"));
  drop.addEventListener("drop", (e) => {
    e.preventDefault();
    drop.classList.remove("over");
    const f = e.dataTransfer.files[0];
    if (f) loadFile(f);
  });

  const setMode = (mode) => {
    state.mode = mode;
    $("mode-sdr").setAttribute("aria-pressed", String(mode === SDR_TO_HDR));
    $("mode-hdr").setAttribute("aria-pressed", String(mode === HDR_TO_SDR));
    $("look-card").hidden = mode !== SDR_TO_HDR;
    refreshHint();
    if (v.readyState >= 2) renderer.draw(v);
  };
  $("mode-sdr").onclick = () => setMode(SDR_TO_HDR);
  $("mode-hdr").onclick = () => setMode(HDR_TO_SDR);

  $("strength").addEventListener("input", (e) => {
    $("strength-out").textContent = e.target.value + "%";
    if (v.readyState >= 2 && !state.running) renderer.draw(v);
  });

  $("scale").addEventListener("change", () => { if (v.videoWidth && !state.running) resizeCanvas(); });
  $("go").onclick = runExport;
  $("cancel").onclick = cancel;
  v.addEventListener("seeking", () => { if (!state.running && v.readyState >= 2) renderer.draw(v); });

  probe();
}

boot();
