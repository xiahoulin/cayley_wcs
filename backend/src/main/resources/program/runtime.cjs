'use strict';
const vm = require('node:vm');
const readline = require('node:readline');

class RuntimeError extends Error {
  constructor(code, message, source = 'engine') { super(message); this.code = String(code); this.source = source; }
}
class Runtime {
  constructor(spec, bridge, limits = {}) {
    this.spec = spec; this.bridge = bridge;
    this.timeout = limits.scriptMs || 500;
    this.maxSteps = limits.maxSteps || 100000;
    this.steps = 0; this.stack = []; this.system = {}; this.versions = {};
    this.task = structuredClone(spec.parameters || {}); this.root = this.task;
    this.results = {}; this.last = null; this.current = null;
  }
  async checkpoint(type, node, extra = {}) {
    if (type !== 'wait' && ++this.steps > this.maxSteps) throw new RuntimeError('STEP_LIMIT', '节点执行次数超限');
    this.current = node.id;
    const reply = await this.bridge({ type, nodeId: node.id, stack: this.stack,
      parameters: this.task, rootParameters: this.root, ...extra });
    if (reply.error) throw new RuntimeError(reply.error.code, reply.error.message, reply.error.source);
    this.system = reply.system || this.system; this.versions = reply.versions || this.versions;
    return reply;
  }
  evaluate(source, expression = true) {
    if (typeof source !== 'string' || source.length > 32768) throw new RuntimeError('SCRIPT_SIZE', 'JS内容为空或过长');
    const context = vm.createContext(Object.create(null), { codeGeneration: { strings: false, wasm: false }, microtaskMode: 'afterEvaluate' });
    // JSON is parsed inside the VM: no host object/function prototypes cross the boundary.
    const input = JSON.stringify({ task: this.task, system: this.system, result: this.last, results: this.results });
    const init = `for(const key of ['ArrayBuffer','SharedArrayBuffer','DataView','WebAssembly','Int8Array','Uint8Array','Uint8ClampedArray','Int16Array','Uint16Array','Int32Array','Uint32Array','Float16Array','Float32Array','Float64Array','BigInt64Array','BigUint64Array'])globalThis[key]=undefined;const data=JSON.parse(${JSON.stringify(input)}); let task=data.task, system=data.system, result=data.result, results=data.results;`;
    const numeric = `(key,v)=>{if(typeof v==='number' && (!Number.isFinite(v) || Number.isInteger(v) && !Number.isSafeInteger(v)))throw new Error('数值超出JS安全范围，请使用十进制字符串');return v}`;
    const body = expression ? `JSON.stringify({value:(${source})},${numeric})` : `${source}\n;JSON.stringify({task,system},${numeric})`;
    try {
      const output = new vm.Script(init + body, { filename: `node-${this.current}.js` }).runInContext(context, { timeout: this.timeout });
      if (typeof output !== 'string' || output.length > 262144) throw new RuntimeError('VALUE_LIMIT', '参数结果超过256KiB或不可序列化');
      const parsed = JSON.parse(output);
      if (expression) {
        if (!Object.hasOwn(parsed, 'value')) throw new RuntimeError('VALUE_UNDEFINED', '表达式没有返回可序列化的值');
        return parsed.value;
      }
      return parsed;
    } catch (e) {
      if (e instanceof RuntimeError) throw e;
      throw new RuntimeError(e.code === 'ERR_SCRIPT_EXECUTION_TIMEOUT' ? 'JS_TIMEOUT' : 'JS_ERROR', e.message);
    }
  }
  value(binding) { return binding && typeof binding === 'object' && Object.keys(binding).length === 1 && typeof binding.expr === 'string' ? this.evaluate(binding.expr) : structuredClone(binding); }
  async assign(target, value, node) {
    if (!/^(task|system)\.[A-Za-z_][A-Za-z0-9_]{0,63}$/.test(target) || /\.(?:__proto__|constructor|prototype)$/.test(target))
      throw new RuntimeError('PARAMETER_NAME', '参数目标必须为 task.name 或 system.name');
    const [scope, name] = target.split('.');
    if (scope === 'task') this.task[name] = value;
    else {
      if (this.versions[name] === undefined) throw new RuntimeError('PARAMETER_UNDEFINED', `系统参数未定义: ${name}`);
      await this.checkpoint('systemSet', node, { name, value, version: this.versions[name] });
    }
  }
  async repeat(node, children) {
    const legacy = node.repeatMode == null || node.repeatMode === '';
    const mode = legacy ? node.condition?.trim() === 'true' ? 'count' : node.condition?.trim() === 'false' ? 'forever' : null : node.repeatMode;
    if (mode === null) {
      do { await children(); await this.checkpoint('iteration', node); } while (!this.evaluate(node.condition));
      return;
    }
    if (!['forever', 'count'].includes(mode)) throw new RuntimeError('REPEAT_MODE', '重复方式无效');
    const count = legacy ? 1 : node.repeatCount;
    if (mode === 'count' && (!Number.isInteger(count) || count < 1 || count > 1000000))
      throw new RuntimeError('REPEAT_COUNT', '重复次数必须是1～1000000的整数');
    // Explicit repetition has a budget per pass; the enclosing flow keeps its own budget.
    const parentSteps = this.steps;
    try {
      for (let iteration = 1; mode === 'forever' || iteration <= count; iteration++) {
        this.steps = 0;
        await children();
        await this.checkpoint('iteration', node, {iteration, total: mode === 'count' ? count : null});
        if (mode === 'forever') await this.checkpoint('wait', node, {ms: 100});
      }
    } finally { this.steps = parentSteps; }
  }
  async step(node, children, branches = []) {
      this.stack.push(node.id);
      await this.checkpoint('begin', node);
      switch (node.type) {
        case 'PROGRAM': case 'BLOCK': {
          await children();
          if(node.resultSources) {
            const combined={};
            for(const id of node.resultSources)for(const [field,value] of Object.entries(this.results[id]||{}))
              if(!Object.hasOwn(combined,field))combined[field]=value;
            this.last=Object.fromEntries(node.resultFields.map(field=>{
              if(!Object.hasOwn(combined,field))throw new RuntimeError('OUTPUT_MISSING',`迁移读取结果不存在: ${field}`);
              return [field,combined[field]];
            }));
            this.results[node.id]=this.last;
            for(const [field,target] of Object.entries(node.outputs||{})) {
              if(!Object.hasOwn(this.last,field))throw new RuntimeError('OUTPUT_MISSING',`返回参数不存在: ${field}`);
              await this.assign(target,this.last[field],node);
            }
          }
          break;
        }
        case 'SET': await this.assign(node.target, this.value(node.value), node); break;
        case 'IF': {
          if (this.evaluate(node.condition)) await children();
          else for (const branch of branches) {
            const b = branch.node;
            await this.checkpoint('condition', b);
            if (b.type === 'ELSE' || this.evaluate(b.condition)) { await this.step({ ...b, type: 'BLOCK' }, branch.run); break; }
          }
          break;
        }
        case 'WHILE':
          while (this.evaluate(node.condition)) { await children(); await this.checkpoint('iteration', node); }
          break;
        case 'REPEAT':
          await this.repeat(node, children);
          break;
        case 'WAIT': {
          let elapsed = 0;
          while (node.condition ? !this.evaluate(node.condition) : elapsed < (node.durationMs || 0)) {
            if (node.condition && elapsed >= node.timeoutMs) throw new RuntimeError('WAIT_TIMEOUT', '等待条件超时');
            const ms = Math.min(100, node.condition ? node.timeoutMs - elapsed : node.durationMs - elapsed);
            await this.checkpoint('wait', node, { ms }); elapsed += ms;
          }
          break;
        }
        case 'PROTOCOL': {
          const payload = Object.fromEntries(Object.entries(node.inputs || {}).map(([k, v]) => [k, this.value(v)]));
          const reply = await this.checkpoint('protocol', node, { payload });
          this.last = reply.result; this.results[node.id] = reply.result;
          for (const [field, target] of [...Object.entries(node.outputs || {}),...Object.entries(node.completionOutputs || {})]) {
            if (!Object.hasOwn(reply.result, field)) throw new RuntimeError('OUTPUT_MISSING', `返回参数不存在: ${field}`);
            await this.assign(target, reply.result[field], node);
          }
          break;
        }
        case 'SCRIPT': {
          const before = structuredClone(this.system), versions = {...this.versions}, result = this.evaluate(node.script, false);
          if (!result.task || Array.isArray(result.task) || typeof result.task !== 'object') throw new RuntimeError('PARAMETER_TYPE', 'task必须为对象');
          this.task = result.task; if (this.stack.filter(x => x.startsWith('call:')).length === 0) this.root = this.task;
          if (!result.system || Array.isArray(result.system) || typeof result.system !== 'object') throw new RuntimeError('PARAMETER_TYPE', 'system必须为对象');
          if (Object.keys(before).some(k => !Object.hasOwn(result.system, k))) throw new RuntimeError('PARAMETER_DELETE', '脚本不可删除系统参数');
          for (const [name, value] of Object.entries(result.system)) {
            if (JSON.stringify(before[name]) !== JSON.stringify(value)) {
              // Use the version that the script actually read, even after an earlier write refreshes the bridge.
              this.versions[name] = versions[name]; await this.assign(`system.${name}`, value, node);
            }
          }
          await children(); break;
        }
        case 'CALL': {
          if (!node.programId) { await children(); break; }
          if (this.stack.filter(x => x.startsWith('call:')).length >= 16) throw new RuntimeError('CALL_DEPTH', '子程序调用超过16层');
          const program = this.spec.programs[node.programId];
          if (!program) throw new RuntimeError('PROGRAM_MISSING', '子程序不在本次冻结快照中');
          const inputs = Object.fromEntries(Object.entries(node.inputs || {}).map(([k, v]) => [k, this.value(v)]));
          const parent = this.task, parentResults = this.results; this.results = {}; this.task = { ...structuredClone(program.parameters || {}), ...inputs };
          this.stack.push('call:' + node.programId);
          await this.runProgram(program);
          const output = this.task; this.task = parent; this.stack.pop(); this.last = output; this.results = parentResults; this.results[node.id] = output;
          for (const [field, target] of Object.entries(node.outputs || {})) {
            if (!Object.hasOwn(output, field)) throw new RuntimeError('OUTPUT_MISSING', `子程序返回参数不存在: ${field}`);
            await this.assign(target, output[field], node);
          }
          break;
        }
        default: throw new RuntimeError('NODE_TYPE', `不支持节点: ${node.type}`);
      }
      await this.checkpoint('end', node); this.stack.pop();
  }
  async sequence(nodes) {
    for (const node of nodes || []) await this.step(node, () => this.sequence(node.children),
      (node.branches || []).map(b => ({node: b, run: () => this.sequence(b.children)})));
  }
  async runProgram(program) {
    if (!program.sourceJs) { await this.sequence(program.nodes); return; }
    // Only canonical generated source is supplied by the server; SCRIPT bodies keep their bounded VM.
    const context = vm.createContext({module: {exports: null}}, {codeGeneration: {strings: false, wasm: false}});
    new vm.Script(program.sourceJs, {filename: 'program.js'}).runInContext(context, {timeout: this.timeout});
    if (typeof context.module.exports !== 'function') throw new RuntimeError('PROGRAM_SOURCE', '工程 JS 缺少程序入口');
    await context.module.exports(Object.freeze({step: (node, children, branches) => this.step(node, children, branches)}));
  }
  async run() { await this.runProgram(this.spec); return this.root; }
}

async function main() {
  const lines = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })[Symbol.asyncIterator]();
  const next = async () => { const line = await lines.next(); if (line.done) throw new Error('运行桥已关闭'); return JSON.parse(line.value); };
  const write = message => {
    const data = JSON.stringify(message); if (data.length > 524288) throw new RuntimeError('VALUE_LIMIT', '运行消息超过512KiB');
    process.stdout.write(data + '\n');
  };
  let runtime;
  try {
    const init = await next(); runtime = new Runtime(init.spec, async m => { write(m); return next(); }, init.limits);
    write({ type: 'completed', parameters: await runtime.run() });
  } catch (e) { write({ type: 'failed', nodeId: runtime?.current, stack: runtime?.stack, code: e.code || 'JS_ERROR', source: e.source || 'engine', message: String(e.message).slice(0, 1800) }); }
  finally { process.stdin.destroy(); }
}
module.exports = { Runtime, RuntimeError };
if (require.main === module) main();
