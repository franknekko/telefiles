<script lang="ts">
  // The Android app's paper folder (Grain.kt › PaperFolder) as SVG: back panel with tab, lighter front,
  // and the older its newest post, the more it yellows, wears, stains, scratches and tears.
  let { color, size = 40, last, seed = 0 }: { color: string; size?: number; last?: number; seed?: number } = $props()

  const hex = (c: string) => { const n = parseInt(c.slice(1), 16); return [n >> 16, (n >> 8) & 255, n & 255] }
  const mix = (a: string, b: string, t: number) => { const x = hex(a), y = hex(b); return '#' + x.map((v, i) => Math.round(v + (y[i] - v) * t).toString(16).padStart(2, '0')).join('') }
  // same curve as Android: 0 new … 1 after ~2 years without a post
  const age = $derived(last == null ? 0.3 : Math.sqrt(Math.min(1, Math.max(0, (Date.now() / 1000 - last) / 86400 / 700))))
  function rng(s: number) { let a = (Math.abs(s) % 2147483647) || 1; return () => ((a = (a * 48271) % 2147483647) / 2147483647) }
  const uid = $props.id()

  const L = 6, R = 94, TOP = 20, BOT = 82, FT = 40
  const back = 'M6 28V22Q6 16 13 16H40L48 26H87Q94 26 94 33V73Q94 82 85 82H15Q6 82 6 73Z'
  const v = $derived.by(() => {
    const c = mix(color, '#9a8666', age * 0.38)
    const r = rng(seed * 7919 + 13)
    const stains = Array.from({ length: age > 0.12 ? Math.floor(age * 4) + 1 : 0 }, () => ({ r: 6 + r() * 10, x: L + (R - L) * r(), y: FT + (BOT - FT) * r() }))
    const scratches = Array.from({ length: age > 0.12 ? Math.floor(age * 9) : 0 }, () => {
      const x = L + (R - L) * (0.1 + 0.8 * r()), y = FT + (BOT - FT) * (0.1 + 0.8 * r())
      return { x, y, x2: x + 8 + 14 * r(), y2: y + (r() - 0.5) * 12 }
    })
    // torn corners: an irregular line across the corner, cut out of the whole folder
    const tears: string[] = []
    const torn = new Set<number>()
    if (age > 0.45) for (let t = 0; t < (age > 0.8 ? 2 : 1); t++) {
      const corner = (seed + t) & 3; torn.add(corner)
      const cx = corner & 1 ? R : L, cy = corner & 2 ? BOT : FT, sx = cx === L ? 1 : -1, sy = cy === FT ? 1 : -1
      const rad = 8 + 10 * age, m = 25, q = rng(seed * 31 + t * 977 + 5)
      const P = (x: number, y: number) => `${(cx + sx * x).toFixed(1)} ${(cy + sy * y).toFixed(1)}`
      let off = 0, d = ''
      for (let i = 0; i <= 16; i++) {
        const u = i / 16; off = off * 0.55 + (q() - 0.5) * rad * 0.28
        const b = -rad * 0.16 * Math.sin(Math.PI * u)
        d += (i ? 'L' : 'M') + P(rad * u + (off + b) * 0.7, rad * (1 - u) + (off + b) * 0.7)
      }
      tears.push(d + 'L' + P(rad + m * 0.3, -m) + 'L' + P(-m, -m) + 'L' + P(-m, rad + m * 0.3) + 'Z')
    }
    return { c, dark: mix(c, '#000000', 0.28), light: mix(c, '#ffffff', 0.22), stains, scratches, tears, dogEar: age > 0.55 && !torn.has(3) }
  })
</script>

<svg width={size} height={size} viewBox="0 0 100 100" aria-hidden="true" class="pf">
  <defs>
    <linearGradient id="b{uid}" x1="0" y1={TOP} x2="0" y2={BOT} gradientUnits="userSpaceOnUse"><stop offset="0" stop-color={mix(v.dark, '#ffffff', 0.05)} /><stop offset="1" stop-color={v.dark} /></linearGradient>
    <linearGradient id="f{uid}" x1="0" y1={FT} x2="0" y2={BOT} gradientUnits="userSpaceOnUse"><stop offset="0" stop-color={v.light} /><stop offset="1" stop-color={v.c} /></linearGradient>
    <mask id="m{uid}"><rect width="100" height="100" fill="#fff" />{#each v.tears as t}<path d={t} fill="#000" />{/each}</mask>
    <clipPath id="c{uid}"><path d={back} /></clipPath>
  </defs>
  <g mask="url(#m{uid})">
    <path d={back} fill="url(#b{uid})" />
    <rect x={L} y={FT} width={R - L} height={BOT - FT} rx="9" fill="url(#f{uid})" />
    <rect x={L + 3} y={FT + 1.2} width={R - L - 6} height="1.2" rx="1" fill="#fff" opacity={0.35 * (1 - age * 0.8)} />
    <g clip-path="url(#c{uid})">
      <rect x={L} y={FT} width={R - L} height={BOT - FT} rx="9" fill="none" stroke="#3e2f1c" stroke-opacity={0.22 * age} stroke-width="2.2" />
      {#each v.stains as s}<circle cx={s.x} cy={s.y} r={s.r} fill="#5b4426" opacity={0.07 + 0.08 * age} />{/each}
      {#each v.scratches as s}
        <line x1={s.x} y1={s.y} x2={s.x2} y2={s.y2} stroke="#fff" stroke-opacity={0.18 + 0.2 * age} stroke-width="0.9" />
        <line x1={s.x} y1={s.y + 1.2} x2={s.x2} y2={s.y2 + 1.2} stroke="#000" stroke-opacity="0.12" stroke-width="0.7" />
      {/each}
      {#if v.dogEar}<path d="M{R} {BOT - 12}L{R - 12} {BOT}H{R}Z" fill="#000" opacity="0.18" />{/if}
    </g>
  </g>
</svg>

<style>
  .pf { filter: drop-shadow(0 .5px .6px rgb(0 0 0 / .07)); flex: none; }
</style>
