<script lang="ts">
  // A page with a coloured label of its type and a small sign of what is inside: every kind of file looks different.
  let { name = '', kind = '', size = 40 }: { name?: string; kind?: string; size?: number } = $props()

  import { typeOf } from './filetypes'
  const t = $derived(typeOf(name, kind))
  const S: Record<string, string> = {
    pdf: 'M15 9h10M15 12.5h10M15 16h6',
    lines: 'M14 9h12M14 12.5h12M14 16h8',
    grid: 'M14 8h12v9H14zM14 12.5h12M20 8v9',
    slides: 'M14 8h12v8H14zM20 16v2.5M17.5 18.5h5',
    zip: 'M20 4v2M20 8v2M20 12v2M18.5 15h3v3h-3z',
    image: 'M14 8h12v9H14zM14 15l3.5-3.5 3 3 2-2 3.5 3.5M22.5 10.5h.01',
    play: 'M17.5 8.5v8l6.5-4z',
    note: 'M18.5 16.5V8.5l6-1.5v8M18.5 16.5a1.6 1.6 0 1 1-3.2 0 1.6 1.6 0 0 1 3.2 0zM24.5 15a1.6 1.6 0 1 1-3.2 0 1.6 1.6 0 0 1 3.2 0z',
    android: 'M15.5 16v-3.5a4.5 4.5 0 0 1 9 0V16zM17 7.5l1 1.5M23 7.5l-1 1.5M18.3 13h.01M21.7 13h.01',
    box: 'M20 7l5.5 3v6L20 19l-5.5-3v-6zM14.5 10l5.5 3 5.5-3M20 13v6',
    code: 'M17 9l-3 3.5 3 3.5M23 9l3 3.5-3 3.5M21 8l-2 9',
    wave: 'M13.5 12.5h1.5l1.5-4 2 8 2-10 2 9 1.5-3h2.5',
    film: 'M14 8h12v9H14zM16.5 8v9M23.5 8v9M14 12.5h2.5M23.5 12.5H26',
    pen: 'M20 7l5 5-3 5h-4l-3-5zM20 7v5M18 17h4',
    font: 'M15 17l5-10 5 10M16.8 13.5h6.4',
    book: 'M14 8.5c2-1 4-1 6 0v9c-2-1-4-1-6 0zM20 8.5c2-1 4-1 6 0v9c-2-1-4-1-6 0z',
    mail: 'M14 9h12v8H14zM14 9l6 4.5 6-4.5',
    post: 'M14 9h12M14 12.5h12M14 16h8',
    blank: '',
  }
</script>

<svg width={size} height={size} viewBox="0 0 40 40" aria-hidden="true" class="fi">
  <path d="M7.75 4A3.25 3.25 0 0 1 11 .75h16L35.25 9v27A3.25 3.25 0 0 1 32 39.25H11A3.25 3.25 0 0 1 7.75 36z" fill="var(--card)" stroke="var(--fiLine, #d5d7da)" stroke-width="1.5" />
  <path d="M27 .75V6a3 3 0 0 0 3 3h5.25" fill="none" stroke="var(--fiLine, #d5d7da)" stroke-width="1.5" />
  {#if t.sign !== 'blank'}<path d={S[t.sign]} transform="translate(1.5 4)" fill="none" stroke={t.c} stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />{/if}
  {#if t.label}
    {@const w = 7 + t.label.length * 5.4}
    <rect x="1" y="22" width={w} height="12" rx="2.5" fill={t.c} />
    <text x={1 + w / 2} y="30.6" text-anchor="middle" font-size="7.6" font-weight="700" fill="#fff" font-family="system-ui, -apple-system, sans-serif" letter-spacing=".2">{t.label}</text>
  {:else if t.sign === 'post'}
    <rect x="1" y="22" width="14" height="12" rx="2.5" fill={t.c} /><path d="M4.5 25.5h7M4.5 28h7M4.5 30.5h4" stroke="#fff" stroke-width="1.2" stroke-linecap="round" />
  {/if}
</svg>

<style>.fi { flex: none; }</style>
