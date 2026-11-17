import {post} from './client'
import type {ProtocolPoint} from './wcs'
export interface CollectionBinding {id?:number;protocol_id:number;operation_key:string;acquisition_mode:string;interval_ms:number;enabled:boolean;pointIds:number[]}
export interface CollectionProtocol {id:number;name:string;code:string;type:string;collectable:boolean;reason:string;modes:string[];minIntervalMs?:number;faults:boolean;points:ProtocolPoint[]}
export interface CollectionConfiguration {appId:number;appName:string;epoch:number;bindings:CollectionBinding[];protocols:CollectionProtocol[];displayPointIds:number[]}
export const collectionConfiguration=(appId:number)=>post<CollectionConfiguration>('/collection/configuration',{appId})
export const saveCollectionConfiguration=(value:CollectionConfiguration)=>post<CollectionConfiguration>('/collection/save',{appId:value.appId,epoch:value.epoch,bindings:value.bindings,displayPointIds:value.displayPointIds})
