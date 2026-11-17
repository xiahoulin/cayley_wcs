import type { ObjectDirective } from 'vue'
const cleanup=new WeakMap<HTMLElement,()=>void>()
export const modalDirective:ObjectDirective<HTMLElement> = {
  mounted(el){
    const previous=document.activeElement instanceof HTMLElement?document.activeElement:null
    el.setAttribute('role',el.getAttribute('role')||'dialog');el.setAttribute('aria-modal','true')
    if(!el.hasAttribute('aria-label'))el.setAttribute('aria-label',el.querySelector('h3')?.textContent?.trim()||'编辑')
    el.tabIndex=-1
    const controls=()=>Array.from(el.querySelectorAll<HTMLElement>('button:not(:disabled),input:not(:disabled),select:not(:disabled),textarea:not(:disabled),a[href],[tabindex="0"]')).filter(n=>n.offsetParent!==null)
    const key=(e:KeyboardEvent)=>{
      const dialogs=[...document.querySelectorAll<HTMLElement>('[aria-modal="true"]')].filter(n=>n.offsetParent!==null)
      if(dialogs.at(-1)!==el)return
      if(e.key==='Escape'){const close=Array.from(el.querySelectorAll<HTMLButtonElement>('button:not(:disabled)')).find(b=>['取消','关闭','完成'].includes(b.textContent?.trim()||''));if(close){e.preventDefault();e.stopPropagation();close.click()}}
      if(e.key==='Tab'){const list=controls(),first=list[0],last=list.at(-1);if(!first){e.preventDefault();el.focus()}else if(e.shiftKey&&(document.activeElement===first||document.activeElement===el)){e.preventDefault();last?.focus()}else if(!e.shiftKey&&document.activeElement===last){e.preventDefault();first.focus()}}
    }
    document.addEventListener('keydown',key,true)
    requestAnimationFrame(()=>{if(el.isConnected)(controls().find(n=>n.matches('input,select,textarea'))||el).focus()})
    cleanup.set(el,()=>{document.removeEventListener('keydown',key,true);if(previous?.isConnected)previous.focus()})
  },
  unmounted(el){cleanup.get(el)?.();cleanup.delete(el)},
}
