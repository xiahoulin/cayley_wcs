# 本机程序保存目录

任务 TASK-20261116-1FDC56F8。

原目录弹框浏览的是容器内部分类目录。现已移除该弹框与默认 ~/wcsdata/agv-script/ 路径，保存目录入口调用 window.showDirectoryPicker({mode: "readwrite"})。选中本机父目录后，按程序名建立工程文件夹并写入 program.js、steps.xml。目录句柄按程序 ID 存入该浏览器的 IndexedDB；浏览器不向网页提供完整 Windows 路径，因此页面显示所选文件夹名称与程序名。

后台仍生成并保存可运行的 JS/XML 副本。当前端要求本机保存时，先取得目录及写入权限，再保存后台程序并获取其生成文件，最后写入本机。取消/拒绝不调用后台保存；后台已保存但本机写入失败时显示明确提示并保持未完成状态，重试沿用同一个程序 ID。其他工程的同名文件拒绝覆盖，双文件提交失败尝试恢复原文件。未增加程序版本、未修改协议或设备执行逻辑。

验证在独立无头 Chromium 进行，所有 WCS API 均被隔离测试数据拦截。使用原生 FileSystemDirectoryHandle/OPFS 实际写入和读取、IndexedDB 真实句柄持久化；目录选择器以替身验证调用参数、用户激活及取消/拒绝。没有打开 Windows 原生选择器，没有操作鼠标、键盘、窗口焦点，没有写入正式程序或设备。

前端类型检查与构建通过。开发源码及已部署 Docker 前端各执行 22 项用例，通过；无 JS 页面错误或未拦截 API 请求。结果和截图见 [开发检查](local-program-directory-20261116/checks.json)、[部署后检查](local-program-directory-20261116/deployed-checks.json)。

前端镜像为 cayley_wcs-frontend:local-program-directory-20261116。仅替换前端容器，沿用当前所有 Compose 覆盖文件；端口、环境及挂载保持，后台、PG、Redis 容器 ID 保持。没有数据库迁移、重复备份或测试容器。见 [部署回执](2026-11-16-local-program-directory-receipt.json)。

使用时刷新页面，点击“保存目录”或“工程设置→本机保存目录”，在系统文件夹选择器中选定位置并允许写入，然后保存。此功能需要支持 File System Access API 的浏览器（Chrome/Edge 等）与 localhost/HTTPS；非支持环境提示原因并保留 ZIP 导出。

官方依据：[Chrome File System Access](https://developer.chrome.com/docs/capabilities/web-apis/file-system-access)、[MDN showDirectoryPicker](https://developer.mozilla.org/en-US/docs/Web/API/Window/showDirectoryPicker)。
