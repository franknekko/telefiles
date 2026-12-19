// Round tab groups whose highlight glides to the chosen tab with a little spring (like a segmented control).
// use:pill on the group; the chosen button is the one with .sel, aria-selected or aria-checked.
export function pill(node: HTMLElement) {
  node.classList.add('pillGroup')
  const bg = document.createElement('span')
  bg.className = 'pillBg'
  bg.setAttribute('aria-hidden', 'true')
  node.prepend(bg)
  let first = true
  const place = () => {
    const sel = node.querySelector<HTMLElement>(':scope > .sel, :scope > [aria-selected="true"], :scope > [aria-checked="true"]')
    if (!sel) { bg.style.opacity = '0'; return }
    if (first) bg.style.transition = 'none' // no glide when the page opens
    bg.style.opacity = '1'
    bg.style.width = sel.offsetWidth + 'px'
    bg.style.height = sel.offsetHeight + 'px'
    bg.style.transform = `translate(${sel.offsetLeft}px, ${sel.offsetTop}px)`
    if (first) { void bg.offsetWidth; bg.style.transition = ''; first = false }
  }
  const mo = new MutationObserver(place)
  mo.observe(node, { subtree: true, childList: true, attributes: true, attributeFilter: ['class', 'aria-selected', 'aria-checked'] })
  const ro = new ResizeObserver(place)
  ro.observe(node)
  requestAnimationFrame(place)
  return { destroy() { mo.disconnect(); ro.disconnect(); bg.remove() } }
}
