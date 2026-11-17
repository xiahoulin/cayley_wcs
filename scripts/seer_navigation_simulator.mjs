/** Test-only SRC TCP peer. Run on an isolated Docker network; publish control only on loopback. */
import net from 'node:net';
import http from 'node:http';

const initial = () => ({mode:'hold',task_status:4,target_id:'AP0',current_station:'AP0',
  vx:0,vy:0,w:0,is_stop:true,confidence:.95,error:0,statusSilent:false,silenceAfterApi:0,commands:[],queries:{}});
let state=initial();
function reply(api,body) {
  state.queries[api]=(state.queries[api]||0)+1;
  if(api===state.silenceAfterApi)state.statusSilent=true;
  if(api!==3051 && state.statusSilent)return;
  if(api===3051){
    state.commands.push(body);
    if(state.mode==='reject')return {ret_code:60002,err_msg:'station does not exist'};
    if(state.mode==='missing-station')Object.assign(state,{task_status:5,target_id:body.id,vx:0,is_stop:true,error:52701});
    else if(state.mode!=='stale')Object.assign(state,{task_status:2,target_id:body.id,vx:.2,is_stop:false});
    return {ret_code:0,err_msg:''};
  }
  if(api===1004)return {ret_code:0,x:1.25,y:2.5,angle:.1,confidence:state.confidence,current_station:state.current_station};
  if(api===1005)return {ret_code:0,vx:state.vx,vy:state.vy,w:state.w,is_stop:state.is_stop};
  if(api===1020)return {ret_code:0,task_status:state.task_status,task_type:3,target_id:state.target_id};
  if(api===1050)return {ret_code:0,fatals:[],errors:state.error?[{
    [state.error]:1497698402,code:state.error,dateTime:'2026-01-01T00:00:00Z',
    desc:state.error===52701?JSON.stringify(['can not find target id {1}',state.target_id]):'simulated navigation error',
    describe:'',method:'',reason:'',times:1,timestamp:1497698402
  }]:[],warnings:[]};
  throw Error('Unexpected API');
}
for(const [port,apis] of [[19204,[1004,1005,1020,1050]],[19206,[3051]]]) {
  net.createServer(socket=>{
    let buffer=Buffer.alloc(0);socket.on('error',()=>{});
    socket.on('data',bytes=>{
      buffer=Buffer.concat([buffer,bytes]);
      try {while(buffer.length>=16){
        const size=buffer.readUInt32BE(4),api=buffer.readUInt16BE(8),seq=buffer.readUInt16BE(2);
        if(buffer[0]!==0x5a||buffer[1]!==1||size>4096||!apis.includes(api))throw Error('Invalid frame');
        if(buffer.length<16+size)return;
        const payload=size?JSON.parse(buffer.subarray(16,16+size).toString()):{};
        buffer=buffer.subarray(16+size);
        const result=reply(api,payload);if(result===undefined)continue;
        const data=Buffer.from(JSON.stringify(result)),header=Buffer.alloc(16);
        header[0]=0x5a;header[1]=1;header.writeUInt16BE(seq,2);header.writeUInt32BE(data.length,4);
        header.writeUInt16BE(api+10000,8);header.writeUInt16BE(api,10);
        socket.write(header.subarray(0,5));socket.write(Buffer.concat([header.subarray(5),data]));
      }}catch{socket.destroy();}
    });
  }).listen(port,'0.0.0.0');
}
http.createServer((req,res)=>{
  let data='';req.on('data',chunk=>{data+=chunk;if(data.length>8192)req.destroy();});
  req.on('end',()=>{
    try {
      if(req.method==='POST'){
        const update=JSON.parse(data||'{}');if(update.reset)state=initial();
        for(const key of ['mode','task_status','target_id','current_station','vx','vy','w','is_stop','confidence','error','statusSilent','silenceAfterApi'])
          if(Object.hasOwn(update,key))state[key]=update[key];
      }
      res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify(state));
    }catch{res.writeHead(400);res.end('{}');}
  });
}).listen(19180,'0.0.0.0',()=>process.stdout.write('SRC simulator ready\n'));
