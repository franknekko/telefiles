// Languages: the German text is the key, other languages look it up (missing ones simply stay German).
// The language follows the browser (German → German, anything else → English) unless chosen in the menu.
// Device-local on purpose (localStorage): two people may share a Telegram account in different languages.
import en from './lang/en.json'

export type Lang = 'de' | 'en'
export const LANGS: { id: Lang; name: string }[] = [{ id: 'de', name: 'Deutsch' }, { id: 'en', name: 'English' }]
const saved = typeof localStorage !== 'undefined' ? localStorage.getItem('tf.lang') : null
export const lang: Lang = saved === 'de' || saved === 'en' ? saved : typeof navigator !== 'undefined' && !navigator.language.toLowerCase().startsWith('de') ? 'en' : 'de'
/** For dates, numbers and sorting. */
export const loc = lang === 'en' ? 'en' : 'de'
const dict: Record<string, string> = lang === 'en' ? en : {}
if (typeof document !== 'undefined') document.documentElement.lang = lang

/** tr('{0} Dateien', n): the text in the chosen language, {0} {1} … filled in. */
export function tr(de: string, ...a: unknown[]): string {
  const s = dict[de] ?? de
  return a.length ? s.replace(/\{(\d+)\}/g, (m, i) => (+i < a.length ? String(a[+i]) : m)) : s
}
export function setLang(l: Lang) { localStorage.setItem('tf.lang', l); location.reload() }
