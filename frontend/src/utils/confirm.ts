import { reactive } from 'vue'
import { resolveConfirmation } from './userActivity.ts'
export const confirmation=reactive({open:false,title:'确认操作',message:''})
let resolveCurrent:((result:boolean)=>void)|undefined
export function confirmAction(message:string,title='确认操作'):Promise<boolean>{
  resolveCurrent?.(false)
  confirmation.title=title;confirmation.message=message;confirmation.open=true
  return new Promise(resolve=>{resolveCurrent=resolve})
}
export function finishConfirmation(result:boolean){
  confirmation.open=false
  const resolve=resolveCurrent
  resolveCurrent=undefined
  if(resolve)resolveConfirmation(resolve,result)
}
