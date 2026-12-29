import { localIssue, type Diagnostic, type RmDiagnostic } from '../utils/diagnostic.ts'
import {parsePointJson} from '../utils/pointJson.ts'
import {uuidV4} from '../utils/uuid.ts'
export interface ProgramNode {
  id:string; type:string; label?:string; children?:ProgramNode[]; branches?:ProgramNode[]
  appId?:number; protocolId?:number; operation?:string; timeoutMs?:number; navigationTimeoutMs?:number
  inputs?:Record<string,unknown>; outputs?:Record<string,string>; target?:string; value?:unknown
  completionOutputs?:Record<string,string>; resultSources?:string[]; resultFields?:string[]
  includeRaw?:boolean; includeLastNavigationReceipt?:boolean
  condition?:string; durationMs?:number; script?:string; programId?:string
  repeatMode?:'forever'|'count'; repeatCount?:number
  taskName?:string
  taskCode?:string
  ownerAppId?:number
  protocolAppId?:number
  protocolMode?:'task'|'stacker'
  protocolCode?:string
  supportedTaskTypes?:number[]
  inputMappings?:Record<string,string>
  outputMappings?:Record<string,string>
}
export interface Program {id:string;name:string;directory?:string;projectPath?:string;project_path?:string;definition:{nodes:ProgramNode[]}}
export interface Field {field_name:string;logical_type:string;required:boolean;address?:string;default_value?:unknown;constraints?:unknown;group?:string;description?:string}
export interface TaskContractField extends Field {
  symbol_name:string
  direction:'request'|'response'
  nullable:boolean
}
export interface TaskContract {code:string;name:string;points:TaskContractField[]}
export interface CallingApplication {id:number;app_name:string;app_code:string;protocol_id?:number}
export interface OperationSchema {label:string;description:string;inputs:Field[];outputs:Field[];completion_outputs?:Field[]}
export interface Catalog {merged_into_app_id?:number|null;app_id:number;app_name:string;protocol_id:number;protocol_name:string;timeout_ms?:number;adapter_type?:string;function_api?:number;available:boolean;reason:string;inputs?:Field[];outputs?:Field[];operations:string[];operation_schemas?:Record<string,OperationSchema>}
export interface ProtocolOperation {
  nodeId?:string
  phase?:string
  attempt?:number
  reason?:string
  timeoutMs?:number
  rmRecovery?:{action?:string;inputs?:{station?:unknown}}
  rmError?:RmDiagnostic
}
interface TaskFault {
  code?:string
  source?:string
  message?:string
  step?:{nodeId?:string}
  rawCode?:string|number
  diagnostic?:Diagnostic
  rmError?:RmDiagnostic
}
export interface Run {id:string;program_id:string;state:string;current_node?:string;protocol_operation?:ProtocolOperation;fault?:TaskFault;current_stack?:string[];parameters?:Record<string,unknown>;error_code?:string;error_source?:string;message?:string;started_at:number;finished_at?:number;snapshot?:{nodes:ProgramNode[];programs:Record<string,{nodes:ProgramNode[]}>};events?:{seq:number;node_id:string;event_type:string;detail:unknown}[];leases?:{app_id:number;uncertain:boolean}[]}
export const terminal=(s:string)=>['completed','failed','cancelled','interrupted'].includes(s)
export const pretty=(v:unknown)=>JSON.stringify(v??null,null,2)
export const bindingText=(v:unknown)=>v && typeof v==='object' && 'expr' in v?'='+String(v.expr):pretty(v)
export const binding=(s:string):unknown=>s.startsWith('=')?{expr:s.slice(1)}:parsePointJson(s)
export interface TreeRow {node:ProgramNode;depth:number;parent:ProgramNode[]}
export function flatten(nodes:ProgramNode[],depth=0):TreeRow[]{return nodes.flatMap(node=>[{node,depth,parent:nodes},...flatten(node.children||[],depth+1),...flatten(node.branches||[],depth+1)])}
export function makeNode(type:string):ProgramNode{
  const n:ProgramNode={id:uuidV4(),type,label:type}
  if(['TASK','BLOCK','IF','ELSEIF','ELSE','WHILE','REPEAT','CALL','SCRIPT'].includes(type))n.children=[]
  if(['IF','ELSEIF','WHILE'].includes(type))n.condition='true'
  if(type==='REPEAT'){n.repeatMode='count';n.repeatCount=1}
  if(type==='IF')n.branches=[]
  if(type==='SET'){n.target='task.value';n.value=0}
  if(type==='WAIT')n.durationMs=1000
  if(type==='SCRIPT')n.script='// task / system / result / results\ntask.value = 1;'
  if(type==='PROTOCOL'){n.operation='execute';n.inputs={};n.outputs={}}
  return n
}
export const maxRepeatCount=1000000
export function repeatModeOf(n:ProgramNode):'forever'|'count'|''{
  if(n.repeatMode)return n.repeatMode
  return n.condition?.trim()==='true'?'count':n.condition?.trim()==='false'?'forever':''
}
export const repeatCountOf=(n:ProgramNode)=>n.repeatMode==='count'?n.repeatCount:1
export function setRepeatMode(n:ProgramNode,mode:'forever'|'count'){
  n.repeatMode=mode;delete n.condition
  if(mode==='count')n.repeatCount=Number.isInteger(n.repeatCount)&&n.repeatCount!>0?n.repeatCount:1
  else delete n.repeatCount
}
export function setRepeatCount(n:ProgramNode,value:string){n.repeatMode='count';n.repeatCount=value===''?undefined:Number(value);delete n.condition}
export function validateRepeats(nodes:ProgramNode[]){
  for(const {node:n} of flatten(nodes))if(n.type==='REPEAT'&&n.repeatMode==='count'){
    if(!Number.isInteger(n.repeatCount)||n.repeatCount!<1||n.repeatCount!>maxRepeatCount)throw new Error(localIssue('REPEAT_COUNT', '重复次数必须是 1～1000000 的整数'))
  }
}
