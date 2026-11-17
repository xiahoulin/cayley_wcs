// 增量转换：在初始原生画面上，将所有 editor 画面改为真正的 Overlay 弹框。
// 执行上下文需注入 common.js、ASSETS、EDIT_SPECS 和 MAP；不得重复执行。

const specs=EDIT_SPECS,map=MAP,mutated=[],removed=[],closes=[];
for(const spec of specs){
 const root=await figma.getNodeByIdAsync(map[spec.id]);const old=[...root.children];const columns=root.findOne(n=>n.name==='Editor columns');if(!columns)throw Error('Already transformed '+spec.id);
 const compact=/(delete|reset|reconnect|conn-close|alarm-ack)$/.test(spec.id);const cardW=compact?760:1120,formW=compact?712:764;
 const card=frame('Dialog / '+spec.title,'VERTICAL',cardW,null,'surface',24,20);card.cornerRadius=12;card.strokes=[fill('border')];card.effects=[{type:'DROP_SHADOW',color:{r:.04,g:.07,b:.12,a:.18},offset:{x:0,y:12},radius:32,spread:0,visible:true,blendMode:'NORMAL'}];
 const h=row('Dialog header',16);add(h,txt(spec.title,'Heading'));flex(h);const close=button('关闭',null);add(h,close);closes.push(close.id);add(card,h,true);line(card);
 const form=columns.children[0],aside=columns.children[1];form.resize(formW,form.height);form.primaryAxisSizingMode='AUTO';form.fills=[];form.strokes=[];for(const p of ['paddingLeft','paddingRight','paddingTop','paddingBottom']){form.setBoundVariable(p,null);form[p]=0;}form.cornerRadius=0;mutated.push(form.id);
 for(const r of form.children){if(r.name==='表单行'){const count=r.children.length,cols=count===1&&r.children[0].width<500&&!compact?2:count,w=(formW-20*(cols-1))/cols;for(const f of r.children){f.resize(w,66);const input=f.findOne(n=>n.type==='FRAME'&&n.name==='Input');if(input){input.resize(w,40);mutated.push(input.id);}mutated.push(f.id);}mutated.push(r.id);}
 else if(r.name==='JS / Code'){r.resize(formW,r.height);for(const t of r.findAllWithCriteria({types:['TEXT']})){t.resize(formW-32,t.height);mutated.push(t.id);}mutated.push(r.id);}
 else if(r.type==='TEXT'&&r.width>formW){r.resize(formW,r.height);mutated.push(r.id);}
 else if(r.name==='提示'){for(const t of r.findAllWithCriteria({types:['TEXT']})){t.resize(formW-58,t.height);mutated.push(t.id);}}
 else if(r.name==='Table'){const oldW=r.width;r.resize(formW,r.height);r.primaryAxisSizingMode='AUTO';for(const rr of r.children){if(rr.type==='FRAME'){rr.resize(formW,rr.height);for(const cell of rr.children){const w=Math.floor(cell.width*formW/oldW);cell.resize(w,cell.height);for(const t of cell.children.filter(x=>x.type==='TEXT')){t.resize(Math.max(w-24,30),t.height);mutated.push(t.id);}mutated.push(cell.id);}mutated.push(rr.id);}}mutated.push(r.id);}
 }
 columns.itemSpacing=24;columns.resize(cardW-48,columns.height);columns.primaryAxisSizingMode='FIXED';columns.counterAxisSizingMode='AUTO';mutated.push(columns.id);
 if(compact){removed.push(aside.id);aside.remove();}else{aside.resize(284,aside.height);aside.primaryAxisSizingMode='AUTO';aside.fills=[fill('bg')];aside.strokes=[];for(const p of ['paddingLeft','paddingRight','paddingTop','paddingBottom']){aside.setBoundVariable(p,null);aside[p]=16;}for(const t of aside.findAllWithCriteria({types:['TEXT']})){if(t.width>252){t.resize(252,t.height);mutated.push(t.id);}}mutated.push(aside.id);}
 add(card,columns,true);add(root,card);
 for(const n of old){removed.push(n.id);n.remove();}
 root.layoutMode='VERTICAL';root.primaryAxisAlignItems='CENTER';root.counterAxisAlignItems='CENTER';root.primaryAxisSizingMode='FIXED';root.counterAxisSizingMode='FIXED';root.resize(1440,960);root.paddingLeft=root.paddingRight=root.paddingTop=root.paddingBottom=0;root.itemSpacing=0;root.fills=[{type:'SOLID',color:{r:.04,g:.07,b:.12},opacity:.42}];root.name=spec.id+' · 弹框 / '+spec.title;mutated.push(root.id);
}
return{createdNodeIds:created,mutatedNodeIds:[...new Set(mutated)],removedNodeIds:removed,closes};
