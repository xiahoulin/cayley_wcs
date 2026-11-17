const specs=[{"id":"task","title":"任务编排","kind":"task","node":"PROTOCOL","nodeId":"5:785"},{"id":"task-if","title":"任务编排","kind":"task","node":"IF","nodeId":"5:5752"},{"id":"task-elseif","title":"任务编排","kind":"task","node":"ELSEIF","nodeId":"5:6259"},{"id":"task-else","title":"任务编排","kind":"task","node":"ELSE","nodeId":"5:6766"},{"id":"task-while","title":"任务编排","kind":"task","node":"WHILE","nodeId":"5:7267"},{"id":"task-wait","title":"任务编排","kind":"task","node":"WAIT","nodeId":"5:7774"},{"id":"task-repeat","title":"任务编排","kind":"task","node":"REPEAT","nodeId":"5:8293"},{"id":"task-set","title":"任务编排","kind":"task","node":"SET","nodeId":"5:8807"},{"id":"task-call","title":"任务编排","kind":"task","node":"CALL","nodeId":"5:9320"},{"id":"task-script","title":"任务编排","kind":"task","node":"SCRIPT","nodeId":"5:9839"},{"id":"task-block","title":"任务编排","kind":"task","node":"BLOCK","nodeId":"5:10337"},{"id":"task-repeat-count","title":"任务编排","kind":"task","node":"REPEAT","repeatCount":true,"nodeId":"5:10838"},{"id":"task-node-menu","title":"任务编排","kind":"task","node":"MENU","nodeId":"5:11358"},{"id":"task-protocol-select","title":"任务编排","kind":"task","node":"SELECT","nodeId":"5:11927"},{"id":"task-running","title":"任务编排","kind":"task","node":"PROTOCOL","state":"running","nodeId":"5:12720"},{"id":"task-paused","title":"任务编排","kind":"task","node":"PROTOCOL","state":"paused","nodeId":"5:13267"},{"id":"task-completed","title":"任务编排","kind":"task","node":"PROTOCOL","state":"completed","nodeId":"5:13814"},{"id":"task-failed","title":"任务编排","kind":"task","node":"PROTOCOL","state":"failed","nodeId":"5:14366"},{"id":"task-stopped","title":"任务编排","kind":"task","node":"PROTOCOL","state":"stopped","nodeId":"5:14900"},{"id":"task-added","title":"任务编排","kind":"task","node":"PROTOCOL","state":"added","nodeId":"5:15427"},{"id":"task-moved","title":"任务编排","kind":"task","node":"PROTOCOL","state":"moved","nodeId":"5:15960"},{"id":"task-collapsed","title":"任务编排","kind":"task","node":"PROTOCOL","state":"collapsed","nodeId":"5:16487"},{"id":"task-query-status","kind":"task","queryLabel":"1020 · 导航状态","outputLabel":"task_status","outputTarget":"task.navStatus","nodeId":"9:15934"},{"id":"task-query-location","kind":"task","queryLabel":"1004 · 定位查询","outputLabel":"current_station","outputTarget":"task.currentStation","nodeId":"9:16459"},{"id":"task-query-speed","kind":"task","queryLabel":"1005 · 速度查询","outputLabel":"is_stop","outputTarget":"task.isStop","nodeId":"9:16980"},{"id":"task-deleted","kind":"task","state":"deleted","nodeId":"9:17501"}];
const updates=[];const summary=[];
function queue(n,value){if(n&&n.type==='TEXT'&&n.characters!==value)updates.push({node:n,value});}
for(const s of specs){
 const f=await figma.getNodeByIdAsync(s.nodeId);
 const texts=f.findAllWithCriteria({types:['TEXT']});
 const type=s.node||'PROTOCOL';
 const nameField=f.findOne(n=>n.type==='INSTANCE'&&n.name==='Field / 节点名称');
 const nameValue=nameField?.findOne(n=>n.type==='TEXT'&&n.name==='Value');
 const nameLabel=nameField?.findOne(n=>n.type==='TEXT'&&n.name==='Label');
 const step=f.findAll(n=>n.type==='FRAME'&&n.name.startsWith('Step / ')).find(n=>n.name.endsWith(' '+type));
 const title=step?.findOne(n=>n.type==='FRAME'&&n.name==='节点摘要')?.findAllWithCriteria({types:['TEXT']})[0];
 const number=step?.children.find(n=>n.type==='TEXT'&&/^\d{2}$/.test(n.characters));
 if(nameValue&&title)queue(nameValue,title.characters);
 queue(nameLabel,'节点名称（程序树显示）');
 const caption=texts.find(n=>/^步骤 \d{2}$/.test(n.characters));
 if(caption&&number)queue(caption,'步骤 '+number.characters);
 if(caption&&['ELSEIF','WHILE','BLOCK'].includes(type))queue(caption,'待添加节点');
 for(const t of texts){
   const clean=t.characters.replace(/\b(IF|ELSEIF|ELSE|WHILE|WAIT|REPEAT) · \1 /g,'$1 · ');
   if(clean!==t.characters)queue(t,clean);
 }
 if(s.id==='task-repeat'){
   queue(texts.find(n=>n.characters==='REPEAT · 重复 3 次'),'REPEAT · 一直重复');
   queue(texts.find(n=>n.characters==='已保存'),'未保存');
 }
 summary.push({screen:s.id,nodeType:type,treeTitle:title?.characters||null,editorTitle:title?.characters||nameValue?.characters||null,step:number?.characters||null});
}
const fonts=new Map();
for(const u of updates)for(const seg of u.node.getStyledTextSegments(['fontName']))fonts.set(JSON.stringify(seg.fontName),seg.fontName);
await Promise.all([...fonts.values()].map(f=>figma.loadFontAsync(f)));
const changed=[];
for(const {node,value}of updates){const before=node.characters;node.characters=value;changed.push({id:node.id,before,after:node.characters});}
return {mutatedNodeIds:changed.map(c=>c.id),changed,summary};
