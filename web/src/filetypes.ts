import { tr } from './i18n'
// What kind of file a name is: colour, the sign on its icon, the label, and the filter tab it belongs to.
export type Cat = 'doc' | 'pdf' | 'image' | 'video' | 'audio' | 'zip' | 'other' | 'post'
const TYPES: [RegExp, string, string, Cat][] = [
  [/^pdf$/, '#D92D20', 'pdf', 'pdf'],
  [/^(docx?|odt|rtf|pages)$/, '#155EEF', 'lines', 'doc'],
  [/^(xlsx?|xlsm|csv|ods|numbers)$/, '#079455', 'grid', 'doc'],
  [/^(pptx?|key|odp)$/, '#E62E05', 'slides', 'doc'],
  [/^(zip|rar|7z|tar|gz|tgz|bz2|xz|z\d\d)$/, '#B54708', 'zip', 'zip'],
  [/^(jpe?g|png|gif|webp|heic|heif|bmp|tiff?|svg|avif|raw|cr2|nef|dng)$/, '#0BA5EC', 'image', 'image'],
  [/^(mp4|mov|m4v|mkv|avi|webm|wmv|mts|3gp)$/, '#DD2590', 'play', 'video'],
  [/^(mp3|wav|m4a|aac|flac|ogg|oga|opus|aiff?|wma|mid)$/, '#7F56D9', 'note', 'audio'],
  [/^(apk|aab|xapk)$/, '#16B364', 'android', 'other'],
  [/^(dmg|pkg|exe|msi|app|deb|ipa)$/, '#344054', 'box', 'other'],
  [/^(js|ts|jsx|tsx|json|html?|css|py|swift|kt|java|c|cpp|h|sh|rb|go|rs|php|xml|ya?ml|sql)$/, '#444CE7', 'code', 'doc'],
  [/^(txt|md|log|rtfd|nfo)$/, '#667085', 'lines', 'doc'],
  [/^(rpp|als|flp|logicx|ptx|cpr|band|sesx)$/, '#0E9384', 'wave', 'other'],
  [/^(drp|drt|prproj|aep|fcpx|fcpbundle|veg|mlt|braw)$/, '#BA24D5', 'film', 'other'],
  [/^(psd|ai|fig|sketch|xd|indd|afdesign|afphoto|procreate)$/, '#2E90FA', 'pen', 'image'],
  [/^(ttf|otf|woff2?)$/, '#4E5BA6', 'font', 'other'],
  [/^(epub|mobi|azw3?|fb2|djvu)$/, '#CA8504', 'book', 'doc'],
  [/^(eml|msg|vcf|ics)$/, '#06AED4', 'mail', 'doc'],
]
export const extOf = (name: string) => (name.match(/\.([a-z0-9]{1,8})$/i)?.[1] ?? '').toLowerCase()
/** kind: the item's icon ('photo', 'video', 'audio', …) or 'post'. */
export function typeOf(name: string, kind: string): { c: string; sign: string; label: string; cat: Cat } {
  if (kind === 'post') return { c: '#475467', sign: 'post', label: '', cat: 'post' }
  const ext = extOf(name)
  const hit = TYPES.find(([re]) => re.test(ext))
  if (hit) return { c: hit[1], sign: hit[2], label: ext.toUpperCase().slice(0, 4), cat: hit[3] }
  if (kind === 'photo') return { c: '#0BA5EC', sign: 'image', label: 'JPG', cat: 'image' }
  if (kind === 'video') return { c: '#DD2590', sign: 'play', label: 'MP4', cat: 'video' }
  if (kind === 'audio') return { c: '#7F56D9', sign: 'note', label: 'AUDIO', cat: 'audio' }
  return { c: '#667085', sign: 'blank', label: ext.toUpperCase().slice(0, 4), cat: 'other' }
}
export const CATS: [Cat | 'all', string][] = [['all', tr('Alle')], ['doc', tr('Dokumente')], ['pdf', 'PDFs'], ['image', tr('Bilder')], ['video', tr('Videos')], ['audio', tr('Audio')], ['zip', 'ZIP'], ['post', tr('Posts')], ['other', tr('Andere')]]
