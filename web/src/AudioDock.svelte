<script lang="ts">
  import { tr, loc } from './i18n'
  import Icon from './Icon.svelte'
  import { audio, toggle, seekFrac, skip, next, prev, hasNext, hasPrev, isLong, setSpeed, close, SPEEDS } from './audio.svelte'

  let width = $state(600)
  // thin rounded bars, the played part dark; without a waveform a plain line
  const bars = $derived.by(() => {
    const n = Math.max(24, Math.floor(width / 4))
    const p = audio.peaks
    if (!p?.length) return null
    return Array.from({ length: n }, (_, i) => { let mx = 0; for (let j = Math.floor((i * p.length) / n); j < Math.floor(((i + 1) * p.length) / n); j++) mx = Math.max(mx, p[j]); return Math.max(0.06, mx) })
  })
  const frac = $derived(audio.dur ? audio.pos / audio.dur : 0)
  const t = (s: number) => { s = Math.max(0, Math.floor(s)); const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), x = String(s % 60).padStart(2, '0'); return h ? `${h}:${String(m).padStart(2, '0')}:${x}` : `${m}:${x}` }
  const sp = (v: number) => String(v).replace('.', ',') + '×'
  function seek(e: PointerEvent) { const r = (e.currentTarget as HTMLElement).getBoundingClientRect(); seekFrac(Math.min(1, Math.max(0, (e.clientX - r.left) / r.width))) }
  function keys(e: KeyboardEvent) { if (e.key === 'ArrowRight') skip(10); if (e.key === 'ArrowLeft') skip(-10) }
  const n = $derived(audio.queue.findIndex((x) => x.key === audio.cur?.key))
</script>

{#if audio.cur}
  <div class="dock" role="region" aria-label={tr('Audio')}>
    <div class="top">
      <span class="note"><Icon name="audio" size={18} /></span>
      <div class="ti"><strong>{audio.cur.title}</strong>{#if audio.queue.length > 1}<small>{n + 1} von {audio.queue.length}</small>{/if}</div>
      <button class="icon" onclick={close} aria-label={tr('Player schließen')}><Icon name="close" size={18} /></button>
    </div>
    <div class="wave" bind:clientWidth={width} role="slider" tabindex="0" aria-label={tr('Position')} aria-valuemin={0} aria-valuemax={Math.round(audio.dur)} aria-valuenow={Math.round(audio.pos)} aria-valuetext={t(audio.pos)}
      onpointerdown={seek} onkeydown={keys}>
      {#if bars}
        <svg width="100%" height="40" viewBox="0 0 {bars.length * 4} 40" preserveAspectRatio="none" aria-hidden="true">
          {#each bars as b, i}<rect x={i * 4 + 0.5} y={20 - b * 18} width="2.5" height={Math.max(2, b * 36)} rx="1.25" fill={i / bars.length < frac ? 'var(--fg)' : 'var(--line2)'} />{/each}
        </svg>
      {:else}
        <div class="line"><div style="width: {frac * 100}%"></div></div>
      {/if}
    </div>
    <div class="ctl">
      <span class="tm">{t(audio.pos)}</span>
      <div class="btns">
        {#if isLong()}<button class="icon" onclick={() => skip(-15)} aria-label={tr('15 Sekunden zurück')} title="−15 s"><span class="sk">−15</span></button>
        {:else}<button class="icon" onclick={prev} disabled={!hasPrev() && audio.pos < 5} aria-label={tr('Vorheriges')}><Icon name="prevT" size={20} /></button>{/if}
        <button class="playBtn" onclick={toggle} aria-label={audio.playing ? tr('Pause') : tr('Abspielen')}>
          {#if audio.loading && !audio.playing}<span class="spin"></span>{:else}<Icon name={audio.playing ? 'pause' : 'play'} size={20} fill />{/if}
        </button>
        {#if isLong()}<button class="icon" onclick={() => skip(30)} aria-label={tr('30 Sekunden vor')} title="+30 s"><span class="sk">+30</span></button>
        {:else}<button class="icon" onclick={next} disabled={!hasNext()} aria-label={tr('Nächstes')}><Icon name="nextT" size={20} /></button>{/if}
      </div>
      <span class="tm r">{#if isLong()}<select aria-label={tr('Geschwindigkeit')} value={audio.speed} onchange={(e) => setSpeed(Number(e.currentTarget.value))}>{#each SPEEDS as v}<option value={v}>{sp(v)}</option>{/each}</select>{/if}{t(audio.dur)}</span>
    </div>
    {#if audio.err}<p class="err">{audio.err}</p>{/if}
  </div>
{/if}

<style>
  .dock { position: fixed; right: 16px; bottom: calc(16px + env(safe-area-inset-bottom)); width: min(420px, calc(100% - 32px)); background: var(--card); border: 1px solid var(--line); border-radius: 16px; padding: 12px 14px 10px; z-index: 7; box-shadow: var(--lg); --line2: color-mix(in srgb, var(--muted2) 35%, transparent); }
  .top { display: flex; align-items: center; gap: 10px; }
  .note { width: 32px; height: 32px; border-radius: 8px; display: grid; place-items: center; background: color-mix(in srgb, #7f56d9 12%, transparent); color: #7f56d9; flex: none; }
  .ti { flex: 1; min-width: 0; display: grid; }
  .ti strong { font-size: 14px; font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .ti small { font-size: 12px; color: var(--muted); }
  .wave { margin: 10px 0 4px; height: 40px; cursor: pointer; touch-action: none; display: grid; align-items: center; border-radius: 6px; }
  .line { height: 4px; border-radius: 2px; background: var(--line2); overflow: hidden; }
  .line div { height: 100%; background: var(--fg); }
  .ctl { display: grid; grid-template-columns: 1fr auto 1fr; align-items: center; }
  .tm { font-size: 12px; color: var(--muted); font-variant-numeric: tabular-nums; display: flex; gap: 8px; align-items: center; }
  .tm.r { justify-content: flex-end; }
  .btns { display: flex; align-items: center; gap: 6px; }
  .playBtn { width: 44px; height: 44px; border-radius: 50%; padding: 0; display: grid; place-items: center; background: var(--fg); color: var(--card); border: 0; }
  .playBtn:hover { background: var(--fg2); }
  .sk { font-size: 13px; font-weight: 700; }
  select { font: inherit; font-size: 12px; font-weight: 600; border: 1px solid var(--line); border-radius: 6px; background: var(--card); color: var(--fg); padding: 2px 4px; }
  .spin { width: 18px; height: 18px; border: 2px solid color-mix(in srgb, var(--card) 40%, transparent); border-top-color: var(--card); border-radius: 50%; animation: r .8s linear infinite; }
  @keyframes r { to { transform: rotate(360deg); } }
  .err { margin: 4px 0 0; color: var(--danger); font-size: 13px; }
  @media (max-width: 767px) { .dock { left: 8px; right: 8px; width: auto; bottom: calc(8px + env(safe-area-inset-bottom)); } }
</style>
