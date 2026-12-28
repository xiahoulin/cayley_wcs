import { localIssue } from '../utils/diagnostic.ts'
import {binding, bindingText} from './model'

/** The navigation adapter serializes the station into its native request. */
export function stationInput(text:string):unknown {
  if(text.startsWith('='))return binding(text)
  // Accept the previous editor's quoted-string form as well as direct station IDs.
  if(text.startsWith('"')) {
    const value=binding(text)
    if(typeof value!=='string')throw new Error(localIssue('NAV_STATION', '导航目标必须是站点名称，例如 AP0'))
    return value
  }
  return text
}

export function stationInputText(value:unknown):string {
  if(typeof value==='string' && !value.startsWith('=') && !value.startsWith('"'))return value
  return bindingText(value)
}
