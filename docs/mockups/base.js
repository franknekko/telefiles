// Shared pieces for the Telefiles mockups: paper folders (like PaperFolder.svelte), file icons, rows. All data is made up.
const mix = (a, b, t) => { const h = (c) => { const n = parseInt(c.slice(1), 16); return [n >> 16, (n >> 8) & 255, n & 255] }; const x = h(a), y = h(b); return '#' + x.map((v, i) => Math.round(v + (y[i] - v) * t).toString(16).padStart(2, '0')).join('') }
let fid = 0
function folder(color, size = 40) {
  const id = 'f' + (fid++), dark = mix(color, '#000000', 0.28), light = mix(color, '#ffffff', 0.22)
  return `<svg width="${size}" height="${size}" viewBox="0 0 100 100"><defs>
    <linearGradient id="b${id}" x1="0" y1="20" x2="0" y2="82" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="${mix(dark, '#ffffff', 0.05)}"/><stop offset="1" stop-color="${dark}"/></linearGradient>
    <linearGradient id="g${id}" x1="0" y1="40" x2="0" y2="82" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="${light}"/><stop offset="1" stop-color="${color}"/></linearGradient></defs>
    <path d="M6 28V22Q6 16 13 16H40L48 26H87Q94 26 94 33V73Q94 82 85 82H15Q6 82 6 73Z" fill="url(#b${id})"/>
    <rect x="6" y="40" width="88" height="42" rx="9" fill="url(#g${id})"/><rect x="9" y="41.2" width="82" height="1.2" rx="1" fill="#fff" opacity=".35"/></svg>`
}
const KIND = { pdf: ['PDF', '#d92d20'], mp4: ['MP4', '#7a5af8'], mov: ['MOV', '#7a5af8'], wav: ['WAV', '#0ba5ec'], mp3: ['MP3', '#0ba5ec'], zip: ['ZIP', '#667085'], key: ['KEY', '#f79009'], docx: ['DOC', '#1570ef'], jpg: ['JPG', '#16b364'], txt: ['TXT', '#535862'], post: ['POST', '#181d27'] }
function fileIcon(ext, size = 40) {
  const [label, c] = KIND[ext] || ['FILE', '#667085']
  return `<svg width="${size}" height="${size}" viewBox="0 0 40 40"><path d="M10 3h14l9 9v23a2 2 0 0 1-2 2H10a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z" fill="#fff" stroke="#d5d7da" stroke-width="1.4"/><path d="M24 3v7a2 2 0 0 0 2 2h7" fill="none" stroke="#d5d7da" stroke-width="1.4"/><rect x="2" y="19" width="${label.length * 6.4 + 6}" height="12" rx="2.5" fill="${c}"/><text x="${5}" y="28" font-size="8" font-weight="700" fill="#fff" font-family="Inter,system-ui">${label}</text></svg>`
}
const ic = {
  search: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/></svg>',
  plus: '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"><path d="M12 5v14M5 12h14"/></svg>',
  menu: '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M4 7h16M4 12h16M4 17h16"/></svg>',
  dots: '<svg width="18" height="18" viewBox="0 0 24 24" fill="currentColor"><circle cx="5" cy="12" r="1.8"/><circle cx="12" cy="12" r="1.8"/><circle cx="19" cy="12" r="1.8"/></svg>',
  list: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01"/></svg>',
  grid: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/></svg>',
  play: '<svg width="20" height="20" viewBox="0 0 24 24" fill="currentColor"><path d="M8 5v14l11-7z"/></svg>',
  pause: '<svg width="18" height="18" viewBox="0 0 24 24" fill="currentColor"><rect x="6" y="5" width="4" height="14" rx="1"/><rect x="14" y="5" width="4" height="14" rx="1"/></svg>',
  close: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M6 6l12 12M18 6 6 18"/></svg>',
  down: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M12 4v12M6 11l6 6 6-6M5 20h14"/></svg>',
  filter: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M3 5h18M6 12h12M10 19h4"/></svg>',
}
