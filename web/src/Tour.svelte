<script lang="ts" module>
  export type Step = {
    target?: string        // what is lit up (CSS selector); nothing = the card in the middle
    title: string
    text: string
    task?: string          // what to try now; the step is done when done() turns true
    done?: () => boolean
    practice?: 'drag'      // a small practice field inside the card (nothing real is moved)
    wait?: () => boolean   // the thing can't be used yet (the folders are still being read)
  }
</script>

<script lang="ts">
  import { tr, loc } from './i18n'
  // The tour to try things out: each step lights up one thing and asks you to use it; when you did, it moves on.
  // It runs on the first start (while the folders are read for the first time) and any time from the side bar.
  import { onMount, untrack } from 'svelte'
  import Icon from './Icon.svelte'

  let { steps, loading, paused = false, mac, onstep, onclose }: { steps: Step[]; loading: boolean; paused?: boolean; mac: boolean; onstep?: (i: number) => void; onclose: () => void } = $props()
  let i = $state(0)
  let hole = $state<{ x: number; y: number; w: number; h: number } | null>(null)
  const step = $derived(steps[Math.min(i, steps.length - 1)])
  const last = $derived(i >= steps.length - 1)

  // the task: done by the user (checked again and again, the app's state changes under the tour)
  let practiced = $state({ move: false, copy: false })
  const doneNow = $derived(step.practice === 'drag' ? practiced.move && practiced.copy : step.done ? step.done() : true)
  let shown = $state(false) // the "geschafft" tick, then on to the next step
  let timer = 0
  $effect(() => {
    if (!step.task || !doneNow || untrack(() => shown)) return
    shown = true
    const at = i
    clearTimeout(timer)
    timer = setTimeout(() => { if (i === at && i < steps.length - 1) i++ }, 1100) // not cancelled when shown changes
  })
  onMount(() => () => clearTimeout(timer))
  $effect(() => { const k = i; shown = false; practiced = { move: false, copy: false }; untrack(() => onstep?.(k)) })

  function measure() {
    const el = step?.target ? document.querySelector(step.target) : null
    const r = el?.getBoundingClientRect()
    const h = r && r.width ? { x: r.left - 6, y: r.top - 6, w: r.width + 12, h: r.height + 12 } : null
    if (JSON.stringify(h) !== JSON.stringify(hole)) hole = h
  }
  onMount(() => { measure(); const t = setInterval(measure, 250); return () => clearInterval(t) }) // things move while you use them
  $effect(() => { void i; measure() })

  // the card beside the lit thing (below, above, or to the side), else in the middle
  const pos = $derived.by(() => {
    if (!hole) return 'left:50%;top:50%;transform:translate(-50%,-50%)'
    const W = 360, H = 300
    if (hole.h > innerHeight * 0.6) return 'left:50%;bottom:12px;transform:translateX(-50%)' // a tall area (list, side bar): the card goes below
    const x = Math.max(12, Math.min(innerWidth - W - 12, hole.x + hole.w / 2 - W / 2))
    if (hole.y + hole.h + H + 12 < innerHeight) return `left:${x}px;top:${hole.y + hole.h + 12}px`
    if (hole.y - H - 12 > 0) return `left:${x}px;top:${hole.y - 12}px;transform:translateY(-100%)`
    const side = hole.x + hole.w + W + 24 < innerWidth ? hole.x + hole.w + 12 : Math.max(12, hole.x - W - 12)
    return `left:${side}px;top:${Math.max(12, Math.min(innerHeight - H - 12, hole.y))}px`
  })
  function next() { if (last) onclose(); else i++ }
  function key(e: KeyboardEvent) {
    if (paused) return
    if (e.key === 'Escape') { e.stopPropagation(); onclose() }
  }

  // practice field: a file and two folders; dragging moves, with ⌘/Strg (or ⌥) it copies – like in the app
  let pFile = $state<'here' | 'a' | 'b'>('here')
  let pCopies = $state(0)
  let over = $state('')
  let note = $state('')
  function pDrop(e: DragEvent, to: 'a' | 'b') {
    e.preventDefault(); over = ''
    const copy = e.altKey || (mac ? e.metaKey : e.ctrlKey)
    if (copy) { pCopies++; practiced.copy = true; note = tr('Kopiert – die Datei bleibt auch hier.') }
    else {
      pFile = to; practiced.move = true; note = tr('Verschoben – die Datei ist jetzt im Ordner.')
      if (!practiced.copy) setTimeout(() => { pFile = 'here'; note = tr('Jetzt noch einmal ziehen – diesmal mit {0} gedrückt.', mac ? '⌘' : 'Strg') }, 1400)
    }
  }
  function pOver(e: DragEvent, to: string) { e.preventDefault(); over = to; e.dataTransfer!.dropEffect = e.altKey || (mac ? e.metaKey : e.ctrlKey) ? 'copy' : 'move' }
</script>

<svelte:window onkeydowncapture={key} />

{#if !paused}
<div class="tour" class:free={!!step.task}>
  {#if hole}<div class="hole" class:pulse={!!step.task && !doneNow} style:left="{hole.x}px" style:top="{hole.y}px" style:width="{hole.w}px" style:height="{hole.h}px"></div>
  {:else}<div class="dim"></div>{/if}
  <div class="card" style={pos} role="dialog" aria-modal="false" aria-labelledby="tourT">
    <div class="prog" aria-hidden="true">{#each steps as _, k}<span class:on={k <= i}></span>{/each}</div>
    <h2 id="tourT">{step.title}</h2>
    <p>{step.text}</p>
    {#if step.practice === 'drag'}
      <div class="practice">
        <div class="pzone">
          {#if pFile === 'here'}<span class="pfile" draggable="true" role="listitem" ondragstart={(e) => e.dataTransfer?.setData('text/plain', 'demo')}><Icon name="doc" size={16} />{tr('Urlaub.jpg')}</span>{/if}
          {#each { length: pCopies } as _}<span class="pfile ghost"><Icon name="doc" size={16} />Kopie</span>{/each}
        </div>
        {#each [['a', tr('Fotos')], ['b', 'Archiv']] as [id, name] (id)}
          <div class="pfolder" class:over={over === id} role="listitem" ondragover={(e) => pOver(e, id)} ondragleave={() => (over = '')} ondrop={(e) => pDrop(e, id as 'a' | 'b')}>
            <Icon name="folder" size={18} />{name}{#if pFile === id}<small>· {tr('Urlaub.jpg')}</small>{/if}
          </div>
        {/each}
      </div>
      <ul class="checks">
        <li class:ok={practiced.move}>{tr('Einfach ziehen = verschieben')}</li>
        <li class:ok={practiced.copy}>Mit {mac ? '⌘' : 'Strg'} gedrückt ziehen = kopieren</li>
      </ul>
      {#if note}<p class="note">{note}</p>{/if}
    {/if}
    {#if step.task}
      {#if !doneNow && step.wait?.()}<p class="wait"><span class="spin"></span>{tr('Gleich verfügbar – deine Ordner werden noch geladen …')}</p>{/if}
      <p class="task" class:ok={doneNow}><span class="tick">{#if doneNow}<Icon name="check" size={14} />{/if}</span>{doneNow ? tr('Geschafft!') : step.task}</p>
    {/if}
    {#if last && loading}<p class="wait"><span class="spin"></span>{tr('Deine Ordner werden noch geladen …')}</p>{/if}
    <div class="row">
      {#if !last}<button class="skip" onclick={onclose}>{tr('Rundgang beenden')}</button>{/if}
      {#if i > 0}<button onclick={() => i--}>{tr('Zurück')}</button>{/if}
      <button class="primary" onclick={next}>{last ? tr('Los geht’s') : step.task && !doneNow ? tr('Überspringen') : tr('Weiter')}</button>
    </div>
  </div>
</div>
{/if}

<style>
  /* the page stays usable during a step with a task: only the card takes clicks */
  .tour { position: fixed; inset: 0; z-index: 50; }
  .tour.free { pointer-events: none; }
  .tour.free .card { pointer-events: auto; }
  .dim { position: absolute; inset: 0; background: rgb(0 0 0 / .55); }
  .hole { position: absolute; border-radius: 12px; box-shadow: 0 0 0 9999px rgb(0 0 0 / .5), 0 0 0 2px #fff inset; transition: all .22s ease; pointer-events: none; }
  .tour.free .hole { box-shadow: 0 0 0 9999px rgb(0 0 0 / .32), 0 0 0 2px var(--primary, #2aabee); }
  .hole.pulse { animation: pulse 1.6s ease-in-out infinite; }
  @keyframes pulse { 50% { outline: 6px solid rgb(42 171 238 / .35); outline-offset: 2px; } }
  .card { position: absolute; width: min(360px, calc(100vw - 24px)); background: var(--card); color: var(--fg); border-radius: 14px; padding: 14px 18px; box-shadow: 0 20px 50px rgb(0 0 0 / .3); }
  .prog { display: flex; gap: 4px; margin-bottom: 10px; }
  .prog span { flex: 1; height: 3px; border-radius: 2px; background: var(--line); }
  .prog span.on { background: var(--primary, #2aabee); }
  h2 { margin: 0 0 6px; font-size: 17px; }
  p { margin: 0 0 10px; font-size: 14px; line-height: 1.5; color: var(--fg2); }
  .task { display: flex; gap: 8px; align-items: flex-start; padding: 8px 10px; border-radius: 10px; background: var(--hover); color: var(--fg); font-weight: 600; }
  .task.ok { background: #dcfae6; color: #067647; }
  .tick { flex: none; width: 18px; height: 18px; margin-top: 1px; border-radius: 50%; border: 2px solid currentColor; display: grid; place-items: center; }
  .task.ok .tick { background: #17b26a; border-color: #17b26a; color: #fff; }
  .practice { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; margin: 4px 0 10px; }
  .pzone { grid-column: 1 / -1; min-height: 40px; display: flex; flex-wrap: wrap; gap: 6px; padding: 6px; border: 1px dashed var(--line); border-radius: 10px; }
  .pfile { display: inline-flex; align-items: center; gap: 6px; padding: 6px 10px; border-radius: 8px; background: var(--hover); font-size: 13px; cursor: grab; user-select: none; }
  .pfile.ghost { opacity: .6; cursor: default; }
  .pfolder { display: flex; align-items: center; gap: 6px; padding: 12px 10px; border-radius: 10px; border: 1px solid var(--line); font-size: 13px; font-weight: 600; }
  .pfolder small { font-weight: 400; color: var(--muted); }
  .pfolder.over { border-color: var(--primary, #2aabee); background: rgb(42 171 238 / .1); }
  .checks { list-style: none; margin: 0 0 8px; padding: 0; font-size: 13px; color: var(--muted); }
  .checks li::before { content: '○ '; }
  .checks li.ok { color: #067647; }
  .checks li.ok::before { content: '✓ '; }
  .note { font-size: 13px; color: var(--muted); }
  .wait { display: flex; align-items: center; gap: 8px; color: var(--muted); }
  .spin { width: 14px; height: 14px; border: 2px solid var(--line); border-top-color: var(--primary, #2aabee); border-radius: 50%; animation: r .8s linear infinite; }
  @keyframes r { to { transform: rotate(360deg); } }
  .row { display: flex; gap: 8px; justify-content: flex-end; flex-wrap: wrap; }
  .skip { margin-right: auto; border: 0; background: none; box-shadow: none; color: var(--muted); padding-left: 0; }
  @media (prefers-reduced-motion: reduce) { .hole { transition: none; } .hole.pulse, .spin { animation: none; } }
</style>
