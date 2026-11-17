import { computed, ref, toValue, watch, type MaybeRefOrGetter } from 'vue'
export function usePagination<T>(source:MaybeRefOrGetter<T[]>,pageSize=20){
  const page=ref(1),total=computed(()=>toValue(source).length)
  const items=computed(()=>toValue(source).slice((page.value-1)*pageSize,page.value*pageSize))
  watch(total,n=>{page.value=Math.min(page.value,Math.max(1,Math.ceil(n/pageSize)))})
  return {page,total,items}
}
export async function loadPagedRows<T>(loader:(page:number,size:number)=>Promise<{rows:T[];totals:number}>):Promise<T[]>{
  const first=await loader(1,500),result=[...first.rows]
  for(let page=2;result.length<first.totals;page++){
    const next=await loader(page,500)
    if(!next.rows.length)break
    result.push(...next.rows)
  }
  return result
}
