import { localIssue } from '../utils/diagnostic.ts'
import { uuidV4 } from '../utils/uuid.ts'

/** Native directory handles stay on this browser; local paths are never sent to the WCS server. */
export type LocalDirectory = FileSystemDirectoryHandle & {
  queryPermission?: (options: { mode: 'readwrite' }) => Promise<PermissionState>
  requestPermission?: (options: { mode: 'readwrite' }) => Promise<PermissionState>
}
type PickerWindow = Window & { showDirectoryPicker?: (options: { id: string; mode: 'readwrite'; startIn?: FileSystemDirectoryHandle }) => Promise<LocalDirectory> }
const fileNames = ['program.js', 'steps.xml'] as const
let connection: Promise<IDBDatabase> | undefined

function database() {
  if (!connection) connection = new Promise<IDBDatabase>((resolve, reject) => {
    const request = indexedDB.open('cayleywcs-local-programs', 1)
    request.onupgradeneeded = () => request.result.createObjectStore('directories')
    request.onsuccess = () => {
      const db = request.result
      db.onversionchange = () => { db.close(); connection = undefined }
      resolve(db)
    }
    request.onerror = () => { connection = undefined; reject(request.error) }
  })
  return connection
}
export async function rememberedDirectory(programId: string): Promise<LocalDirectory | null> {
  if (!programId) return null
  const db = await database()
  return new Promise((resolve, reject) => {
    const request = db.transaction('directories').objectStore('directories').get(programId)
    request.onsuccess = () => resolve(request.result?.kind === 'directory' ? request.result : null)
    request.onerror = () => reject(request.error)
  })
}
export async function rememberDirectory(programId: string, directory: LocalDirectory) {
  const db = await database()
  return new Promise<void>((resolve, reject) => {
    const transaction = db.transaction('directories', 'readwrite')
    transaction.objectStore('directories').put(directory, programId)
    transaction.oncomplete = () => resolve()
    transaction.onerror = () => reject(transaction.error)
    transaction.onabort = () => reject(transaction.error)
  })
}
export function supportsLocalDirectory() {
  return window.isSecureContext && typeof (window as PickerWindow).showDirectoryPicker === 'function'
}
export function pickLocalDirectory(previous?: LocalDirectory | null) {
  const picker = (window as PickerWindow).showDirectoryPicker
  if (!window.isSecureContext || !picker) throw new Error(localIssue('DIRECTORY_UNSUPPORTED', '本机目录保存需要使用 Chrome 或 Edge，并通过 localhost 或 HTTPS 打开 WCS。也可使用“导出”下载工程。'))
  // Invoke before network/storage awaits so the native picker retains the button's user activation.
  return picker.call(window, { id: 'wcs-program-save', mode: 'readwrite', ...(previous ? { startIn: previous } : {}) })
}
export async function directoryAllowsWrite(directory: LocalDirectory) {
  return (await directory.queryPermission?.({ mode: 'readwrite' })) === 'granted'
}
export async function waitForDirectoryAccess<T>(
  operation: () => Promise<T>, controller: AbortController, timeoutMs = 30_000,
): Promise<T> {
  const { signal } = controller
  signal.throwIfAborted()
  let cancel!: () => void
  const cancelled = new Promise<never>((_, reject) => {
    cancel = () => reject(signal.reason)
    signal.addEventListener('abort', cancel, { once: true })
  })
  const timer = setTimeout(() => controller.abort(new Error(localIssue('DIRECTORY_TIMEOUT', '等待本机保存目录超时。请关闭浏览器的目录或权限提示，再点击「保存目录」重新选择。'))), timeoutMs)
  try {
    return await Promise.race([operation(), cancelled])
  } finally {
    clearTimeout(timer)
    signal.removeEventListener('abort', cancel)
  }
}
export function isPickerCancelled(error: unknown) { return error instanceof DOMException && error.name === 'AbortError' }
export function localProjectName(name: string) {
  const value = name.trim()
  if (!value || value.length > 160 || /[\\/:*?"<>|\x00-\x1f]/.test(value) || /[. ]$/.test(value)
    || /^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|$)/i.test(value))
    throw new Error(localIssue('PROJECT_FILENAME', '程序名不能包含路径符号、系统保留名称或末尾空格/点，且不能超过160个字符。'))
  return value
}
function mainId(xml: string) {
  const document = new DOMParser().parseFromString(xml, 'application/xml')
  return document.querySelector('parsererror') || document.documentElement.tagName !== 'WcsProject' ? null : document.documentElement.getAttribute('main')
}
async function existingFile(directory: FileSystemDirectoryHandle, name: string): Promise<File | null> {
  try { return await (await directory.getFileHandle(name)).getFile() }
  catch (error) { if (error instanceof DOMException && error.name === 'NotFoundError') return null; throw error }
}
export async function writeLocalProject(parent: LocalDirectory, name: string, programId: string, files: Record<string, string>) {
  return withFileLock(programId, () => writeFiles(parent, name, programId, files))
}
function withFileLock<T>(programId:string, work:()=>Promise<T>):Promise<T> {
  // Some deployments are served over HTTP and have no native directory or lock API.
  return navigator.locks ? navigator.locks.request('wcs-project-files:' + programId, work) : work()
}
async function writeFiles(parent: LocalDirectory, name: string, programId: string, files: Record<string, string>) {
  const folder = localProjectName(name)
  if (!fileNames.every(file => typeof files[file] === 'string' && files[file].length > 0) || mainId(files['steps.xml']!) !== programId)
    throw new Error(localIssue('PROJECT_FILES_INVALID', '生成的 JS/XML 工程不完整或不匹配，本机文件未更新。', '请核对工程版本并重新导出'))
  const directory = await parent.getDirectoryHandle(folder, { create: true })
  const previous = new Map<string, Uint8Array | null>()
  for (const file of fileNames) {
    const old = await existingFile(directory, file)
    previous.set(file, old ? new Uint8Array(await old.arrayBuffer()) : null)
  }
  const oldXml = previous.get('steps.xml'), oldJs = previous.get('program.js')
  if (oldXml ? mainId(new TextDecoder().decode(oldXml)) !== programId : oldJs !== null)
    throw new Error(localIssue('PROJECT_FILE_CONFLICT', '所选目录下已有同名的其他工程或文件，请更换保存目录或程序名。'))
  await recordCopy(programId, parent, folder)
  const streams: FileSystemWritableFileStream[] = [], touched: string[] = []
  try {
    for (const file of fileNames) {
      const handle = await directory.getFileHandle(file, { create: true }); touched.push(file)
      const stream = await handle.createWritable(); streams.push(stream)
      await stream.write(files[file]!)
    }
    for (const stream of streams) await stream.close()
  } catch (error) {
    for (const stream of streams) try { await stream.abort() } catch { /* Already committed/aborted. */ }
    let restored = true
    for (const file of touched) try {
      const old = previous.get(file)
      if (old === null) await directory.removeEntry(file)
      else { const stream = await (await directory.getFileHandle(file)).createWritable(); await stream.write(old!); await stream.close() }
    } catch { restored = false }
    if (!restored) throw new Error(localIssue('PROJECT_RESTORE_FAILED', '本机文件写入失败，旧文件未能完整恢复，请检查文件夹权限和磁盘空间后重新保存。'))
    throw error
  }
  return `${parent.name}/${folder}/`
}

type Copy = { parent: LocalDirectory; folder: string }
const copiesOf = (programId: string) => IDBKeyRange.bound(['copy', programId], ['copy', programId, []])
async function copies(programId: string): Promise<Copy[]> {
  const db = await database()
  return new Promise((resolve, reject) => {
    const request = db.transaction('directories').objectStore('directories').getAll(copiesOf(programId))
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error)
  })
}
async function changeBookmarks(work: (store: IDBObjectStore) => void) {
  const db = await database()
  await new Promise<void>((resolve, reject) => {
    const tx = db.transaction('directories', 'readwrite')
    work(tx.objectStore('directories'))
    tx.oncomplete = () => resolve()
    tx.onabort = () => reject(tx.error)
  })
}
async function recordCopy(programId: string, parent: LocalDirectory, folder: string) {
  for (const entry of await copies(programId))
    if (entry.folder === folder && await entry.parent.isSameEntry(parent)) return
  await changeBookmarks(store => store.put({ parent, folder }, ['copy', programId, uuidV4()]))
}

async function removeCopy({parent, folder}: Copy, programId: string) {
  localProjectName(folder)
  if (!await directoryAllowsWrite(parent) && await parent.requestPermission?.({mode:'readwrite'}) !== 'granted')
    throw new Error(localIssue('DIRECTORY_ACCESS', `请允许浏览器访问「${parent.name}」后重试。`))
  let dir: FileSystemDirectoryHandle
  try { dir = await parent.getDirectoryHandle(folder) }
  catch (e) { if (e instanceof DOMException && e.name === 'NotFoundError') return; throw e }
  const xml = await existingFile(dir, 'steps.xml')
  if (!xml) {
    if (await existingFile(dir, 'program.js')) throw new Error(localIssue('PROJECT_XML_MISSING', `「${parent.name}/${folder}」缺少 steps.xml，无法核实 program.js 归属。请核对本机文件。`))
    return
  }
  const owner = mainId(await xml.text())
  if (!owner) throw new Error(localIssue('PROJECT_XML_INVALID', `「${parent.name}/${folder}/steps.xml」无法识别，请核对本机文件。`))
  if (owner !== programId) return  // A different project now owns the directory.
  // Keep the ownership marker until the JS is removed so a failed operation is retryable.
  if (await existingFile(dir, 'program.js')) await dir.removeEntry('program.js')
  await dir.removeEntry('steps.xml')
  try { await parent.removeEntry(folder) }
  catch (e) { if (!(e instanceof DOMException && ['InvalidModificationError', 'NotFoundError'].includes(e.name))) throw e }
}
type PendingCleanup = { programId: string; projectName: string }
const pendingPrefix = (scope: string) => 'wcs.project-cleanup.' + encodeURIComponent(scope) + '/'
export function rememberDeleteRequest(programId: string, projectName: string, scope: string) {
  if (!programId || !scope) throw new Error(localIssue('PROJECT_OWNER_UNKNOWN', '无法确认任务或当前登录账号，本机文件未清理。', '请核对任务和当前账号'))
  localStorage.setItem(pendingPrefix(scope) + programId, projectName)
}
export function forgetDeleteRequest(programId: string, scope: string) {
  localStorage.removeItem(pendingPrefix(scope) + programId)
}
export function listPendingProjectCleanups(scope: string): PendingCleanup[] {
  if (!scope) return []
  const prefix = pendingPrefix(scope)
  const result: PendingCleanup[] = []
  for (const key of Object.keys(localStorage)) {
    if (!key.startsWith(prefix)) continue
    const programId = key.slice(prefix.length), projectName = localStorage.getItem(key)
    if (programId && projectName) result.push({programId, projectName})
  }
  return result
}
/** Called only after the server confirms deletion, or on explicit retry of that deletion. */
export async function cleanupDeletedProject(programId: string, projectName: string, scope: string) {
  rememberDeleteRequest(programId, projectName, scope)
  await withFileLock(programId, async () => {
    const locations = await copies(programId)
    const legacy = await rememberedDirectory(programId)
    // Older editors only recorded the most recently chosen parent, without a folder name.
    if (legacy && !locations.length) locations.push({ parent: legacy, folder: projectName })
    for (const location of locations) await removeCopy(location, programId)
    await changeBookmarks(store => { store.delete(copiesOf(programId)); store.delete(programId) })
    forgetDeleteRequest(programId, scope)
  })
}
