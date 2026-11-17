const {test}=require('node:test');
const assert=require('node:assert/strict');
const {Runtime}=require('../../main/resources/program/runtime.cjs');
const node=(id,type,rest={})=>({id,type,...rest});
const set=(id,target,expr)=>node(id,'SET',{target,value:{expr}});
function harness(nodes,extra={},limits={}) {
  const events=[];let system={counter:0,ready:false},versions={counter:1,ready:1};
  const runtime=new Runtime({nodes,...extra},async message=>{
    events.push(structuredClone(message));
    if(message.type==='systemSet') {
      assert.equal(message.version,versions[message.name]);system[message.name]=message.value;versions[message.name]++;
    }
    if(message.type==='wait')system.ready=true;
    return {system:structuredClone(system),versions:{...versions},result:{position:7}};
  },limits);
  return {runtime,events};
}
test('SET, IF/ELSEIF/ELSE, WHILE and REPEAT preserve order and repeat-until semantics',async()=>{
  const {runtime,events}=harness([
    set('a','task.n','0'),
    node('while','WHILE',{condition:'task.n < 3',children:[set('inc','task.n','task.n+1')]}),
    node('if','IF',{condition:'task.n === 0',children:[set('bad','task.result','0')],branches:[
      node('elif','ELSEIF',{condition:'task.n===3',children:[set('ok','task.result','7')]}),
      node('else','ELSE',{children:[set('bad2','task.result','9')]})]}),
    node('repeat','REPEAT',{condition:'task.n >= 5',children:[set('inc2','task.n','task.n+1')]}),
    node('once','REPEAT',{condition:'true',children:[set('oncebody','task.n','task.n+1')]})]);
  assert.deepEqual(await runtime.run(),{n:6,result:7});
  assert.equal(events.filter(e=>e.type==='begin' && e.nodeId==='oncebody').length,1);
  assert(!events.some(e=>e.nodeId==='bad2'));
});
test('nested CALL freezes child scope, maps input/output, nested SCRIPT updates root',async()=>{
  const {runtime,events}=harness([
    node('script','SCRIPT',{script:'task.input=3; if(task.input){task.flag=true;}',children:[
      node('outer','CALL',{programId:'child',inputs:{x:{expr:'task.input'}},outputs:{out:'task.answer'}})]})
  ],{programs:{child:{parameters:{x:1},nodes:[node('inner','CALL',{programId:'leaf',inputs:{x:{expr:'task.x'}},outputs:{out:'task.out'}})]},leaf:{nodes:[node('calc','SCRIPT',{script:'function twice(x){ return x*2; } task.out=twice(task.x);'})]}}});
  const result=await runtime.run();assert.deepEqual(result,{input:3,flag:true,answer:6});
  assert(events.some(e=>e.stack.includes('call:child') && e.stack.includes('call:leaf')));
  assert(!Object.hasOwn(result,'x'));
});
test('protocol return mapping and system CAS use application result',async()=>{
  const {runtime}=harness([node('p','PROTOCOL',{inputs:{target:7},outputs:{position:'task.position'}}),
    set('s','system.counter','result.position+1'),set('read','task.counter','system.counter')]);
  assert.deepEqual(await runtime.run(),{position:7,counter:8});
});
test('WAIT refreshes system between bounded wait slices',async()=>{
  const {runtime,events}=harness([node('wait','WAIT',{condition:'system.ready',timeoutMs:1000})]);
  await runtime.run();assert.equal(events.filter(e=>e.type==='wait').length,1);
});
test('WAIT timeout and missing output are explicit errors',async()=>{
  const h=harness([node('w','WAIT',{condition:'false',timeoutMs:200})]);
  await assert.rejects(h.runtime.run(),{code:'WAIT_TIMEOUT'});
  await assert.rejects(harness([node('p','PROTOCOL',{outputs:{absent:'task.x'}})]).runtime.run(),{code:'OUTPUT_MISSING'});
  await assert.rejects(harness([set('a','task.x','task.missing')]).runtime.run(),{code:'VALUE_UNDEFINED'});
});
test('native protocol failure code and source survive JS bridge',async()=>{
  const runtime=new Runtime({nodes:[node('p','PROTOCOL')]},async e=>e.type==='protocol'?{error:{code:1801,source:'application',message:'drive fault'}}:{});
  await assert.rejects(runtime.run(),{code:'1801',source:'application'});
});
test('unbounded JS, promise microtasks, and node loops have finite budgets',async()=>{
  for(const script of ['while(true){}'])
    await assert.rejects(harness([node('js','SCRIPT',{script})],{}, {scriptMs:20}).runtime.run(),{code:'JS_TIMEOUT'});
  // V8 may abort on a timed-out microtask. The production runtime uses a disposable child too.
  const {spawnSync}=require('node:child_process');
  const child=spawnSync(process.execPath,['-e',`const {Runtime}=require(${JSON.stringify(require.resolve('../../main/resources/program/runtime.cjs'))});new Runtime({nodes:[{id:'js',type:'SCRIPT',script:'Promise.resolve().then(()=>{while(true){}})'}]},async()=>({}),{scriptMs:20}).run().catch(e=>{console.log(e.code);process.exitCode=1})`],{timeout:3000,encoding:'utf8'});
  assert(!child.error,child.error?.message);assert.notEqual(child.status,0);
  await assert.rejects(harness([node('w','WHILE',{condition:'true'})],{}, {maxSteps:8}).runtime.run(),{code:'STEP_LIMIT'});
});
test('script has no process, require or host function constructor',async()=>{
  const h=harness([set('a','task.kind','typeof process + ":" + typeof require')]);
  assert.deepEqual(await h.runtime.run(),{kind:'undefined:undefined'});
  await assert.rejects(harness([node('js','SCRIPT',{script:'task.constructor.constructor("return process")()'})]).runtime.run(),{code:'JS_ERROR'});
});
test('system deletion and dangerous assignment names are refused',async()=>{
  await assert.rejects(harness([node('js','SCRIPT',{script:'delete system.counter'})]).runtime.run(),{code:'PARAMETER_DELETE'});
  await assert.rejects(harness([set('a','task.__proto__','{}')]).runtime.run(),{code:'PARAMETER_NAME'});
});
test('WAIT polling does not consume the node step budget',async()=>{
  await harness([node('wait','WAIT',{durationMs:1500})],{}, {maxSteps:3}).runtime.run();
});

test('migration query groups preserve result aliases and navigation completion mappings',async()=>{
  const spec={nodes:[node('old','BLOCK',{children:[node('location','PROTOCOL'),node('speed','PROTOCOL')],
    resultSources:['location','speed'],resultFields:['loc_x','speed_vx'],outputs:{loc_x:'task.x'}}),
    set('fromOld','task.same','results.old.loc_x === result.loc_x'),
    node('navigate','PROTOCOL',{outputs:{ret_code:'task.code'},completionOutputs:{arrived:'task.done'}})]};
  const values={location:{loc_x:3,ret_code:0},speed:{speed_vx:0,ret_code:0},navigate:{ret_code:0,arrived:true}};
  const runtime=new Runtime(spec,async message=>({result:values[message.nodeId]||{},system:{},versions:{}}));
  assert.deepEqual(await runtime.run(),{x:3,same:true,code:0,done:true});
});
test('JSON scripts reject unsafe numbers and external buffer allocations',async()=>{
  await assert.rejects(harness([set('big','task.number','9007199254740993')]).runtime.run(),{code:'JS_ERROR'});
  await assert.rejects(harness([set('nan','task.number','0/0')]).runtime.run(),{code:'JS_ERROR'});
  await assert.rejects(harness([node('typed','SCRIPT',{script:'task.buffer = new Uint8Array(100000000)'})]).runtime.run(),{code:'JS_ERROR'});
});

test('counted REPEAT executes exactly N passes, supports nesting and continues afterwards',async()=>{
  const {runtime,events}=harness([set('zero','task.n','0'),node('outer','REPEAT',{repeatMode:'count',repeatCount:2,children:[
    node('inner','REPEAT',{repeatMode:'count',repeatCount:3,children:[set('inc','task.n','task.n+1')]})]}),
    set('after','task.done','true')]);
  assert.deepEqual(await runtime.run(),{n:6,done:true});
  assert.deepEqual(events.filter(e=>e.type==='iteration'&&e.nodeId==='outer').map(e=>[e.iteration,e.total]),[[1,2],[2,2]]);
});
test('counted REPEAT validates positive integer counts and has a budget per pass',async()=>{
  for(const repeatCount of [0,-1,1.5,1000001,'2',undefined])
    await assert.rejects(harness([node('n','REPEAT',{repeatMode:'count',repeatCount})]).runtime.run(),{code:'REPEAT_COUNT'});
  await assert.rejects(harness([node('n','REPEAT',{repeatMode:'invalid'})]).runtime.run(),{code:'REPEAT_MODE'});
  const h=harness([node('n','REPEAT',{repeatMode:'count',repeatCount:100,children:[set('inc','task.n','(task.n||0)+1')]})],{}, {maxSteps:4});
  assert.deepEqual(await h.runtime.run(),{n:100});
});
test('forever REPEAT yields to pause/stop control and does not exhaust the cumulative step budget',async()=>{
  let passes=0,waits=0;
  const runtime=new Runtime({nodes:[node('forever','REPEAT',{repeatMode:'forever',children:[set('inc','task.n','(task.n||0)+1')]}),set('after','task.bad','true')]},async event=>{
    if(event.type==='iteration')passes++;
    if(event.type==='wait') {assert.equal(event.ms,100);waits++;if(waits===20)return {error:{code:'STOPPED',message:'user stopped'}};}
    return {};
  },{maxSteps:4});
  await assert.rejects(runtime.run(),{code:'STOPPED'});
  assert.equal(passes,20);assert.equal(waits,20);assert.deepEqual(runtime.root,{n:20});
});
test('explicit REPEAT preserves runaway guards inside a pass and in the enclosing WHILE',async()=>{
  await assert.rejects(harness([node('r','REPEAT',{repeatMode:'forever',children:[node('w','WHILE',{condition:'true'})]})],{},{maxSteps:8}).runtime.run(),{code:'STEP_LIMIT'});
  await assert.rejects(harness([node('w','WHILE',{condition:'true',children:[node('r','REPEAT',{repeatMode:'count',repeatCount:1})]})],{},{maxSteps:8}).runtime.run(),{code:'STEP_LIMIT'});
});
