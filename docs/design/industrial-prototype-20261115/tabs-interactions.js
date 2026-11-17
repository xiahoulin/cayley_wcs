
const lit=(type,value)=>({type,resolvedType:type,value});
const ref=(id,type)=>({type:'VARIABLE_ALIAS',resolvedType:type,value:{type:'VARIABLE_ALIAS',id}});
const expr=(fn,...args)=>({type:'EXPRESSION',resolvedType:'BOOLEAN',value:{expressionFunction:fn,expressionArguments:args}});
const eq=(a,b)=>expr('EQUALS',a,b);
const and=(...args)=>args.reduce((a,b)=>expr('AND',a,b));
const or=(...args)=>args.reduce((a,b)=>expr('OR',a,b));
const sv=(id,type,value)=>({type:'SET_VARIABLE',variableId:id,variableValue:lit(type,type==='COLOR'?{...value,a:1}:value)});
const copy=(to,from,type)=>({type:'SET_VARIABLE',variableId:to,variableValue:ref(from,type)});
const cond=(condition,yes,no=[])=>({type:'CONDITIONAL',conditionalBlocks:[{condition,actions:yes},...(no.length?[{actions:no}]:[])]});
const nav=id=>({type:'NODE',destinationId:id,navigation:'NAVIGATE',transition:null,resetScrollPosition:false,resetInteractiveComponents:false});
function cached(key){
 const r=ROUTES.find(r=>r.key===key);
 return r.states.map(id=>cond(eq(ref(STATE.cache[key],'STRING'),lit('STRING',id)),[nav(id)]));
}
function navigateSlot(slot,extra=null){
 return ROUTES.flatMap(r=>r.states.map(id=>cond(
 and(...(extra?[extra]:[]),eq(ref(slot.key,'STRING'),lit('STRING',r.key)),eq(ref(STATE.cache[r.key],'STRING'),lit('STRING',id))),[nav(id)])));
}
function ensureOpen(key){
 if(key==='dashboard')return [];
 const r=ROUTES.find(r=>r.key===key),a=[sv(STATE.allocation,'FLOAT',-1)];
 for(let i=12;i>=1;i--) a.push(cond(eq(ref(STATE.slots[i].key,'STRING'),lit('STRING','')),[sv(STATE.allocation,'FLOAT',i)]));
 a.push(cond(or(...STATE.slots.map(s=>eq(ref(s.key,'STRING'),lit('STRING',key)))),[sv(STATE.allocation,'FLOAT',-1)]));
 for(let i=1;i<13;i++){const s=STATE.slots[i];a.push(cond(eq(ref(STATE.allocation,'FLOAT'),lit('FLOAT',i)),[sv(s.key,'STRING',key),sv(s.label,'STRING',r.label),sv(s.visible,'BOOLEAN',true)]));}
 return a;
}
function activeStyles(active){
 return STATE.slots.map(s=>cond(eq(ref(s.key,'STRING'),active),
 [sv(s.height,'FLOAT',42),sv(s.fill,'COLOR',COLORS.primarySoft),sv(s.stroke,'COLOR',COLORS.tabBorderActive),sv(s.text,'COLOR',COLORS.primaryText)],
 [sv(s.height,'FLOAT',34),sv(s.fill,'COLOR',COLORS.surface),sv(s.stroke,'COLOR',COLORS.border),sv(s.text,'COLOR',COLORS.muted)]));
}
function activate(key){return [sv(STATE.active,'STRING',key),...activeStyles(lit('STRING',key))];}
function resetSlot(s){return [sv(s.key,'STRING',''),sv(s.label,'STRING',''),sv(s.visible,'BOOLEAN',false),sv(s.height,'FLOAT',34),sv(s.fill,'COLOR',COLORS.surface),sv(s.stroke,'COLOR',COLORS.border),sv(s.text,'COLOR',COLORS.muted)];}
function removeSlot(index){
 const s=STATE.slots[index],a=ROUTES.map(r=>cond(eq(ref(s.key,'STRING'),lit('STRING',r.key)),[sv(STATE.cache[r.key],'STRING',r.base)]));
 for(let i=index;i<12;i++){
  const dst=STATE.slots[i],src=STATE.slots[i+1];
  for(const [k,t] of [['key','STRING'],['label','STRING'],['visible','BOOLEAN'],['height','FLOAT'],['fill','COLOR'],['stroke','COLOR'],['text','COLOR']])a.push(copy(dst[k],src[k],t));
 }
 return [...a,...resetSlot(STATE.slots[12])];
}
function closeSlot(index){
 return [{type:'SET_VARIABLE',variableId:STATE.closingActive,variableValue:eq(ref(STATE.active,'STRING'),ref(STATE.slots[index].key,'STRING'))},...removeSlot(index),...navigateSlot(STATE.slots[index-1],eq(ref(STATE.closingActive,'BOOLEAN'),lit('BOOLEAN',true)))];
}
