// Run only inside a disposable WCS container started against its own test database.
import assert from 'node:assert/strict'
if(process.env.CAYLEY_ISOLATED_TIMEOUT_QA!=='1')throw Error('Set CAYLEY_ISOLATED_TIMEOUT_QA only in an isolated test container.')
const origin='http://127.0.0.1:20021'
let token
async function call(path,data={}) {
 const res=await fetch(origin+path,{method:'POST',headers:{'Content-Type':'application/json',...(token?{Authorization:'Bearer '+token}:{})},body:JSON.stringify(data)})
 return res.json()
}
async function ok(path,data={}){const r=await call(path,data);assert.equal(r.isSuccess,true,path+' '+r.code+' '+r.errorMessage);return r.data}
const probe=async(name,fn)=>{await fn();console.log('PASS '+name)}
token=(await ok('/login',{user_name:process.env.QA_USER,password:process.env.QA_PASS})).access_token
assert.ok(token)
const src=(await ok('/protocol/all')).find(p=>p.protocol_code==='CONVEYOR_SIM')
assert.ok(src)
const testMs=src.timeout_ms===731?907:731
const copy=await ok('/protocol/clone',{id:src.id,app_id:src.app_id})
try{
 const detail=()=>ok('/protocol/detail',{id:copy.id})
 await probe('protocol clone inherits scalar and preserves source identity',async()=>{assert.notEqual(copy.id,src.id);assert.equal((await detail()).timeout_ms,src.timeout_ms)})
 await probe('edit and round-trip new protocol timeout',async()=>{const p=await detail();await ok('/protocol/update',{...p,timeout_ms:testMs});assert.equal((await detail()).timeout_ms,testMs);assert.equal((await ok('/protocol/detail',{id:src.id})).timeout_ms,src.timeout_ms)})
 await probe('missing field from legacy client preserves edited value',async()=>{const p=await detail();delete p.timeout_ms;await ok('/protocol/update',p);assert.equal((await detail()).timeout_ms,testMs)})
 await probe('invalid protocol values are rejected before changes',async()=>{for(const value of [0,-1,99,3.5,'731',null,3600001]){const r=await call('/protocol/update',{...await detail(),timeout_ms:value});assert.equal(r.isSuccess,false,JSON.stringify(value))}assert.equal((await detail()).timeout_ms,testMs)})
 await probe('task protocol catalog uses the saved value',async()=>{const catalog=await ok('/program/protocols');const row=catalog.find(x=>Number(x.protocol_id)===copy.id);assert.equal(Number(row.timeout_ms),testMs)})
 await probe('old endpoint writer is rejected',async()=>{const r=await call('/endpoint/save',{ref:'qa-f427-ep',host:'127.0.0.1',port:20021,timeoutMs:500});assert.equal(r.isSuccess,false)})
 await probe('probe without a protocol is rejected',async()=>{const r=await call('/endpoint/test',{host:'127.0.0.1',port:20021});assert.equal(r.isSuccess,false)})
} finally {
 // A copied protocol can become referenced by existing business validation. The test database is disposable.
 console.log('Disposable fixture id '+copy.id)
}
