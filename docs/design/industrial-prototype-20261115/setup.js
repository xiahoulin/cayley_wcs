await Promise.all(['Regular','Medium','Bold'].map(style=>figma.loadFontAsync({family:'Noto Sans SC',style})));
await figma.loadFontAsync({family:'Inter',style:'Regular'});
const page=figma.currentPage;
page.name='01 · 可点击原型';
page.backgrounds=[{type:'SOLID',color:{r:.88,g:.90,b:.93}}];
const library=figma.createPage(); library.name='02 · 统一控件与规范';
const C={bg:'#F2F5F8',surface:'#FFFFFF',ink:'#202F3E',muted:'#647688',subtle:'#98A6B5',border:'#DCE3EA',nav:'#192735',navHover:'#263A4C',navText:'#A8B8C8',primary:'#2463D6',primarySoft:'#EAF1FF',success:'#167957',successSoft:'#E9F6EF',warning:'#AF6414',warningSoft:'#FFF5E6',danger:'#C23D47',dangerSoft:'#FFF0F1',teal:'#197E91',tealSoft:'#E9F5F7',purple:'#7053B5',purpleSoft:'#F2EDFB',white:'#FFFFFF',code:'#1D2C3B'};
const rgb=h=>({r:parseInt(h.slice(1,3),16)/255,g:parseInt(h.slice(3,5),16)/255,b:parseInt(h.slice(5,7),16)/255});
const tokens=figma.variables.createVariableCollection('WCS · Industrial');
const vars={}; const created=[];
for(const [name,hex] of Object.entries(C)){
 const p=figma.variables.createVariable('Primitive/'+name,tokens,'COLOR');p.scopes=[];p.setValueForMode(tokens.defaultModeId,rgb(hex));
 const v=figma.variables.createVariable('Color/'+name,tokens,'COLOR');v.scopes=['FRAME_FILL','SHAPE_FILL','TEXT_FILL','STROKE_COLOR'];v.setValueForMode(tokens.defaultModeId,{type:'VARIABLE_ALIAS',id:p.id});v.setVariableCodeSyntax('WEB','var(--wcs-'+name+')');vars[name]=v.id;
}
for(const n of [4,8,12,16,20,24,28,32]){const v=figma.variables.createVariable('Space/'+n,tokens,'FLOAT');v.scopes=['GAP'];v.setValueForMode(tokens.defaultModeId,n);v.setVariableCodeSyntax('WEB','var(--wcs-space-'+n+')');vars['s'+n]=v.id;}
const styles={};
for(const [name,size,style,line] of [['Title',26,'Bold',38],['Heading',18,'Bold',28],['Subheading',15,'Medium',24],['Body',14,'Regular',22],['Label',13,'Medium',20],['Caption',12,'Regular',18],['Metric',30,'Bold',40]]){
 const s=figma.createTextStyle();s.name='WCS/'+name;s.fontName={family:'Noto Sans SC',style};s.fontSize=size;s.lineHeight={unit:'PIXELS',value:line};styles[name]=s.id;
}
const local={};
const paint=k=>figma.variables.setBoundVariableForPaint({type:'SOLID',color:rgb(C[k])},'color',figma.variables.getVariableById(vars[k]));
const text=(label,size=14,color='ink')=>{const t=figma.createText();t.fontName={family:'Noto Sans SC',style:'Regular'};t.fontSize=size;t.characters=label;t.lineHeight={unit:'PIXELS',value:size+8};t.fills=[paint(color)];created.push(t.id);return t;};
let i=0;
for(const [name,source] of Object.entries(ICONS)){
 if(!source)continue;
 const c=figma.createComponent();c.name='Icon/'+name;c.resize(24,24);c.fills=[];c.description='Lucide 0.468.0 · ISC · semantic icon';
 const svg=source.replaceAll('currentColor',C.ink);const n=figma.createNodeFromSvg(svg);c.appendChild(n);n.resize(24,24);n.x=0;n.y=0;
 library.appendChild(c);c.x=80+(i%12)*100;c.y=100+Math.floor(i/12)*90;i++;local['icon:'+name]=c.id;created.push(c.id,n.id,...n.findAll(()=>true).map(x=>x.id));
}
for(const name of ['Tag','NavItem','TableCell','TreeLabel']){
 const c=figma.createComponent();c.name='WCS/'+name;c.layoutMode='HORIZONTAL';c.primaryAxisSizingMode='AUTO';c.counterAxisSizingMode='AUTO';c.itemSpacing=8;c.paddingLeft=12;c.paddingRight=12;c.paddingTop=6;c.paddingBottom=6;c.cornerRadius=4;c.fills=[paint(name==='NavItem'?'nav':'surface')];
 const t=text(name==='Tag'?'通信正常':'内容',name==='Tag'?12:14,name==='NavItem'?'navText':'ink');c.appendChild(t);
 const key=c.addComponentProperty('Label','TEXT',t.characters);t.componentPropertyReferences={characters:key};
 library.appendChild(c);c.x=80;c.y=650+Object.keys(local).length*5+['Tag','NavItem','TableCell','TreeLabel'].indexOf(name)*80;
 local[name]={id:c.id,label:key};created.push(c.id);
}
const imported={button:'2:647',neutral:'2:650',input:'2:734',checkbox:'2:779',unchecked:'2:780'};
return {pageId:page.id,libraryId:library.id,vars,styles,local,imported,colors:C,createdNodeIds:created,mutatedNodeIds:[page.id],collectionId:tokens.id};
