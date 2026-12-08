import type { InjectionKey, ShallowRef } from 'vue'

/** Coordinates publication actions with the editor retained by KeepAlive in this layout. */
export interface TaskEditorHandle {
  open(programId:string):Promise<boolean>
  conflict(programId:string, checkDraft:boolean):string
  lock(programId:string):void
  removed(programId:string):void
}
export const taskEditorKey: InjectionKey<ShallowRef<TaskEditorHandle|null>> = Symbol('taskEditor')
