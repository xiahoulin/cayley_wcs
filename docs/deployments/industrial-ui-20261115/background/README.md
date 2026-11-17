# 独立后台浏览器续验

任务：TASK-20261115-38A51339，2026-11-15。浏览器插件连接在本会话不可用，实际执行使用本机独立 **Chromium headless shell** 和已安装的 Python Playwright 1.58.0。`headless=True`、临时浏览器上下文、1440×960 CSS 主视口；没有接管用户 Chrome，也没有桌面鼠标、键盘、剪贴板或窗口激活操作。

最终 [全项回执](result-all.json)：**123 项通过，0 失败，0 页面异常，0 失败请求**；浏览器已关闭。开发侧类型检查及 Docker 构建通过。另有 [13 项实际后端运行断言](../../2026-11-15-industrial-ui-api-regression.json)，包含 10 并发及第 11 个任务容量限制。

## 验证内容

- 登录和全部 13 个菜单正常加载真实资源，蓝/橙/灰与设计色值一致；页面无横向溢出，13 个标签保留、关闭非活动标签不切走当前页面。
- 1280、1024、768、390 像素宽度下检查任务、参数、应用和字典布局；表格在自身区域横向滚动，主内容不溢出。
- 应用、协议、故障码、绑定、Webhook、字典维护弹框的边界和 Escape 关闭；嵌套点位弹框返回父层；状态与匹配详情保持覆盖原页。
- 系统参数数字新增、修改、无效 JSON 提示；程序参数作用域；切换菜单后筛选保留。
- 节点名称及 REPEAT 两种模式、次数保存；未保存关闭保护；节点新增、上下移动、删除；生成 JS 预览、ZIP 下载及文件导入，恢复节点及子程序。
- 实际程序树运行高亮、暂停橙色、跨标签保留暂停和参数、恢复原运行、停止、有限程序完成提示、失败节点及 `engine: WAIT_TIMEOUT`。
- 隔离库中应用/协议、故障码、字典类型/项、禁用 Webhook 的创建、编辑和删除；未向外部地址投递事件。
- 正式 Docker 的 13 个页面只读加载，仙工 4 个独立协议及纯站点输入，映射弹框、手动导航弹框仅打开查看，报警历史后台分页。只读接口白名单没有收到写入请求，应用/协议/程序前后配置一致，见 [回执](production-readonly.json)。

后台负例发现并修复两处问题：故障码错误提示在弹框后；字典类型和项缺少必填校验。修复只涉及前端，更新 Docker 后再次执行上述全项检查通过。

## 画面证据

- [正式看板](production-dashboard.png)、[应用列表](production-application.png)、[正式导航映射](production-navigation-mapping.png)。
- [程序完成](task-completed.png)、[暂停高亮](task-paused.png)、[错误码与失败节点](task-failed.png)、[JS 预览](generated-js.png)、[导入后程序树](task-imported.png)。
- [参数保存](parameters-saved.png)、[维护弹框示例](dialog-4.png)、[1024 宽任务页](responsive-1024-task.png)、[390 宽应用页](responsive-390-application.png)。

目录内的 `page-*.png` / `production-*.png` 分别是隔离环境/正式环境截图。截图保留真实业务字段和当时数据，不以原型示例冒充实际设备状态。

## 复跑及清理

脚本为 [industrial_ui_browser_regression.py](../../../../scripts/industrial_ui_browser_regression.py)。先启动 [隔离环境](../../../../scripts/ui_regression_environment.py)，等待后端健康，设置测试账号环境变量 `WCS_TEST_USERNAME`、`WCS_TEST_PASSWORD`；运行 `scripts/industrial_ui_regression.py` 生成程序 fixture，再执行 `scripts/industrial_ui_browser_regression.py`。默认 `--phase all` 包含完整浏览器检查，也可单独选 `visual`、`workflows`、`maintenance`、`production`；后者严格只读。`WCS_HEADLESS_EXECUTABLE` 可指定已安装的独立无头 Chromium，始终以 headless 模式启动。

本次回归后，4 个测试容器及专用网络均已删除，剩余任务容器和网络为 0；正式 WCS 容器和数据卷保持。[清理回执](../../2026-11-15-industrial-ui-background-cleanup.json) 记录删除的准确名称和 ID。
