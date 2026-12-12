// Link Workshop plate view: the models on the printer's bed, to move, turn, scale, copy and remove before slicing.
// The app serves /data/scene.json (bed outline, excluded area, prime tower, printable height, objects with their
// simplified meshes, filament colours and the placements) and /data/mesh/N (the engine's "LKM1" mesh files:
// "LKM1", uint32 triangle count, float32 xyz per corner, uint8 filament per triangle; centered on X/Y, base at Z 0).
// A placement is {file, object, x, y, rotation, scale, stretch?}: the copy's footprint center on the bed, degrees about Z,
// a uniform scale and an optional per-axis stretch [x, y, z] of the laid-down copy before it is turned, as the engine applies them. The app drives the page through window.plate and hears back through
// Android.onReady(), onSelect(index), onBoxSelect(index), onChanged(json) and onError(text). onChanged's json is
// {placements, supports, loose, problems, advice, selected, selectedBox}: supports are the support blockers and enforcers,
// boxes on the bed along its axes ({kind: "blocker" or "enforcer", center: [x, y, z], size: [w, d, h]}, z up from the bed),
// loose the indices of boxes that touch no model; problems[i] lists the issue keys of copy i ("off the bed", ...) and
// advice[i] the same issues as sentences saying what to do. The page also draws its own labels over the models
// (name of the selected one, what is wrong with a problem one) and a short how-to hint on the first runs.
"use strict";
(function () {
  const canvas = document.getElementById("view");
  const message = document.getElementById("message");
  const android = window.Android || null;
  const gl = canvas.getContext("webgl2", { antialias: true, alpha: false, preserveDrawingBuffer: true });
  function fail(text) {
    message.textContent = text; message.style.display = "flex";
    if (android && android.onError) android.onError(String(text));
  }
  if (!gl) { fail("This device's WebView has no WebGL 2, which the layout view needs."); return; }

  const theme = { background: [0.95, 0.96, 0.965], plate: [0.86, 0.89, 0.9, 1], grid: [0.7, 0.75, 0.77, 1],
    excluded: [0.85, 0.3, 0.25, 0.35], tower: [0.4, 0.45, 0.5, 0.45], selected: [0.0, 0.47, 0.42], problem: [0.86, 0.2, 0.16],
    support: [0.55, 0.2, 0.85], blocker: [0.95, 0.5, 0.1] };
  const camera = { yaw: -60, pitch: 38, distance: 420, target: [128, 128, 0], fov: 35 };
  const scene = { bed: null, excluded: null, tower: null, height: 256, objects: [], placements: [], colours: [], supports: [] };
  let selected = -1, selectedBox = -1, dirty = false;

  // ---------------------------------------------------------------- shaders
  function compile(type, source) {
    const shader = gl.createShader(type); gl.shaderSource(shader, source); gl.compileShader(shader);
    if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(shader));
    return shader;
  }
  function program(vertex, fragment) {
    const p = gl.createProgram();
    gl.attachShader(p, compile(gl.VERTEX_SHADER, vertex)); gl.attachShader(p, compile(gl.FRAGMENT_SHADER, fragment));
    gl.linkProgram(p);
    if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(p));
    const u = {};
    for (let i = 0; i < gl.getProgramParameter(p, gl.ACTIVE_UNIFORMS); i++) {
      const name = gl.getActiveUniform(p, i).name.replace(/\[0\]$/, ""); u[name] = gl.getUniformLocation(p, name);
    }
    return { p, u };
  }
  const flat = program(`#version 300 es
    layout(location=0) in vec3 aPosition;
    uniform mat4 uViewProj;
    void main() { gl_Position = uViewProj * vec4(aPosition, 1.0); }`, `#version 300 es
    precision mediump float; uniform vec4 uColor; out vec4 fragment;
    void main() { fragment = uColor; }`);
  // The bed mesh painted on the plate (blue lower, orange higher): a colour at each probe point, blended across each cell.
  const surface = program(`#version 300 es
    layout(location=0) in vec3 aPosition;
    layout(location=1) in vec3 aColor;
    uniform mat4 uViewProj;
    out vec3 vColor;
    void main() { vColor = aColor; gl_Position = uViewProj * vec4(aPosition, 1.0); }`, `#version 300 es
    precision mediump float; in vec3 vColor; out vec4 fragment;
    void main() { fragment = vec4(vColor, 0.85); }`);
  let bedMeshVao = null, bedMeshCount = 0;
  const mesh = program(`#version 300 es
    layout(location=0) in vec3 aPosition;
    layout(location=1) in vec3 aNormal;
    layout(location=2) in float aFilament;
    uniform mat4 uViewProj, uModel, uView;
    uniform vec3 uColors[16];
    uniform int uSlot;   // the filament slot the whole file prints with, or 0 for the file's own per-part filaments
    out vec3 vNormal; out vec3 vColor; out vec3 vWorldNormal; out float vWorldZ;
    void main() {
      vNormal = mat3(uView) * mat3(uModel) * aNormal;
      vWorldNormal = mat3(uModel) * aNormal; vWorldZ = (uModel * vec4(aPosition, 1.0)).z;
      vColor = uColors[uSlot > 0 ? min(uSlot - 1, 15) : int(clamp(aFilament - 1.0, 0.0, 15.0) + 0.5)];
      gl_Position = uViewProj * uModel * vec4(aPosition, 1.0);
    }`, `#version 300 es
    precision mediump float;
    in vec3 vNormal; in vec3 vColor; in vec3 vWorldNormal; in float vWorldZ;
    uniform vec3 uTint; uniform float uTintAmount; uniform float uPeriod;
    uniform float uOverhang; uniform vec3 uSupportColor;   // cos of the support angle (0: not shown), and the colour of faces that need support
    out vec4 fragment;
    void main() {
      vec3 n = normalize(vNormal);
      vec3 key = normalize(vec3(0.35, 0.55, 0.75)), fill = normalize(vec3(-0.6, -0.2, 0.5));
      float light = 0.38 + 0.55 * max(dot(n, key), 0.0) + 0.2 * max(dot(n, fill), 0.0);
      // A model with a problem is striped, so it never reads as just "a red filament": the stripe is the problem colour,
      // or, where the filament itself is close to that colour, white (dark red on a light filament).
      vec3 stripe = distance(vColor, uTint) < 0.4 ? (dot(vColor, vec3(0.3, 0.6, 0.1)) > 0.5 ? vec3(0.5, 0.05, 0.05) : vec3(1.0)) : uTint;
      float band = uTintAmount > 0.0 ? step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) / uPeriod)) : 0.0;
      vec3 base = mix(vColor, stripe, band * 0.9);
      // Faces that will need support: facing down more steeply than the support angle allows, and not resting on the bed.
      vec3 wn = normalize(vWorldNormal);
      if (uOverhang > 0.0 && wn.z < -uOverhang && vWorldZ > 0.3) {
        float hatch = step(0.5, fract((gl_FragCoord.x - gl_FragCoord.y) / uPeriod));
        base = mix(base, uSupportColor, 0.6 + 0.3 * hatch); light = max(light, 0.8);
      }
      fragment = vec4(min(base * light, vec3(1.0)), 1.0);
    }`);

  // ---------------------------------------------------------------- math
  function perspective(fov, aspect, near, far) {
    const f = 1 / Math.tan(fov * Math.PI / 360), nf = 1 / (near - far);
    return [f / aspect, 0, 0, 0, 0, f, 0, 0, 0, 0, (far + near) * nf, -1, 0, 0, 2 * far * near * nf, 0];
  }
  function lookAt(eye, target, up) {
    let zx = eye[0] - target[0], zy = eye[1] - target[1], zz = eye[2] - target[2];
    let l = Math.hypot(zx, zy, zz); zx /= l; zy /= l; zz /= l;
    let xx = up[1] * zz - up[2] * zy, xy = up[2] * zx - up[0] * zz, xz = up[0] * zy - up[1] * zx;
    l = Math.hypot(xx, xy, xz); xx /= l; xy /= l; xz /= l;
    const yx = zy * xz - zz * xy, yy = zz * xx - zx * xz, yz = zx * xy - zy * xx;
    return [xx, yx, zx, 0, xy, yy, zy, 0, xz, yz, zz, 0,
      -(xx * eye[0] + xy * eye[1] + xz * eye[2]), -(yx * eye[0] + yy * eye[1] + yz * eye[2]), -(zx * eye[0] + zy * eye[1] + zz * eye[2]), 1];
  }
  function multiply(a, b) {
    const out = new Array(16);
    for (let c = 0; c < 4; c++) for (let r = 0; r < 4; r++) { let s = 0; for (let k = 0; k < 4; k++) s += a[k * 4 + r] * b[c * 4 + k]; out[c * 4 + r] = s; }
    return out;
  }
  function invert(m) {
    const inv = new Array(16);
    inv[0] = m[5]*m[10]*m[15]-m[5]*m[11]*m[14]-m[9]*m[6]*m[15]+m[9]*m[7]*m[14]+m[13]*m[6]*m[11]-m[13]*m[7]*m[10];
    inv[4] = -m[4]*m[10]*m[15]+m[4]*m[11]*m[14]+m[8]*m[6]*m[15]-m[8]*m[7]*m[14]-m[12]*m[6]*m[11]+m[12]*m[7]*m[10];
    inv[8] = m[4]*m[9]*m[15]-m[4]*m[11]*m[13]-m[8]*m[5]*m[15]+m[8]*m[7]*m[13]+m[12]*m[5]*m[11]-m[12]*m[7]*m[9];
    inv[12] = -m[4]*m[9]*m[14]+m[4]*m[10]*m[13]+m[8]*m[5]*m[14]-m[8]*m[6]*m[13]-m[12]*m[5]*m[10]+m[12]*m[6]*m[9];
    inv[1] = -m[1]*m[10]*m[15]+m[1]*m[11]*m[14]+m[9]*m[2]*m[15]-m[9]*m[3]*m[14]-m[13]*m[2]*m[11]+m[13]*m[3]*m[10];
    inv[5] = m[0]*m[10]*m[15]-m[0]*m[11]*m[14]-m[8]*m[2]*m[15]+m[8]*m[3]*m[14]+m[12]*m[2]*m[11]-m[12]*m[3]*m[10];
    inv[9] = -m[0]*m[9]*m[15]+m[0]*m[11]*m[13]+m[8]*m[1]*m[15]-m[8]*m[3]*m[13]-m[12]*m[1]*m[11]+m[12]*m[3]*m[9];
    inv[13] = m[0]*m[9]*m[14]-m[0]*m[10]*m[13]-m[8]*m[1]*m[14]+m[8]*m[2]*m[13]+m[12]*m[1]*m[10]-m[12]*m[2]*m[9];
    inv[2] = m[1]*m[6]*m[15]-m[1]*m[7]*m[14]-m[5]*m[2]*m[15]+m[5]*m[3]*m[14]+m[13]*m[2]*m[7]-m[13]*m[3]*m[6];
    inv[6] = -m[0]*m[6]*m[15]+m[0]*m[7]*m[14]+m[4]*m[2]*m[15]-m[4]*m[3]*m[14]-m[12]*m[2]*m[7]+m[12]*m[3]*m[6];
    inv[10] = m[0]*m[5]*m[15]-m[0]*m[7]*m[13]-m[4]*m[1]*m[15]+m[4]*m[3]*m[13]+m[12]*m[1]*m[7]-m[12]*m[3]*m[5];
    inv[14] = -m[0]*m[5]*m[14]+m[0]*m[6]*m[13]+m[4]*m[1]*m[14]-m[4]*m[2]*m[13]-m[12]*m[1]*m[6]+m[12]*m[2]*m[5];
    inv[3] = -m[1]*m[6]*m[11]+m[1]*m[7]*m[10]+m[5]*m[2]*m[11]-m[5]*m[3]*m[10]-m[9]*m[2]*m[7]+m[9]*m[3]*m[6];
    inv[7] = m[0]*m[6]*m[11]-m[0]*m[7]*m[10]-m[4]*m[2]*m[11]+m[4]*m[3]*m[10]+m[8]*m[2]*m[7]-m[8]*m[3]*m[6];
    inv[11] = -m[0]*m[5]*m[11]+m[0]*m[7]*m[9]+m[4]*m[1]*m[11]-m[4]*m[3]*m[9]-m[8]*m[1]*m[7]+m[8]*m[3]*m[5];
    inv[15] = m[0]*m[5]*m[10]-m[0]*m[6]*m[9]-m[4]*m[1]*m[10]+m[4]*m[2]*m[9]+m[8]*m[1]*m[6]-m[8]*m[2]*m[5];
    const det = m[0] * inv[0] + m[1] * inv[4] + m[2] * inv[8] + m[3] * inv[12];
    return inv.map((v) => v / det);
  }
  function transform(m, p, w) {
    return [m[0] * p[0] + m[4] * p[1] + m[8] * p[2] + m[12] * w, m[1] * p[0] + m[5] * p[1] + m[9] * p[2] + m[13] * w,
            m[2] * p[0] + m[6] * p[1] + m[10] * p[2] + m[14] * w, m[3] * p[0] + m[7] * p[1] + m[11] * p[2] + m[15] * w];
  }
  function eye() {
    const yaw = camera.yaw * Math.PI / 180, pitch = camera.pitch * Math.PI / 180;
    return [camera.target[0] + camera.distance * Math.cos(pitch) * Math.cos(yaw),
      camera.target[1] + camera.distance * Math.cos(pitch) * Math.sin(yaw), camera.target[2] + camera.distance * Math.sin(pitch)];
  }
  function matrices() {
    const width = canvas.width, height = canvas.height;
    const view = lookAt(eye(), camera.target, [0, 0, 1]);
    const projection = perspective(camera.fov, width / Math.max(1, height), Math.max(0.5, camera.distance / 500), camera.distance * 20);
    return { view, viewProj: multiply(projection, view) };
  }

  // ---------------------------------------------------------------- placements
  // The footprint of a copy turned by `rotation` and scaled: the bounding box of its mesh, relative to the mesh
  // origin. The engine centers that box on (x, y), so the mesh origin goes to (x, y) minus the box center.
  // The turn laying the face with outward normal `down` on the bed, as a row-major 3x3 (the engine's lay_down).
  function layDown(down) {
    if (!down) return [1, 0, 0, 0, 1, 0, 0, 0, 1];
    let [x, y, z] = down; const l = Math.hypot(x, y, z);
    if (l < 1e-9) return [1, 0, 0, 0, 1, 0, 0, 0, 1];
    x /= l; y /= l; z /= l;
    const c = Math.max(-1, Math.min(1, -z));               // n · (0, 0, -1)
    if (c > 1 - 1e-9) return [1, 0, 0, 0, 1, 0, 0, 0, 1];
    if (c < -1 + 1e-9) return [1, 0, 0, 0, -1, 0, 0, 0, -1];  // half a turn about X
    let ax = -y, ay = x, az = 0;                            // n × (0, 0, -1)
    const al = Math.hypot(ax, ay, az); ax /= al; ay /= al; az /= al;
    const angle = Math.acos(c), s = Math.sin(angle), t = 1 - Math.cos(angle), k = Math.cos(angle);
    return [t * ax * ax + k, t * ax * ay - s * az, t * ax * az + s * ay,
            t * ax * ay + s * az, t * ay * ay + k, t * ay * az - s * ax,
            t * ax * az - s * ay, t * ay * az + s * ax, t * az * az + k];
  }
  // The copy's linear part: turned about Z and scaled, after stretching per axis and laying a face down (row-major 3x3).
  function linear(p) {
    const L0 = layDown(p.down), k = p.stretch || [1, 1, 1];
    const L = L0.map((v, i) => v * k[Math.floor(i / 3)]);
    const c = Math.cos(p.rotation * Math.PI / 180) * p.scale, s = Math.sin(p.rotation * Math.PI / 180) * p.scale;
    const R = [c, -s, 0, s, c, 0, 0, 0, p.scale];
    const out = new Array(9);
    for (let r = 0; r < 3; r++) for (let q = 0; q < 3; q++) out[r * 3 + q] = R[r * 3] * L[q] + R[r * 3 + 1] * L[3 + q] + R[r * 3 + 2] * L[6 + q];
    return out;
  }
  // The bounding box of the copy's mesh under its turn and scale, relative to the mesh origin. The engine centers the
  // box's footprint on (x, y) and rests its bottom on the bed.
  function footprint(object, p) {
    const key = p.rotation.toFixed(3) + "/" + p.scale.toFixed(4) + "/" + (p.down ? p.down.map((v) => v.toFixed(4)).join(",") : "") + "/" + (p.stretch ? p.stretch.map((v) => v.toFixed(4)).join(",") : "");
    if (object.footprints[key]) return object.footprints[key];
    const m = linear(p), v = object.positions;
    let minX = Infinity, minY = Infinity, minZ = Infinity, maxX = -Infinity, maxY = -Infinity, maxZ = -Infinity;
    for (let i = 0; i < v.length; i += 3) {
      const x = m[0] * v[i] + m[1] * v[i + 1] + m[2] * v[i + 2], y = m[3] * v[i] + m[4] * v[i + 1] + m[5] * v[i + 2], z = m[6] * v[i] + m[7] * v[i + 1] + m[8] * v[i + 2];
      if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y; if (z < minZ) minZ = z; if (z > maxZ) maxZ = z;
    }
    if (!isFinite(minX)) { minX = minY = minZ = maxX = maxY = maxZ = 0; }
    const result = { cx: (minX + maxX) / 2, cy: (minY + maxY) / 2, w: maxX - minX, d: maxY - minY, h: maxZ - minZ, z: minZ };
    if (Object.keys(object.footprints).length > 64) object.footprints = {};
    object.footprints[key] = result;
    return result;
  }
  function objectOf(p) { return scene.objects.find((o) => o.file === p.file && o.object === p.object); }
  function modelMatrix(p) {
    const box = footprint(objectOf(p), p), m = linear(p);
    return [m[0], m[3], m[6], 0, m[1], m[4], m[7], 0, m[2], m[5], m[8], 0, p.x - box.cx, p.y - box.cy, -box.z, 1];
  }
  function rect(p) {
    const box = footprint(objectOf(p), p);
    return [p.x - box.w / 2, p.y - box.d / 2, p.x + box.w / 2, p.y + box.d / 2, box.h];
  }
  function overlaps(a, b) { return a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3]; }
  function boxOf(points) {
    if (!points || points.length < 3) return null;
    const xs = points.map((p) => p[0]), ys = points.map((p) => p[1]);
    return [Math.min(...xs), Math.min(...ys), Math.max(...xs), Math.max(...ys)];
  }
  // What is wrong with each copy: off the bed, in the excluded area or the prime tower, too tall, touching another.
  function problems() {
    const bed = boxOf(scene.bed), excluded = boxOf(scene.excluded), rects = scene.placements.map(rect);
    return rects.map((r, i) => {
      const issues = [];
      if (bed && (r[0] < bed[0] - 0.01 || r[1] < bed[1] - 0.01 || r[2] > bed[2] + 0.01 || r[3] > bed[3] + 0.01)) issues.push("off the bed");
      if (excluded && overlaps(r, excluded)) issues.push("in the excluded area");
      if (scene.tower && overlaps(r, scene.tower)) issues.push("on the prime tower");
      if (r[4] > scene.height + 0.01) issues.push("taller than the printer");
      for (let j = 0; j < rects.length; j++) if (j !== i && overlaps(r, rects[j])) { issues.push("touching another copy"); break; }
      return issues;
    });
  }
  // Each issue as a short title and what to do about it, for `n` models sharing it (labels over the models).
  function advice(issue, n) {
    n = n || 1; const them = n > 1 ? "them" : "it", many = n + " models";
    switch (issue) {
      case "off the bed": return [n > 1 ? many + " off the bed" : "Off the bed", "drag " + them + " back or tap Arrange all"];
      case "in the excluded area": return [n > 1 ? many + " in a no-print zone (red)" : "In a no-print zone (red)", "drag " + them + " clear"];
      case "on the prime tower": return [n > 1 ? many + " on the prime tower" : "On the prime tower", "drag " + them + " clear or tap Arrange all"];
      case "taller than the printer": return [(n > 1 ? many + " too tall" : "Too tall") + " (max " + Math.round(scene.height) + " mm)", "scale " + them + " down, or More… > Lay flat"];
      case "touching another copy": return [n > 1 ? many + " overlap" : "Overlapping another model", "drag them apart or tap Arrange all"];
      default: return [issue, ""];
    }
  }
  function changed() {
    redraw();
    const found = problems();
    if (android && android.onChanged) android.onChanged(JSON.stringify({ placements: scene.placements, problems: found,
      advice: found.map((list) => list.map((issue) => { const a = advice(issue, 1); return a[1] ? a[0] + ": " + a[1] : a[0]; })), selected,
      supports: scene.supports, loose: scene.supports.map((b, i) => touching(b) ? -1 : i).filter((i) => i >= 0), selectedBox }));
  }

  // ---------------------------------------------------------------- support blockers and enforcers
  // The engine adds each box to the copies it touches. A box whose middle is over a copy rides with it: moved, arranged,
  // copied and removed with it.
  function bounds(b) { return [0, 1, 2].map((k) => b.center[k] - b.size[k] / 2).concat([0, 1, 2].map((k) => b.center[k] + b.size[k] / 2)); }
  function touching(b) {
    const q = bounds(b);
    return scene.placements.some((p) => { if (!objectOf(p)) return false; const r = rect(p); return q[0] <= r[2] && r[0] <= q[3] && q[1] <= r[3] && r[1] <= q[4] && q[2] <= r[4] && q[5] >= 0; });
  }
  /** The copy a box rides with: the one under its middle (the nearest middle if several), or -1. */
  function owner(b) {
    let best = -1, bestDistance = Infinity;
    scene.placements.forEach((p, i) => {
      if (!objectOf(p)) return; const r = rect(p);
      if (b.center[0] < r[0] || b.center[0] > r[2] || b.center[1] < r[1] || b.center[1] > r[3]) return;
      const d = Math.hypot(b.center[0] - p.x, b.center[1] - p.y); if (d < bestDistance) { bestDistance = d; best = i; }
    });
    return best;
  }
  function riders(index) {
    const p = scene.placements[index]; if (!p) return [];
    return scene.supports.filter((b) => owner(b) === index).map((b) => ({ b, x: b.center[0], y: b.center[1], px: p.x, py: p.y }));
  }
  function carry(list, p) { for (const r of list) { r.b.center[0] = Math.round((r.x + p.x - r.px) * 10) / 10; r.b.center[1] = Math.round((r.y + p.y - r.py) * 10) / 10; } }
  function copyBox(b) { return { kind: b.kind, center: b.center.slice(), size: b.size.slice() }; }
  function validBox(b) {
    return b && (b.kind === "blocker" || b.kind === "enforcer") && Array.isArray(b.center) && Array.isArray(b.size) && b.center.length === 3 && b.size.length === 3
      && b.center.every((v) => isFinite(v)) && b.size.every((v) => v >= 0.5 && v <= 2000);
  }
  function selectBox(index) {
    selectedBox = index >= 0 && index < scene.supports.length ? index : -1;
    if (selectedBox >= 0 && selected >= 0) select(-1); else redraw();
    if (android && android.onBoxSelect) android.onBoxSelect(selectedBox);
  }
  /** The nearest box the ray passes through, with its distance along the ray: [index, t]. */
  function pickBox(clientX, clientY) {
    const r = ray(clientX, clientY); let best = -1, bestT = Infinity;
    scene.supports.forEach((b, i) => {
      const q = bounds(b); let t0 = -Infinity, t1 = Infinity;
      for (let k = 0; k < 3; k++) {
        if (Math.abs(r.direction[k]) < 1e-12) { if (r.origin[k] < q[k] || r.origin[k] > q[k + 3]) return; continue; }
        let a = (q[k] - r.origin[k]) / r.direction[k], c = (q[k + 3] - r.origin[k]) / r.direction[k]; if (a > c) [a, c] = [c, a];
        t0 = Math.max(t0, a); t1 = Math.min(t1, c); if (t0 > t1) return;
      }
      if (t1 >= 0 && t0 < bestT) { bestT = t0; best = i; }
    });
    return [best, bestT];
  }

  // ---------------------------------------------------------------- labels over the models
  const tags = document.getElementById("tags"), modeBanner = document.getElementById("mode"), hint = document.getElementById("hint");
  function readable(rgb) { return 0.299 * rgb[0] + 0.587 * rgb[1] + 0.114 * rgb[2] > 0.6 ? "#10181c" : "#ffffff"; }
  function css(rgb) { return "rgb(" + rgb.slice(0, 3).map((c) => Math.round(c * 255)).join(",") + ")"; }
  // Where a model is on screen: the bounding box of its eight corners in CSS px, and whether the box has any front-facing part.
  function screenBox(p, viewProj, width, height) {
    const r = rect(p); let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity, front = true;
    for (let k = 0; k < 8; k++) {
      const c = transform(viewProj, [k & 1 ? r[2] : r[0], k & 2 ? r[3] : r[1], k & 4 ? r[4] : 0], 1);
      if (c[3] <= 0.001) { front = false; continue; }
      const x = (c[0] / c[3] * 0.5 + 0.5) * width, y = (0.5 - c[1] / c[3] * 0.5) * height;
      x0 = Math.min(x0, x); y0 = Math.min(y0, y); x1 = Math.max(x1, x); y1 = Math.max(y1, y);
    }
    return front && isFinite(x0) ? [x0, y0, x1, y1] : null;
  }
  function hit(a, b) { return a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3]; }
  function plainName(object) { return (object.name || "Model").replace(/\.[A-Za-z0-9]{1,5}$/, ""); }
  // One label per model with a problem, or per group of nearby models with the same problem ("2 models overlap"), and one for
  // the selected model. A label sits above its own model, or below it when that would cover another model; for a model whose
  // centre is out of view it is pinned to the nearest edge with an arrow towards it. Tapping a label selects the model and
  // moves the view to it.
  function updateTags(issues, viewProj) {
    const width = canvas.clientWidth, height = canvas.clientHeight, margin = 8;
    // Labels keep out of the banners at the top (lay-flat prompt) and bottom (how-to hint) while they are showing.
    const top0 = modeBanner.style.display === "block" ? modeBanner.offsetHeight + 20 : margin / 2;
    const bottom0 = hint.style.display === "block" ? height - hint.offsetHeight - 20 : height - margin / 2;
    const boxes = scene.placements.map((p) => objectOf(p) ? screenBox(p, viewProj, width, height) : null);
    const centre = (b) => b ? [(b[0] + b[2]) / 2, (b[1] + b[3]) / 2] : null;
    const items = [], grouped = new Set();
    scene.placements.forEach((p, i) => {
      if (issues[i].length === 0 || grouped.has(i) || !objectOf(p)) return;
      const key = issues[i].join(), members = [i]; grouped.add(i);
      scene.placements.forEach((q, j) => {
        if (j === i || grouped.has(j) || issues[j].join() !== key || !boxes[i] || !boxes[j]) return;
        const a = centre(boxes[i]), b = centre(boxes[j]);
        if (Math.hypot(a[0] - b[0], a[1] - b[1]) < 160) { members.push(j); grouped.add(j); }
      });
      const parts = issues[i].map((issue) => advice(issue, members.length));
      items.push({ members, bad: true, target: members.indexOf(selected) >= 0 ? selected : members[0],
        text: "\u26A0 " + parts[0][0] + (parts[0][1] ? ": " + parts[0][1] : "") + (parts.length > 1 ? " (+" + (parts.length - 1) + " more)" : "") });
    });
    if (selected >= 0 && selected < scene.placements.length && issues[selected].length === 0 && objectOf(scene.placements[selected]))
      items.push({ members: [selected], bad: false, target: selected, text: plainName(objectOf(scene.placements[selected])) });
    const placed = []; let used = 0;
    items.forEach((item) => {
      let el = tags.children[used]; if (!el) { el = document.createElement("div"); el.className = "tag"; tags.appendChild(el); }
      used++;
      const colour = item.bad ? theme.problem : theme.selected;
      el.style.background = css(colour); el.style.color = readable(colour); el.style.display = "block"; el.style.transform = "none";
      el.textContent = item.text;
      el.onclick = () => { select(item.target); focusOn(item.members.find((m) => { const c = centre(boxes[m]); return !c || c[0] < 0 || c[0] > width || c[1] < 0 || c[1] > height; }) ?? item.target); };
      // The union of the members' boxes, those in front of the camera.
      const mine = item.members.map((m) => boxes[m]).filter(Boolean);
      const box = mine.length ? [Math.min(...mine.map((b) => b[0])), Math.min(...mine.map((b) => b[1])), Math.max(...mine.map((b) => b[2])), Math.max(...mine.map((b) => b[3]))] : null;
      const c = box ? centre(box) : null, inView = c && c[0] >= 0 && c[0] <= width && c[1] >= 0 && c[1] <= height;
      let w = el.offsetWidth, h = el.offsetHeight, options = [];
      const others = scene.placements.map((q, k) => item.members.indexOf(k) < 0 ? boxes[k] : null).filter(Boolean);
      if (inView) {
        const x = Math.max(margin, Math.min(width - w - margin, c[0] - w / 2));
        options = [[x, box[1] - h - 6], [x, box[3] + 6], [x, box[1] - 2 * h - 12], [x, box[3] + h + 12]];
        if (gimbal.on && !layMode && item.members.includes(selected)) {
          // Keep the clickable name off the tilt rings, especially on a small model.
          const p = scene.placements[selected], r = rect(p);
          const span = handleRadius(r) + 4;
          const top = screenPoint([p.x, p.y, r[4] / 2 + Math.max(span, r[4] / 2 + 8)], viewProj);
          if (top) options.unshift([x, Math.min(box[1], top[1] - 16) - h - 6]);
        }
      } else {
        // Pinned to the edge the model lies towards, with an arrow that way.
        const dx = c ? c[0] - width / 2 : 0, dy = c ? c[1] - height / 2 : height, horizontal = Math.abs(dx) / width >= Math.abs(dy) / height;
        const arrow = horizontal ? (dx > 0 ? "\u2192 " : "\u2190 ") : (dy > 0 ? "\u2193 " : "\u2191 ");
        el.textContent = horizontal && dx < 0 ? arrow.trim() + "\u00A0" + item.text : item.text + "\u00A0" + arrow.trim();
        w = el.offsetWidth; h = el.offsetHeight;
        const along = horizontal ? Math.max(top0, Math.min(bottom0 - h, (c ? c[1] : height / 2) - h / 2)) : Math.max(margin, Math.min(width - w - margin, (c ? c[0] : width / 2) - w / 2));
        for (const shift of [0, h + 6, -(h + 6), 2 * (h + 6), -2 * (h + 6), 3 * (h + 6), -3 * (h + 6)])
          options.push(horizontal ? [dx > 0 ? width - w - margin : margin, along + shift] : [along + shift, dy > 0 ? bottom0 - h : top0]);
      }
      // Clear of every model (a pinned label also keeps off its own model's visible part) and of other labels, if there is room.
      const blockers = inView ? others : others.concat(mine);
      let choice = options.find((o) => { const r = [o[0], o[1], o[0] + w, o[1] + h];
        return r[1] >= top0 && r[3] <= bottom0 && r[0] >= 0 && r[2] <= width && !blockers.some((b) => hit(r, b)) && !placed.some((b) => hit(r, b)); });
      if (!choice) choice = options.find((o) => { const r = [o[0], o[1], o[0] + w, o[1] + h];
        return r[1] >= top0 && r[3] <= bottom0 && r[0] >= 0 && r[2] <= width && !others.some((b) => hit(r, b)); });
      if (!choice) choice = options.find((o) => o[1] >= top0 && o[1] + h <= bottom0) || options[0];
      el.style.left = choice[0] + "px"; el.style.top = choice[1] + "px";
      placed.push([choice[0], choice[1], choice[0] + w, choice[1] + h]);
    });
    while (tags.children.length > used) tags.removeChild(tags.lastChild);
  }
  // Moves the view so the copy is in the middle of it, keeping the zoom and angle.
  function focusOn(index) {
    const p = scene.placements[index]; if (!p || !objectOf(p)) return;
    camera.target = [p.x, p.y, 0]; redraw();
  }
  function showMode(text) { modeBanner.textContent = text || ""; modeBanner.style.display = text ? "block" : "none"; }
  // A short how-to over the plate for the first few visits, gone at the first touch.
  function showHint() {
    let n = 0; try { n = +localStorage.getItem("plateHints") || 0; } catch (e) { }
    if (n >= 3) return;
    try { localStorage.setItem("plateHints", String(n + 1)); } catch (e) { }
    hint.style.whiteSpace = "pre-line";
    hint.textContent = "Drag model to move · Drag bed to orbit\nPinch to zoom · Double-tap to reset";
    hint.style.display = "block";
  }
  function hideHint() { hint.style.display = "none"; }

  // ---------------------------------------------------------------- static geometry
  let plateVao, gridVao, gridCount, excludedVao, towerVao;
  function quad(box, z) { return [box[0], box[1], z, box[2], box[1], z, box[2], box[3], z, box[0], box[1], z, box[2], box[3], z, box[0], box[3], z]; }
  function vao(data) {
    const v = gl.createVertexArray(); gl.bindVertexArray(v);
    const buffer = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, buffer); gl.bufferData(gl.ARRAY_BUFFER, new Float32Array(data), gl.STATIC_DRAW);
    gl.enableVertexAttribArray(0); gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 12, 0); gl.bindVertexArray(null);
    return v;
  }
  function setupBed() {
    const bed = boxOf(scene.bed) || [0, 0, 256, 256];
    plateVao = vao(quad(bed, -0.05));
    const lines = [];
    for (let x = Math.ceil(bed[0] / 10) * 10; x <= bed[2]; x += 10) lines.push(x, bed[1], 0, x, bed[3], 0);
    for (let y = Math.ceil(bed[1] / 10) * 10; y <= bed[3]; y += 10) lines.push(bed[0], y, 0, bed[2], y, 0);
    gridVao = vao(lines); gridCount = lines.length / 3;
    const excluded = boxOf(scene.excluded); excludedVao = excluded ? vao(quad(excluded, 0.02)) : null;
    towerVao = scene.tower ? vao(quad(scene.tower, 0.03)) : null;
    resetView();
  }
  function resetView() {
    const bed = boxOf(scene.bed) || [0, 0, 256, 256];
    camera.yaw = -60; camera.pitch = 38;
    camera.target = [(bed[0] + bed[2]) / 2, (bed[1] + bed[3]) / 2, 0];
    camera.distance = Math.max(bed[2] - bed[0], bed[3] - bed[1]) * 1.25 / Math.tan(camera.fov * Math.PI / 360) / 2;
  }
  function setupMesh(object, buffer) {
    const bytes = new DataView(buffer);
    if (buffer.byteLength < 8 || String.fromCharCode(bytes.getUint8(0), bytes.getUint8(1), bytes.getUint8(2), bytes.getUint8(3)) !== "LKM1")
      throw new Error("Unexpected mesh data");
    const count = bytes.getUint32(4, true);
    const positions = new Float32Array(buffer, 8, count * 9), filament = new Uint8Array(buffer, 8 + count * 36, count);
    const normals = new Float32Array(count * 9), filaments = new Float32Array(count * 3);
    for (let t = 0; t < count; t++) {
      const o = t * 9;
      const ax = positions[o + 3] - positions[o], ay = positions[o + 4] - positions[o + 1], az = positions[o + 5] - positions[o + 2];
      const bx = positions[o + 6] - positions[o], by = positions[o + 7] - positions[o + 1], bz = positions[o + 8] - positions[o + 2];
      let nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx; const l = Math.hypot(nx, ny, nz) || 1;
      nx /= l; ny /= l; nz /= l;
      for (let k = 0; k < 3; k++) { normals[o + k * 3] = nx; normals[o + k * 3 + 1] = ny; normals[o + k * 3 + 2] = nz; filaments[t * 3 + k] = filament[t]; }
    }
    object.positions = positions; object.count = count * 3; object.footprints = {};
    let min = [Infinity, Infinity, Infinity], max = [-Infinity, -Infinity, -Infinity];
    for (let i = 0; i < positions.length; i += 3) for (let k = 0; k < 3; k++) { min[k] = Math.min(min[k], positions[i + k]); max[k] = Math.max(max[k], positions[i + k]); }
    if (!isFinite(min[0])) { min = [0, 0, 0]; max = [0, 0, 0]; }
    object.box = [min, max];
    object.vao = gl.createVertexArray(); gl.bindVertexArray(object.vao);
    [[positions, 0, 3], [normals, 1, 3], [filaments, 2, 1]].forEach(([data, location, size]) => {
      const b = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, b); gl.bufferData(gl.ARRAY_BUFFER, data, gl.STATIC_DRAW);
      gl.enableVertexAttribArray(location); gl.vertexAttribPointer(location, size, gl.FLOAT, false, 0, 0);
    });
    gl.bindVertexArray(null);
  }

  // ---------------------------------------------------------------- drawing
  function colours() {
    const out = new Float32Array(48);
    for (let i = 0; i < 16; i++) {
      const hex = scene.colours[i] || scene.colours[0] || "#F2754E";
      for (let c = 0; c < 3; c++) out[i * 3 + c] = parseInt(hex.substr(1 + 2 * c, 2), 16) / 255;
    }
    return out;
  }
  function render() {
    dirty = false;
    const width = Math.round(canvas.clientWidth * devicePixelRatio), height = Math.round(canvas.clientHeight * devicePixelRatio);
    if (canvas.width !== width || canvas.height !== height) { canvas.width = width; canvas.height = height; }
    gl.viewport(0, 0, width, height);
    gl.clearColor(theme.background[0], theme.background[1], theme.background[2], 1);
    gl.clear(gl.COLOR_BUFFER_BIT | gl.DEPTH_BUFFER_BIT);
    if (!plateVao) return;
    const { view, viewProj } = matrices();
    gl.enable(gl.DEPTH_TEST); gl.depthFunc(gl.LEQUAL); gl.enable(gl.BLEND); gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
    gl.useProgram(flat.p); gl.uniformMatrix4fv(flat.u.uViewProj, false, viewProj);
    gl.uniform4fv(flat.u.uColor, theme.plate); gl.bindVertexArray(plateVao); gl.drawArrays(gl.TRIANGLES, 0, 6);
    if (bedMeshCount) {
      gl.useProgram(surface.p); gl.uniformMatrix4fv(surface.u.uViewProj, false, viewProj);
      gl.bindVertexArray(bedMeshVao); gl.drawArrays(gl.TRIANGLES, 0, bedMeshCount);
      gl.useProgram(flat.p);
    }
    gl.uniform4fv(flat.u.uColor, theme.grid); gl.bindVertexArray(gridVao); gl.drawArrays(gl.LINES, 0, gridCount);
    if (excludedVao) { gl.uniform4fv(flat.u.uColor, theme.excluded); gl.bindVertexArray(excludedVao); gl.drawArrays(gl.TRIANGLES, 0, 6); }
    if (towerVao) { gl.uniform4fv(flat.u.uColor, theme.tower); gl.bindVertexArray(towerVao); gl.drawArrays(gl.TRIANGLES, 0, 6); }
    gl.useProgram(mesh.p); gl.uniformMatrix4fv(mesh.u.uViewProj, false, viewProj); gl.uniformMatrix4fv(mesh.u.uView, false, view);
    gl.uniform3fv(mesh.u.uColors, colours());
    const issues = problems();
    scene.placements.forEach((p, i) => {
      const object = objectOf(p); if (!object || !object.vao) return;
      gl.uniformMatrix4fv(mesh.u.uModel, false, modelMatrix(p));
      gl.uniform1i(mesh.u.uSlot, p.slot || object.slot || 0);   // a filament chosen for this model in the layout wins
      const bad = issues[i].length > 0;
      gl.uniform3fv(mesh.u.uTint, theme.problem);
      gl.uniform1f(mesh.u.uTintAmount, bad ? 1 : 0);
      gl.uniform1f(mesh.u.uPeriod, 18 * devicePixelRatio);
      gl.uniform1f(mesh.u.uOverhang, gimbal.overhangs ? gimbal.overhangCos : 0); gl.uniform3fv(mesh.u.uSupportColor, theme.support);
      gl.bindVertexArray(object.vao); gl.drawArrays(gl.TRIANGLES, 0, object.count);
    });
    // Rings on the bed around the footprints: the selected model in the selection colour, one with a problem in the problem
    // colour (wider), so neither depends on the filament colour of the model itself.
    gl.useProgram(flat.p); gl.uniformMatrix4fv(flat.u.uViewProj, false, viewProj);
    scene.placements.forEach((p, i) => {
      if (!objectOf(p)) return;
      const r = rect(p);
      if (issues[i].length > 0) ring(r, 3.5, 1.8, theme.problem);
      if (i === selected) ring(r, 1.2, 1.8, theme.selected);
    });
    drawBoxes(viewProj);
    drawGimbal(viewProj);
    gl.bindVertexArray(null);
    updateTags(issues, viewProj);
    placeFront(viewProj);
  }
  // "Front" just outside the middle of the bed's front edge (Y = 0 side), so it is clear which way the plate faces.
  const frontLabel = document.getElementById("front");
  function placeFront(viewProj) {
    if (!frontLabel) return;
    const b = boxOf(scene.bed) || [0, 0, 256, 256];
    const c = transform(viewProj, [(b[0] + b[2]) / 2, b[1] - 8, 0], 1);
    if (c[3] <= 0.001) { frontLabel.style.display = "none"; return; }
    const x = (c[0] / c[3] * 0.5 + 0.5) * canvas.clientWidth, y = (0.5 - c[1] / c[3] * 0.5) * canvas.clientHeight;
    const bottom = hint.style.display === "block" ? canvas.clientHeight - hint.offsetHeight - 22 : canvas.clientHeight - 10;
    const inside = x > 24 && x < canvas.clientWidth - 24 && y > 10 && y < bottom;
    frontLabel.style.display = inside ? "block" : "none";
    frontLabel.style.left = x + "px"; frontLabel.style.top = y + "px";
  }
  let ringVao, ringBuffer;
  function ring(r, gap, width, colour) {
    if (!ringVao) {
      ringVao = gl.createVertexArray(); gl.bindVertexArray(ringVao);
      ringBuffer = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, ringBuffer); gl.bufferData(gl.ARRAY_BUFFER, 24 * 3 * 4, gl.DYNAMIC_DRAW);
      gl.enableVertexAttribArray(0); gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 12, 0);
    }
    const x0 = r[0] - gap, y0 = r[1] - gap, x1 = r[2] + gap, y1 = r[3] + gap, w = width, z = 0.08, v = [];
    [[x0 - w, y0 - w, x1 + w, y0], [x0 - w, y1, x1 + w, y1 + w], [x0 - w, y0, x0, y1], [x1, y0, x1 + w, y1]].forEach((q) => v.push(...quad(q, z)));
    gl.bindVertexArray(ringVao); gl.bindBuffer(gl.ARRAY_BUFFER, ringBuffer); gl.bufferSubData(gl.ARRAY_BUFFER, 0, new Float32Array(v));
    gl.uniform4f(flat.u.uColor, colour[0], colour[1], colour[2], 1);
    gl.disable(gl.DEPTH_TEST); gl.drawArrays(gl.TRIANGLES, 0, 24); gl.enable(gl.DEPTH_TEST);
  }
  function redraw() { if (!dirty) { dirty = true; requestAnimationFrame(render); } }
  let boxVao, boxBuffer;
  // Each box see-through (orange: blocker, purple: enforcer, as the support shading), with its edges; the selected one's edges
  // in the selection colour, drawn over everything so a box inside a model can still be found.
  function drawBoxes(viewProj) {
    if (!scene.supports.length) return;
    if (!boxVao) {
      boxVao = gl.createVertexArray(); gl.bindVertexArray(boxVao);
      boxBuffer = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, boxBuffer); gl.bufferData(gl.ARRAY_BUFFER, 60 * 3 * 4, gl.DYNAMIC_DRAW);
      gl.enableVertexAttribArray(0); gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 12, 0);
    }
    gl.useProgram(flat.p); gl.uniformMatrix4fv(flat.u.uViewProj, false, viewProj); gl.bindVertexArray(boxVao); gl.bindBuffer(gl.ARRAY_BUFFER, boxBuffer);
    scene.supports.forEach((b, i) => {
      const q = bounds(b), c = (k) => [k & 1 ? q[3] : q[0], k & 2 ? q[4] : q[1], k & 4 ? q[5] : Math.max(q[2], 0.1)];
      const faces = [[0, 1, 3, 2], [4, 5, 7, 6], [0, 1, 5, 4], [2, 3, 7, 6], [0, 2, 6, 4], [1, 3, 7, 5]], v = [];
      for (const f of faces) for (const k of [f[0], f[1], f[2], f[0], f[2], f[3]]) v.push(...c(k));
      for (const [a, e] of [[0, 1], [1, 3], [3, 2], [2, 0], [4, 5], [5, 7], [7, 6], [6, 4], [0, 4], [1, 5], [2, 6], [3, 7]]) v.push(...c(a), ...c(e));
      gl.bufferSubData(gl.ARRAY_BUFFER, 0, new Float32Array(v));
      const colour = b.kind === "enforcer" ? theme.support : theme.blocker, mine = i === selectedBox;
      gl.depthMask(false); gl.uniform4f(flat.u.uColor, colour[0], colour[1], colour[2], mine ? 0.4 : 0.28); gl.drawArrays(gl.TRIANGLES, 0, 36); gl.depthMask(true);
      const edge = mine ? theme.selected : colour;
      if (mine) gl.disable(gl.DEPTH_TEST);
      gl.uniform4f(flat.u.uColor, edge[0], edge[1], edge[2], 1); gl.drawArrays(gl.LINES, 36, 24);
      if (mine) gl.enable(gl.DEPTH_TEST);
    });
  }

  // ---------------------------------------------------------------- gimbal
  // Handles on the selected model: arrows on the bed move it along X (red) or Y (green), the ring on the bed turns it about
  // Z (blue), the two upright rings tilt it about X and Y, and the yellow square scales it. Tilting is kept as the engine
  // keeps any turn: a face that points down ("down") and a turn about Z.
  const gimbal = { on: true, overhangs: false, overhangCos: Math.cos(30 * Math.PI / 180) };
  const AXIS = { x: [0.9, 0.27, 0.25], y: [0.25, 0.7, 0.3], z: [0.25, 0.5, 0.95], tx: [0.9, 0.27, 0.25], ty: [0.25, 0.7, 0.3], s: [0.95, 0.72, 0.1] };
  let gimbalDrag = null;
  function mul3(a, b) {
    const out = new Array(9);
    for (let r = 0; r < 3; r++) for (let c = 0; c < 3; c++) out[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c];
    return out;
  }
  /** The copy's turn without scale or stretch, model to world, row-major. */
  function orientation(p) {
    const c = Math.cos(p.rotation * Math.PI / 180), s = Math.sin(p.rotation * Math.PI / 180);
    return mul3([c, -s, 0, s, c, 0, 0, 0, 1], layDown(p.down));
  }
  function axisTurn(axis, degrees) {
    const t = degrees * Math.PI / 180, c = Math.cos(t), s = Math.sin(t);
    return axis === "x" ? [1, 0, 0, 0, c, -s, 0, s, c] : [c, 0, s, 0, 1, 0, -s, 0, c];
  }
  /** Stores a turn as the engine takes it: the model direction that ends up facing down, then a turn about Z. */
  function setOrientation(p, M) {
    const down = [-M[6], -M[7], -M[8]], L = layDown(down);
    const Rz = mul3(M, [L[0], L[3], L[6], L[1], L[4], L[7], L[2], L[5], L[8]]);
    let angle = Math.atan2(Rz[3], Rz[0]) * 180 / Math.PI;
    angle = Math.round((((angle % 360) + 540) % 360 - 180) * 10) / 10;
    if (Math.abs(down[0]) < 1e-6 && Math.abs(down[1]) < 1e-6 && down[2] < 0) delete p.down; else p.down = down.map((v) => Math.round(v * 1e5) / 1e5);
    p.rotation = angle;
  }
  function ringPart(kind, C, u, v, r, band) {
    const n = 72, tris = [], pick = [];
    const at = (a, rr) => [0, 1, 2].map((k) => C[k] + (Math.cos(a) * u[k] + Math.sin(a) * v[k]) * rr);
    for (let i = 0; i < n; i++) {
      const a0 = i / n * 2 * Math.PI, a1 = (i + 1) / n * 2 * Math.PI;
      const i0 = at(a0, r - band / 2), o0 = at(a0, r + band / 2), i1 = at(a1, r - band / 2), o1 = at(a1, r + band / 2);
      tris.push(...i0, ...o0, ...o1, ...i0, ...o1, ...i1); pick.push(at(a0, r));
    }
    pick.push(pick[0]);
    return { kind, tris, pick };
  }
  function arrowPart(kind, C, dir, from, to, width) {
    const side = [-dir[1], dir[0]], head = Math.max(width * 3, 5);
    const at = (t, s) => [C[0] + dir[0] * t + side[0] * s, C[1] + dir[1] * t + side[1] * s, C[2]];
    const tris = [];
    for (const sign of [1, -1]) {   // both ways along the axis
      const f = from * sign, b = (to - head) * sign, e = to * sign;
      tris.push(...at(f, -width / 2), ...at(b, -width / 2), ...at(b, width / 2), ...at(f, -width / 2), ...at(b, width / 2), ...at(f, width / 2),
        ...at(b, -head / 2), ...at(e, 0), ...at(b, head / 2));
    }
    return { kind, tris, pick: [at(-to, 0), at(-from, 0), null, at(from, 0), at(to, 0)] };
  }
  function squarePart(kind, C, size) {
    const h = size / 2, q = [C[0] - h, C[1] - h, C[0] + h, C[1] + h];
    return { kind, tris: quad(q, C[2]), pick: [C, C] };
  }
  function pixelSize() {
    return 2 * camera.distance * Math.tan(camera.fov * Math.PI / 360) / Math.max(1, canvas.clientHeight);
  }
  function handleRadius(r) {
    // Keep small parts draggable on phone screens. Use projected CSS pixels so zooming out
    // doesn't collapse the rotation rings and the scale grip into a single touch target.
    const minRadius = Math.min(58, Math.min(canvas.clientWidth, canvas.clientHeight) * 0.18);
    return Math.max(minRadius * pixelSize(), Math.max(r[2] - r[0], r[3] - r[1]) / 2 + 6);
  }
  function gimbalParts(p) {
    const r = rect(p), h = r[4], unit = pixelSize();
    const R = handleRadius(r), band = 3 * unit;
    const stem = R + 6 * unit, tip = stem + Math.max(26 * unit, R * 0.4);
    const grip = (R + 24 * unit) * Math.SQRT1_2;
    const T = Math.max(R, h / 2 + 8), C = [p.x, p.y, h / 2];
    return [
      ringPart("z", [p.x, p.y, 0.15], [1, 0, 0], [0, 1, 0], R, band),
      ringPart("tx", C, [0, 1, 0], [0, 0, 1], T, band),
      ringPart("ty", C, [1, 0, 0], [0, 0, 1], T, band),
      arrowPart("x", [p.x, p.y, 0.25], [1, 0], stem, tip, band * 1.3),
      arrowPart("y", [p.x, p.y, 0.25], [0, 1], stem, tip, band * 1.3),
      squarePart("s", [p.x + grip, p.y - grip, 0.3], 18 * unit),
    ];
  }
  let gimbalVao, gimbalBuffer, gimbalBytes = 0;
  function drawGimbal(viewProj) {
    const p = current(); if (!p || !gimbal.on || layMode || !objectOf(p)) return;
    if (!gimbalVao) {
      gimbalVao = gl.createVertexArray(); gl.bindVertexArray(gimbalVao);
      gimbalBuffer = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, gimbalBuffer);
      gl.enableVertexAttribArray(0); gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 12, 0);
    }
    gl.useProgram(flat.p); gl.uniformMatrix4fv(flat.u.uViewProj, false, viewProj);
    gl.disable(gl.DEPTH_TEST);
    for (const part of gimbalParts(p)) {
      if (gimbalDrag && gimbalDrag.kind !== part.kind) continue;   // while dragging, only the handle in use
      const data = new Float32Array(part.tris);
      gl.bindVertexArray(gimbalVao); gl.bindBuffer(gl.ARRAY_BUFFER, gimbalBuffer);
      if (data.byteLength > gimbalBytes) { gl.bufferData(gl.ARRAY_BUFFER, data, gl.DYNAMIC_DRAW); gimbalBytes = data.byteLength; }
      else gl.bufferSubData(gl.ARRAY_BUFFER, 0, data);
      const c = AXIS[part.kind]; gl.uniform4f(flat.u.uColor, c[0], c[1], c[2], gimbalDrag ? 1 : 0.85);
      gl.drawArrays(gl.TRIANGLES, 0, data.length / 3);
    }
    gl.enable(gl.DEPTH_TEST);
  }
  function screenPoint(q, viewProj) {
    const c = transform(viewProj, q, 1); if (c[3] <= 0.001) return null;
    return [(c[0] / c[3] * 0.5 + 0.5) * canvas.clientWidth, (0.5 - c[1] / c[3] * 0.5) * canvas.clientHeight];
  }
  function segmentDistance(x, y, a, b) {
    const dx = b[0] - a[0], dy = b[1] - a[1], l = dx * dx + dy * dy;
    const t = l < 1e-9 ? 0 : Math.max(0, Math.min(1, ((x - a[0]) * dx + (y - a[1]) * dy) / l));
    return Math.hypot(x - a[0] - t * dx, y - a[1] - t * dy);
  }
  /** The handle under a screen point (within 24 px), or null. */
  function gimbalAt(clientX, clientY) {
    const p = current(); if (!p || !gimbal.on || layMode || !objectOf(p)) return null;
    const box = canvas.getBoundingClientRect(), x = clientX - box.left, y = clientY - box.top, { viewProj } = matrices();
    // Leave a direct-move zone at the pivot even when a tilt ring projects across it.
    const pivot = screenPoint([p.x, p.y, rect(p)[4] / 2], viewProj);
    if (pivot && Math.hypot(x - pivot[0], y - pivot[1]) < 15) return null;
    let best = null, bestDistance = 24;
    for (const part of gimbalParts(p)) {
      const points = part.pick.map((q) => q && screenPoint(q, viewProj));
      for (let i = 0; i < points.length; i++) {
        const a = points[i], b = i + 1 < points.length ? points[i + 1] : points[i];
        if (!a || !b) continue;
        const distance = segmentDistance(x, y, a, b) - (part.kind === "s" ? 8 : 0);   // the square is small: a little more room
        if (distance < bestDistance) { bestDistance = distance; best = part.kind; }
      }
    }
    return best;
  }
  function planeHit(clientX, clientY, C, axis) {
    const r = ray(clientX, clientY);
    if (Math.abs(r.direction[axis]) < 1e-6) return null;
    const t = (C[axis] - r.origin[axis]) / r.direction[axis];
    return t > 0 ? r.origin.map((o, i) => o + r.direction[i] * t) : null;
  }
  /** What the pointer means for the handle: a bed point, an angle (degrees) or a distance; null when it cannot say. */
  function gimbalReading(kind, p, h, clientX, clientY) {
    if (kind === "x" || kind === "y") return onBed(clientX, clientY);
    if (kind === "z") { const q = onBed(clientX, clientY); return q ? Math.atan2(q[1] - p.y, q[0] - p.x) * 180 / Math.PI : null; }
    if (kind === "s") { const q = onBed(clientX, clientY); return q ? Math.hypot(q[0] - p.x, q[1] - p.y) : null; }
    const C = [p.x, p.y, h / 2];
    const q = planeHit(clientX, clientY, C, kind === "tx" ? 0 : 1);
    if (!q) return clientY * -0.5;   // seen edge-on: half a degree per pixel up or down
    return Math.atan2(q[2] - C[2], kind === "tx" ? q[1] - C[1] : q[0] - C[0]) * 180 / Math.PI;
  }
  function wrap(degrees) { return ((degrees % 360) + 540) % 360 - 180; }
  function gimbalStart(kind, clientX, clientY) {
    const p = current(); const h = rect(p)[4];
    const start = Object.assign({}, p); if (p.down) start.down = p.down.slice(); if (p.stretch) start.stretch = p.stretch.slice();
    const reading = gimbalReading(kind, p, h, clientX, clientY);
    if (reading === null) return false;
    gimbalDrag = { kind, start, reading, h, riders: kind === "x" || kind === "y" ? riders(selected) : [] };
    return true;
  }
  function gimbalMove(clientX, clientY) {
    const p = current(); if (!p || !gimbalDrag) return;
    const { kind, start, reading, h } = gimbalDrag, now = gimbalReading(kind, start, h, clientX, clientY);
    if (now === null) return;
    let text = "";
    if (kind === "x") { p.x = Math.round((start.x + now[0] - reading[0]) * 10) / 10; p.y = start.y; text = "X " + p.x.toFixed(1) + " mm"; carry(gimbalDrag.riders, p); }
    else if (kind === "y") { p.y = Math.round((start.y + now[1] - reading[1]) * 10) / 10; p.x = start.x; text = "Y " + p.y.toFixed(1) + " mm"; carry(gimbalDrag.riders, p); }
    else if (kind === "z") { const turn = Math.round(wrap(now - reading) / 5) * 5; p.rotation = wrap(start.rotation + turn); text = "Turn " + turn + "°"; }
    else if (kind === "s") {
      if (reading < 1) return;
      p.scale = Math.max(start.scale / 100, Math.min(start.scale * 100, Number((start.scale * now / reading).toPrecision(3)))); text = "Scale " + Number((p.scale * 100).toPrecision(3)) + " %";
    } else {
      let tilt = Math.round(wrap(now - reading) / 5) * 5; if (kind === "ty") tilt = -tilt;
      setOrientation(p, mul3(axisTurn(kind === "tx" ? "x" : "y", tilt), orientation(start)));
      text = "Tilt about " + (kind === "tx" ? "X" : "Y") + " " + tilt + "°";
    }
    showMode(text); redraw();
  }

  // ---------------------------------------------------------------- picking and dragging
  function ray(clientX, clientY) {
    const rectangle = canvas.getBoundingClientRect();
    const x = (clientX - rectangle.left) / rectangle.width * 2 - 1, y = 1 - (clientY - rectangle.top) / rectangle.height * 2;
    const inverse = invert(matrices().viewProj);
    const near = transform(inverse, [x, y, -1], 1), far = transform(inverse, [x, y, 1], 1);
    const a = near.slice(0, 3).map((v) => v / near[3]), b = far.slice(0, 3).map((v) => v / far[3]);
    return { origin: a, direction: [b[0] - a[0], b[1] - a[1], b[2] - a[2]] };
  }
  // The nearest copy whose (object-space) box the ray passes through.
  function pick(clientX, clientY) {
    const r = ray(clientX, clientY); let best = -1, bestT = Infinity;
    scene.placements.forEach((p, i) => {
      const object = objectOf(p); if (!object || !object.box) return;
      const inverse = invert(modelMatrix(p));
      const o = transform(inverse, r.origin, 1), d = transform(inverse, r.direction, 0);
      let t0 = -Infinity, t1 = Infinity;
      for (let k = 0; k < 3; k++) {
        const lo = object.box[0][k], hi = object.box[1][k];
        if (Math.abs(d[k]) < 1e-12) { if (o[k] < lo || o[k] > hi) return; continue; }
        let a = (lo - o[k]) / d[k], b = (hi - o[k]) / d[k]; if (a > b) [a, b] = [b, a];
        t0 = Math.max(t0, a); t1 = Math.min(t1, b); if (t0 > t1) return;
      }
      if (t1 >= 0 && t0 < bestT) { bestT = t0; best = i; }
    });
    return best;
  }
  // The outward normal, in the mesh's own frame, of the triangle of copy `index` under the screen point, or null.
  function faceAt(clientX, clientY, index) {
    const p = scene.placements[index], object = p && objectOf(p); if (!object) return null;
    const r = ray(clientX, clientY), inverse = invert(modelMatrix(p));
    const o = transform(inverse, r.origin, 1), d = transform(inverse, r.direction, 0), v = object.positions;
    let best = Infinity, normal = null;
    for (let i = 0; i < v.length; i += 9) {
      const e1 = [v[i + 3] - v[i], v[i + 4] - v[i + 1], v[i + 5] - v[i + 2]], e2 = [v[i + 6] - v[i], v[i + 7] - v[i + 1], v[i + 8] - v[i + 2]];
      const h = [d[1] * e2[2] - d[2] * e2[1], d[2] * e2[0] - d[0] * e2[2], d[0] * e2[1] - d[1] * e2[0]];
      const a = e1[0] * h[0] + e1[1] * h[1] + e1[2] * h[2]; if (Math.abs(a) < 1e-12) continue;
      const f = 1 / a, sv = [o[0] - v[i], o[1] - v[i + 1], o[2] - v[i + 2]];
      const u = f * (sv[0] * h[0] + sv[1] * h[1] + sv[2] * h[2]); if (u < 0 || u > 1) continue;
      const q = [sv[1] * e1[2] - sv[2] * e1[1], sv[2] * e1[0] - sv[0] * e1[2], sv[0] * e1[1] - sv[1] * e1[0]];
      const w = f * (d[0] * q[0] + d[1] * q[1] + d[2] * q[2]); if (w < 0 || u + w > 1) continue;
      const t = f * (e2[0] * q[0] + e2[1] * q[1] + e2[2] * q[2]);
      if (t > 0 && t < best) {
        best = t;
        const n = [e1[1] * e2[2] - e1[2] * e2[1], e1[2] * e2[0] - e1[0] * e2[2], e1[0] * e2[1] - e1[1] * e2[0]], l = Math.hypot(...n) || 1;
        normal = n.map((x) => Math.round(x / l * 1e5) / 1e5);
      }
    }
    return normal;
  }
  let layMode = false;
  function onBed(clientX, clientY) {
    const r = ray(clientX, clientY);
    if (Math.abs(r.direction[2]) < 1e-9) return null;
    const t = -r.origin[2] / r.direction[2];
    return t > 0 ? [r.origin[0] + r.direction[0] * t, r.origin[1] + r.direction[1] * t] : null;
  }
  function select(index) {
    selected = index; redraw();
    if (index >= 0 && selectedBox >= 0) { selectedBox = -1; if (android && android.onBoxSelect) android.onBoxSelect(-1); }
    if (android && android.onSelect) android.onSelect(index);
  }

  const pointers = new Map();
  let drag = null, tapStart = null, moved = false, lastTap = 0;
  canvas.addEventListener("pointerdown", (e) => {
    canvas.setPointerCapture(e.pointerId); pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
    moved = false; hideHint();
    if (pointers.size === 1) {
      tapStart = { x: e.clientX, y: e.clientY, t: Date.now() };
      const handle = gimbalAt(e.clientX, e.clientY);
      if (handle && gimbalStart(handle, e.clientX, e.clientY)) { drag = null; redraw(); return; }
      const hit = pick(e.clientX, e.clientY), point = onBed(e.clientX, e.clientY), [box] = pickBox(e.clientX, e.clientY);
      // A box wins over a model behind or around it: boxes often sit inside a model's outline, and the model can be tapped beside it.
      if (box >= 0 && point) {
        if (box !== selectedBox) selectBox(box);
        drag = { box, dx: scene.supports[box].center[0] - point[0], dy: scene.supports[box].center[1] - point[1] };
      } else if (hit >= 0 && point) {
        if (hit !== selected) select(hit);
        drag = { index: hit, dx: scene.placements[hit].x - point[0], dy: scene.placements[hit].y - point[1], riders: riders(hit) };
      } else drag = null;
    } else { drag = null; tapStart = null; if (gimbalDrag) cancelGimbal(); }
  });
  function cancelGimbal() {
    const p = current(); if (p && gimbalDrag) { Object.keys(p).forEach((k) => delete p[k]); Object.assign(p, gimbalDrag.start); carry(gimbalDrag.riders, p); }
    gimbalDrag = null; showMode(""); redraw();
  }
  canvas.addEventListener("pointermove", (e) => {
    if (!pointers.has(e.pointerId)) return;
    const before = [...pointers.values()].map((p) => ({ ...p }));
    pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
    const after = [...pointers.values()];
    if (tapStart && Math.hypot(e.clientX - tapStart.x, e.clientY - tapStart.y) > 8) moved = true;
    if (gimbalDrag && after.length === 1) { if (moved) gimbalMove(e.clientX, e.clientY); return; }
    if (after.length === 1 && drag) {
      if (!moved) return;
      const point = onBed(e.clientX, e.clientY); if (!point) return;
      if (drag.box !== undefined) {
        const b = scene.supports[drag.box]; if (!b) return;
        b.center[0] = Math.round((point[0] + drag.dx) * 10) / 10; b.center[1] = Math.round((point[1] + drag.dy) * 10) / 10;
        showMode((b.kind === "enforcer" ? "Enforcer" : "Blocker") + " at X " + b.center[0].toFixed(1) + ", Y " + b.center[1].toFixed(1) + " mm"); redraw(); return;
      }
      const p = scene.placements[drag.index];
      p.x = Math.round((point[0] + drag.dx) * 10) / 10; p.y = Math.round((point[1] + drag.dy) * 10) / 10;
      carry(drag.riders, p);
      redraw(); return;
    }
    if (after.length === 1) {
      const dx = after[0].x - before[0].x, dy = after[0].y - before[0].y;
      camera.yaw -= dx * 0.35; camera.pitch = Math.max(5, Math.min(89, camera.pitch + dy * 0.35));
    } else if (after.length >= 2) {
      const span = (ps) => Math.hypot(ps[0].x - ps[1].x, ps[0].y - ps[1].y), mid = (ps) => [(ps[0].x + ps[1].x) / 2, (ps[0].y + ps[1].y) / 2];
      const s0 = span(before), s1 = span(after);
      if (s0 > 0 && s1 > 0) camera.distance = Math.max(20, Math.min(3000, camera.distance * s0 / s1));
      const [mx0, my0] = mid(before), [mx1, my1] = mid(after); pan(mx1 - mx0, my1 - my0);
    }
    redraw();
  });
  function pan(dx, dy) {
    const yaw = camera.yaw * Math.PI / 180, pitch = camera.pitch * Math.PI / 180;
    const right = [-Math.sin(yaw), Math.cos(yaw), 0];
    const up = [-Math.sin(pitch) * Math.cos(yaw), -Math.sin(pitch) * Math.sin(yaw), Math.cos(pitch)];
    const scale = camera.distance * 2 * Math.tan(camera.fov * Math.PI / 360) / Math.max(1, canvas.clientHeight);
    for (let i = 0; i < 3; i++) camera.target[i] += (-dx * right[i] + dy * up[i]) * scale;
  }
  function release(e) {
    pointers.delete(e.pointerId);
    if (gimbalDrag) {
      const was = gimbalDrag; gimbalDrag = null; showMode("");
      if (moved) changed(); else redraw();
      tapStart = null; drag = null;
      if (was && android && android.onGimbal) android.onGimbal(was.kind);
      return;
    }
    if (drag && moved) { if (drag.box !== undefined) showMode(""); changed(); }
    else if (tapStart && !moved && Date.now() - tapStart.t < 400 && !(drag && drag.box !== undefined)) {
      const hit = pick(e.clientX, e.clientY);
      if (layMode && hit >= 0) {
        const normal = faceAt(e.clientX, e.clientY, hit);
        if (normal) { scene.placements[hit].down = normal; scene.placements[hit].rotation = 0; layMode = false; showMode(""); select(hit); changed();
          if (android && android.onLayDone) android.onLayDone(true); }
      } else if (hit < 0) {
        select(-1); if (selectedBox >= 0) selectBox(-1);
        const now = Date.now(); if (now - lastTap < 350) resetView(); lastTap = now; redraw();
      }
    }
    drag = null; tapStart = null;
  }
  canvas.addEventListener("pointerup", release);
  canvas.addEventListener("pointercancel", release);
  canvas.addEventListener("wheel", (e) => { e.preventDefault(); camera.distance = Math.max(20, Math.min(3000, camera.distance * Math.exp(e.deltaY * 0.001))); redraw(); }, { passive: false });
  window.addEventListener("resize", redraw);

  // ---------------------------------------------------------------- API for the app
  async function load() {
    try {
      const data = await fetch("/data/scene.json").then((r) => r.json());
      Object.assign(scene, { bed: data.bed, excluded: data.excluded, tower: data.tower || null, height: data.height || 256,
        colours: data.colours || [], placements: data.placements || [], supports: (data.supports || []).filter(validBox) });
      scene.objects = data.objects.map((o) => Object.assign({}, o, { footprints: {} }));
      await Promise.all(scene.objects.map((o, i) => fetch("/data/mesh/" + i).then((r) => r.arrayBuffer()).then((b) => setupMesh(o, b))));
      setupBed(); select(scene.placements.length === 1 ? 0 : -1); changed(); showHint();
      if (android && android.onLoaded) android.onLoaded(scene.objects.length);
    } catch (error) { fail("The layout could not be shown: " + error.message); }
  }
  function current() { return selected >= 0 && selected < scene.placements.length ? scene.placements[selected] : null; }
  const api = {
    load,
    // m: {xs, ys (mm), colours: r, g, b (0..1) per point, rows by Y}, or null to take it away.
    setBedMesh(m) {
      bedMeshCount = 0;
      if (m && Array.isArray(m.xs) && Array.isArray(m.ys) && m.xs.length > 1 && m.ys.length > 1 && Array.isArray(m.colours) && m.colours.length === m.xs.length * m.ys.length * 3) {
        const nx = m.xs.length, ny = m.ys.length, v = [], z = -0.02;
        const at = (i, j) => { const k = (j * nx + i) * 3; v.push(m.xs[i], m.ys[j], z, m.colours[k], m.colours[k + 1], m.colours[k + 2]); };
        for (let j = 0; j + 1 < ny; j++) for (let i = 0; i + 1 < nx; i++) { at(i, j); at(i + 1, j); at(i + 1, j + 1); at(i, j); at(i + 1, j + 1); at(i, j + 1); }
        if (!bedMeshVao) { bedMeshVao = gl.createVertexArray(); bedMeshVao.buffer = gl.createBuffer(); }
        gl.bindVertexArray(bedMeshVao); gl.bindBuffer(gl.ARRAY_BUFFER, bedMeshVao.buffer); gl.bufferData(gl.ARRAY_BUFFER, new Float32Array(v), gl.STATIC_DRAW);
        gl.enableVertexAttribArray(0); gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 24, 0);
        gl.enableVertexAttribArray(1); gl.vertexAttribPointer(1, 3, gl.FLOAT, false, 24, 12);
        gl.bindVertexArray(null); bedMeshCount = v.length / 6;
      }
      redraw();
    },
    // The selected model's footprint, the bed and the other models' footprints, for finding it a flatter spot; "" with none selected.
    spot() {
      const p = current(); if (!p) return "";
      const r = rect(p), others = [];
      scene.placements.forEach((q, i) => { if (i !== selected) others.push(rect(q).slice(0, 4)); });
      return JSON.stringify({ x: p.x, y: p.y, w: r[2] - r[0], d: r[3] - r[1], bed: boxOf(scene.bed) || [0, 0, 256, 256], others });
    },
    setTheme(next) { for (const key of Object.keys(next)) if (key in theme) theme[key] = next[key];
      document.body.style.setProperty("--bg", "rgb(" + theme.background.map((c) => Math.round(c * 255)).join(",") + ")");
      document.body.style.setProperty("--muted", theme.background[0] + theme.background[1] + theme.background[2] < 1.5 ? "#9fb3bb" : "#5a6d76"); redraw(); },
    setPlacements(list) {
      // Arranged: each box goes where its copy went, turned with it.
      const before = scene.placements, rides = scene.supports.map((b) => { const i = owner(b); return i >= 0 ? { b, i, p: Object.assign({}, before[i]) } : null; }).filter(Boolean);
      scene.placements = list;
      if (list.length === before.length) for (const r of rides) {
        const q = list[r.i]; if (!q || q.file !== r.p.file || q.object !== r.p.object) continue;
        const t = ((q.rotation || 0) - (r.p.rotation || 0)) * Math.PI / 180, dx = r.b.center[0] - r.p.x, dy = r.b.center[1] - r.p.y;
        r.b.center[0] = Math.round((q.x + dx * Math.cos(t) - dy * Math.sin(t)) * 10) / 10; r.b.center[1] = Math.round((q.y + dx * Math.sin(t) + dy * Math.cos(t)) * 10) / 10;
        if (Math.abs(Math.sin(t)) > 0.7) r.b.size = [r.b.size[1], r.b.size[0], r.b.size[2]];
      }
      if (selected >= list.length) selected = -1; select(selected); changed();
    },
    setColours(list) { scene.colours = list; redraw(); },
    select(index) { select(index); },
    /** Moves the selected model by a distance in mm, as dragging does: rounded to 0.1 mm, problems checked by changed(). */
    move(dx, dy) { const p = current(); if (!p || !isFinite(dx) || !isFinite(dy)) return; const list = riders(selected); p.x = Math.round((p.x + dx) * 10) / 10; p.y = Math.round((p.y + dy) * 10) / 10; carry(list, p); changed(); },
    rotate(degrees) { const p = current(); if (!p) return; p.rotation = ((p.rotation + degrees) % 360 + 540) % 360 - 180; changed(); },
    setScale(scale) { const p = current(); if (!p || !(scale > 0 && isFinite(scale))) return; p.scale = scale; changed(); },
    /** Per-axis stretch of the selected copy (1 = as is); all three at 1 removes it. */
    setStretch(x, y, z) {
      const p = current(); if (!p || ![x, y, z].every((v) => v > 0 && isFinite(v))) return;
      if (x === 1 && y === 1 && z === 1) delete p.stretch; else p.stretch = [x, y, z];
      changed();
    },
    /** Shrinks the selected copy evenly, if needed, so it fits the bed (2 mm clear of the edges) and the printer's height, and centres it; returns the new scale. */
    fitToBed() {
      const p = current(); if (!p) return 0;
      const bed = boxOf(scene.bed) || [0, 0, 256, 256], r = rect(p);
      const w = r[2] - r[0], d = r[3] - r[1], h = r[4];
      // Only ever shrinks: a model that already fits keeps its size and is just centred.
      const k = Math.min(1, (bed[2] - bed[0] - 4) / Math.max(w, 1e-6), (bed[3] - bed[1] - 4) / Math.max(d, 1e-6), scene.height / Math.max(h, 1e-6));
      if (!(k > 0) || !isFinite(k)) return p.scale;
      p.scale = Math.floor(p.scale * k * 1000) / 1000;
      p.x = (bed[0] + bed[2]) / 2; p.y = (bed[1] + bed[3]) / 2;
      changed(); return p.scale;
    },
    /** The selected copy's own size before it is turned (X, Y, Z in mm): what the per-axis stretch acts on. */
    ownSize() { const p = current(); if (!p) return null; const b = footprint(objectOf(p), Object.assign({}, p, { rotation: 0 })); return [b.w, b.d, b.h]; },
    /** The selected copy's size on the bed now (width, depth, height in mm). */
    size() { const p = current(); if (!p) return null; const r = rect(p); return [r[2] - r[0], r[3] - r[1], r[4]]; },
    duplicate() {
      const p = current(); if (!p) return;
      const r = rect(p), copy = Object.assign({}, p, { x: p.x + (r[2] - r[0]) + 5 });
      if (p.stretch) copy.stretch = p.stretch.slice(); if (p.down) copy.down = p.down.slice();
      const bed = boxOf(scene.bed);
      if (bed && copy.x + (r[2] - r[0]) / 2 > bed[2]) { copy.x = p.x; copy.y = p.y - (r[3] - r[1]) - 5; }
      const list = riders(selected).map((rider) => Object.assign({}, rider, { b: copyBox(rider.b) }));
      carry(list, copy); for (const rider of list) scene.supports.push(rider.b);
      scene.placements.push(copy); select(scene.placements.length - 1); changed();
    },
    remove() {
      if (!current()) return;
      const gone = new Set(riders(selected).map((r) => r.b)); scene.supports = scene.supports.filter((b) => !gone.has(b));
      scene.placements.splice(selected, 1); select(-1); changed();
    },
    /** Adds a support blocker or enforcer on the selected copy (or the first): half its width and depth, its full height. Returns its index. */
    addSupport(kind) {
      if (kind !== "blocker" && kind !== "enforcer") return -1;
      const p = current() || scene.placements.find((q) => objectOf(q)); if (!p) return -1;
      const r = rect(p), w = Math.max(2, Math.round((r[2] - r[0]) / 2)), d = Math.max(2, Math.round((r[3] - r[1]) / 2)), h = Math.max(1, Math.round(r[4] * 10) / 10 + 1);
      scene.supports.push({ kind, center: [p.x, p.y, h / 2], size: [w, d, h] });
      selectBox(scene.supports.length - 1); changed(); return scene.supports.length - 1;
    },
    selectBox(index) { selectBox(index); },
    /** Sets a box's middle and size (mm); refused when out of range. */
    setBox(index, center, size) {
      const b = scene.supports[index]; if (!b) return false;
      const next = { kind: b.kind, center: center.map(Number), size: size.map(Number) };
      if (!validBox(next) || next.center[2] - next.size[2] / 2 < -0.01) return false;
      b.center = next.center; b.size = next.size; changed(); return true;
    },
    setBoxKind(index, kind) { const b = scene.supports[index]; if (!b || (kind !== "blocker" && kind !== "enforcer")) return; b.kind = kind; changed(); },
    removeBox(index) { if (!scene.supports[index]) return; scene.supports.splice(index, 1); selectBox(-1); changed(); },
    /** Where a box's middle is on screen (CSS px), or null: for checks. */
    boxPoint(index) { const b = scene.supports[index]; return b ? screenPoint(b.center, matrices().viewProj) : null; },
    setLayMode(on) { layMode = !!on; showMode(layMode ? "Tap the face of the model that should lie flat on the bed" : ""); },
    upright() { const p = current(); if (!p) return; delete p.down; p.rotation = 0; changed(); },
    resetCamera() { resetView(); redraw(); },
    /** Where a handle of the selected model can be grabbed on screen (CSS px in the canvas), or null: for checks and accessibility tools. */
    handlePoint(kind) {
      const p = current(); if (!p || !gimbal.on || layMode) return null;
      const part = gimbalParts(p).find((q) => q.kind === kind); if (!part) return null;
      const { viewProj } = matrices();
      const points = part.pick.filter((q) => q).map((q) => screenPoint(q, viewProj)).filter((q) => q);
      if (kind === "x" || kind === "y") { const a = points[2], b = points[3]; return a && b ? [(a[0] + b[0]) / 2, (a[1] + b[1]) / 2] : null; }
      return points.reduce((best, q) => !best || q[1] > best[1] ? q : best, null);   // rings: their nearest (lowest on screen) point
    },
    /** Handles on the selected model (move, turn, tilt, scale). */
    setGimbal(on) { gimbal.on = !!on; redraw(); },
    /** Shades the faces that will need support: facing down at less than `angle` degrees from flat (0: off). */
    setOverhangs(angle) { gimbal.overhangs = angle > 0; if (angle > 0) gimbal.overhangCos = Math.cos(Math.min(89, angle) * Math.PI / 180); redraw(); },
    redraw, camera, scene,
  };
  window.plate = api;
  if (android && android.onReady) android.onReady();
})();
