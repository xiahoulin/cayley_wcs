// Final in-place Figma reaction updater. Existing file/component IDs only.
// Run through use_figma with figma-use and figma-generate-design skills.
// Replaces earlier construction scripts; no production runtime code.
// Conditional blocks support IF/ELSE only: each route uses an independent IF.
// The shared component must remain on page 0:1 with its navigation targets.
const ROUTES=[{"key":"dashboard","label":"实时看板","base":"5:390","states":["5:390","5:4956","5:5355"]},{"key":"task","label":"任务编排","base":"5:785","states":["5:785","5:5752","5:6259","5:6766","5:7267","5:7774","5:8293","5:8807","5:9320","5:9839","5:10337","5:10838","5:11358","5:11927","5:12720","5:13267","5:13814","5:14366","5:14900","5:15427","5:15960","5:16487","9:15934","9:16459","9:16980","9:17501"]},{"key":"parameters","label":"参数设置","base":"5:1312","states":["5:1312","7:8946"]},{"key":"alarm","label":"报警中心","base":"5:1559","states":["5:1559","7:9919"]},{"key":"stats","label":"运行统计","base":"5:1818","states":["5:1818"]},{"key":"application","label":"应用管理","base":"5:2110","states":["5:2110"]},{"key":"protocol","label":"协议管理","base":"5:2435","states":["5:2435","7:13208","7:13492","7:13762","7:14032","7:14302","7:15621"]},{"key":"fault-code","label":"故障码","base":"5:2748","states":["5:2748"]},{"key":"connection","label":"连接监控","base":"5:3059","states":["5:3059","7:17834","7:18110","7:18360","7:19728","7:20688"]},{"key":"binding-grant","label":"授权绑定","base":"5:3366","states":["5:3366","7:16849"]},{"key":"binding-detail","label":"绑定明细","base":"5:3625","states":["5:3625"]},{"key":"webhook","label":"Webhook","base":"5:3871","states":["5:3871","7:21520"]},{"key":"dict","label":"数据字典","base":"5:4334","states":["5:4334"]}],STATE={"collectionId":"VariableCollectionId:28:11617","modeId":"28:3","active":"VariableID:28:11618","cache":{"dashboard":"VariableID:28:11620","task":"VariableID:28:11621","parameters":"VariableID:28:11622","alarm":"VariableID:28:11623","stats":"VariableID:28:11624","application":"VariableID:28:11625","protocol":"VariableID:28:11626","fault-code":"VariableID:28:11627","connection":"VariableID:28:11628","binding-grant":"VariableID:28:11629","binding-detail":"VariableID:28:11630","webhook":"VariableID:28:11631","dict":"VariableID:28:11632"},"slots":[{"key":"VariableID:28:11633","label":"VariableID:28:11634","visible":"VariableID:28:11635","height":"VariableID:28:11636","fill":"VariableID:28:11637","stroke":"VariableID:28:11638","text":"VariableID:28:11639"},{"key":"VariableID:28:11640","label":"VariableID:28:11641","visible":"VariableID:28:11642","height":"VariableID:28:11643","fill":"VariableID:28:11644","stroke":"VariableID:28:11645","text":"VariableID:28:11646"},{"key":"VariableID:28:11647","label":"VariableID:28:11648","visible":"VariableID:28:11649","height":"VariableID:28:11650","fill":"VariableID:28:11651","stroke":"VariableID:28:11652","text":"VariableID:28:11653"},{"key":"VariableID:28:11654","label":"VariableID:28:11655","visible":"VariableID:28:11656","height":"VariableID:28:11657","fill":"VariableID:28:11658","stroke":"VariableID:28:11659","text":"VariableID:28:11660"},{"key":"VariableID:28:11661","label":"VariableID:28:11662","visible":"VariableID:28:11663","height":"VariableID:28:11664","fill":"VariableID:28:11665","stroke":"VariableID:28:11666","text":"VariableID:28:11667"},{"key":"VariableID:28:11668","label":"VariableID:28:11669","visible":"VariableID:28:11670","height":"VariableID:28:11671","fill":"VariableID:28:11672","stroke":"VariableID:28:11673","text":"VariableID:28:11674"},{"key":"VariableID:28:11675","label":"VariableID:28:11676","visible":"VariableID:28:11677","height":"VariableID:28:11678","fill":"VariableID:28:11679","stroke":"VariableID:28:11680","text":"VariableID:28:11681"},{"key":"VariableID:28:11682","label":"VariableID:28:11683","visible":"VariableID:28:11684","height":"VariableID:28:11685","fill":"VariableID:28:11686","stroke":"VariableID:28:11687","text":"VariableID:28:11688"},{"key":"VariableID:28:11689","label":"VariableID:28:11690","visible":"VariableID:28:11691","height":"VariableID:28:11692","fill":"VariableID:28:11693","stroke":"VariableID:28:11694","text":"VariableID:28:11695"},{"key":"VariableID:28:11696","label":"VariableID:28:11697","visible":"VariableID:28:11698","height":"VariableID:28:11699","fill":"VariableID:28:11700","stroke":"VariableID:28:11701","text":"VariableID:28:11702"},{"key":"VariableID:28:11703","label":"VariableID:28:11704","visible":"VariableID:28:11705","height":"VariableID:28:11706","fill":"VariableID:28:11707","stroke":"VariableID:28:11708","text":"VariableID:28:11709"},{"key":"VariableID:28:11710","label":"VariableID:28:11711","visible":"VariableID:28:11712","height":"VariableID:28:11713","fill":"VariableID:28:11714","stroke":"VariableID:28:11715","text":"VariableID:28:11716"},{"key":"VariableID:28:11717","label":"VariableID:28:11718","visible":"VariableID:28:11719","height":"VariableID:28:11720","fill":"VariableID:28:11721","stroke":"VariableID:28:11722","text":"VariableID:28:11723"}],"closingActive":"VariableID:28:11619","allocation":"VariableID:34:12137"},COLORS={"surface":{"r":1,"g":1,"b":1},"border":{"r":0.8470588235294118,"g":0.8901960784313725,"b":0.9333333333333333},"muted":{"r":0.4196078431372549,"g":0.4470588235294118,"b":0.5019607843137255},"primarySoft":{"r":0.9137254901960784,"g":0.9607843137254902,"b":1},"primaryText":{"r":0.09019607843137255,"g":0.4117647058823529,"b":0.6666666666666666},"tabBorderActive":{"r":0.6039215686274509,"g":0.803921568627451,"b":0.9725490196078431}};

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



figma.skipInvisibleInstanceChildren=false;
const component=await figma.getNodeByIdAsync('28:11724');
if(component.parent.id!=='0:1'){figma.currentPage.appendChild(component);component.x=6640;component.y=120;}
const mutated=[component.id],fonts=new Map();
for(const t of component.findAllWithCriteria({types:['TEXT']}))for(const s of t.getStyledTextSegments(['fontName']))fonts.set(JSON.stringify(s.fontName),s.fontName);
for(const font of fonts.values())await figma.loadFontAsync(font);
const slotIds=["28:11727","28:11731","28:11741","28:11751","28:11761","28:11771","28:11781","28:11791","28:11801","28:11811","28:11821","28:11831","28:11841"];
const scrollActions=[];
for(let i=0;i<slotIds.length;i++){
 const slot=await figma.getNodeByIdAsync(slotIds[i]);
 await slot.setReactionsAsync([{trigger:{type:'ON_CLICK'},actions:navigateSlot(STATE.slots[i])}]);mutated.push(slot.id);
 const label=slot.children.find(n=>n.type==='INSTANCE');
 label.setProperties({'Label#157:36':{type:'VARIABLE_ALIAS',id:STATE.slots[i].label}});mutated.push(label.id);
 if(i>0){
  const close=slot.children.find(n=>n.type==='FRAME');
  await close.setReactionsAsync([{trigger:{type:'ON_CLICK'},actions:closeSlot(i)}]);mutated.push(close.id);
  const icon=close.children.find(n=>n.type==='INSTANCE');
  // Rescale the component content as well as its outer bounds.
  if(icon.width!==12)icon.rescale(12/icon.width);
 }
 scrollActions.push(cond(eq(ref(STATE.slots[i].key,'STRING'),ref(STATE.active,'STRING')),[{type:'NODE',destinationId:slot.id,navigation:'SCROLL_TO',transition:null}]));
}
await component.setReactionsAsync([{trigger:{type:'AFTER_TIMEOUT',timeout:.1},actions:[...activeStyles(ref(STATE.active,'STRING')),...scrollActions]}]);


const PAGES=[{"key":"dashboard","id":"5:390","route":"dashboard"},{"key":"task","id":"5:785","route":"task"},{"key":"parameters","id":"5:1312","route":"parameters"},{"key":"alarm","id":"5:1559","route":"alarm"},{"key":"stats","id":"5:1818","route":"stats"},{"key":"application","id":"5:2110","route":"application"},{"key":"protocol","id":"5:2435","route":"protocol"},{"key":"fault-code","id":"5:2748","route":"fault-code"},{"key":"connection","id":"5:3059","route":"connection"},{"key":"binding-grant","id":"5:3366","route":"binding-grant"},{"key":"binding-detail","id":"5:3625","route":"binding-detail"},{"key":"webhook","id":"5:3871","route":"webhook"},{"key":"dict","id":"5:4334","route":"dict"},{"key":"dashboard-fault","id":"5:4956","route":"dashboard"},{"key":"dashboard-clear","id":"5:5355","route":"dashboard"},{"key":"task-if","id":"5:5752","route":"task"},{"key":"task-elseif","id":"5:6259","route":"task"},{"key":"task-else","id":"5:6766","route":"task"},{"key":"task-while","id":"5:7267","route":"task"},{"key":"task-wait","id":"5:7774","route":"task"},{"key":"task-repeat","id":"5:8293","route":"task"},{"key":"task-set","id":"5:8807","route":"task"},{"key":"task-call","id":"5:9320","route":"task"},{"key":"task-script","id":"5:9839","route":"task"},{"key":"task-block","id":"5:10337","route":"task"},{"key":"task-repeat-count","id":"5:10838","route":"task"},{"key":"task-node-menu","id":"5:11358","route":"task"},{"key":"task-protocol-select","id":"5:11927","route":"task"},{"key":"task-running","id":"5:12720","route":"task"},{"key":"task-paused","id":"5:13267","route":"task"},{"key":"task-completed","id":"5:13814","route":"task"},{"key":"task-failed","id":"5:14366","route":"task"},{"key":"task-stopped","id":"5:14900","route":"task"},{"key":"task-added","id":"5:15427","route":"task"},{"key":"task-moved","id":"5:15960","route":"task"},{"key":"task-collapsed","id":"5:16487","route":"task"},{"key":"parameters-task","id":"7:8946","route":"parameters"},{"key":"alarm-history","id":"7:9919","route":"alarm"},{"key":"protocol-points","id":"7:13208","route":"protocol"},{"key":"protocol-status","id":"7:13492","route":"protocol"},{"key":"protocol-location","id":"7:13762","route":"protocol"},{"key":"protocol-speed","id":"7:14032","route":"protocol"},{"key":"protocol-draft","id":"7:14302","route":"protocol"},{"key":"protocol-legacy","id":"7:15621","route":"protocol"},{"key":"binding-saved","id":"7:16849","route":"binding-grant"},{"key":"conn-state","id":"7:17834","route":"connection"},{"key":"conn-stacker","id":"7:18110","route":"connection"},{"key":"conn-sensor","id":"7:18360","route":"connection"},{"key":"conn-collection","id":"7:19728","route":"connection"},{"key":"conn-history","id":"7:20688","route":"connection"},{"key":"webhook-deliveries","id":"7:21520","route":"webhook"},{"key":"task-query-status","id":"9:15934","route":"task"},{"key":"task-query-location","id":"9:16459","route":"task"},{"key":"task-query-speed","id":"9:16980","route":"task"},{"key":"task-deleted","id":"9:17501","route":"task"}];
for(const p of PAGES){
 const frame=await figma.getNodeByIdAsync(p.id);
 const keep=frame.reactions.filter(r=>r.trigger?.type!=='AFTER_TIMEOUT').map(r=>({trigger:r.trigger,actions:r.actions}));
 await frame.setReactionsAsync([...keep,{trigger:{type:'AFTER_TIMEOUT',timeout:.001},actions:[...ensureOpen(p.route),...activate(p.route),sv(STATE.cache[p.route],'STRING',p.id)]}]);mutated.push(frame.id);
 const sidebar=frame.findOne(n=>n.name==='Sidebar');
 for(const r of ROUTES){const item=sidebar.findOne(n=>n.name==='导航 / '+r.label);
  await item.setReactionsAsync(r.key===p.route?[]:[{trigger:{type:'ON_CLICK'},actions:cached(r.key)}]);mutated.push(item.id);
 }
}
return {mutatedNodeIds:mutated,businessPages:PAGES.length,slots:slotIds.length};
