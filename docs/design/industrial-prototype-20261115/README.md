# 礁盘WCS 工业风交互原型

任务：TASK-20261115-777229B5。仅交付 Figma 设计及点击交互，未修改运行中的 WCS 前后端、Docker、数据库和设备。

- [打开可点击原型](https://www.figma.com/proto/J5NEBzrPnnq1SMtmapc6DO?node-id=5-390&starting-point-node-id=5%3A390&scaling=scale-down&content-scaling=fixed)
- [打开原生设计稿](https://www.figma.com/design/J5NEBzrPnnq1SMtmapc6DO)
- [统一控件与规范](https://www.figma.com/design/J5NEBzrPnnq1SMtmapc6DO?node-id=10-17546)

## 范围与交互

覆盖现有 13 个业务模块、登录页及其维护操作，共 **112 个画面**，其中 **56 个新增、编辑、详情和确认弹框**。维护入口通过 Figma `OVERLAY` 打开；弹框步骤切换使用 `SWAP`；取消、关闭和普通保存使用 `CLOSE`，原业务页面保留。跨业务的“保存并配置协议”等后续操作可以进入相应业务页。

任务编排保留顶部工程工具栏、左侧程序树和右侧节点属性区。节点用类型图标、缩进、分支线、状态色、执行指示、循环次数及完成/跳过标记区分。覆盖 11 类节点，导航/状态/定位/速度独立选择；程序打开、新建、导入、目录、JS 查看、导出及返回映射均用弹框。

设计使用 WMS 品牌蓝 `#2F9AF4`、品牌橙 `#F5A623` 和浅灰页面 `#F3F6FA`，应用名统一为“礁盘WCS”。55 个业务侧栏及登录页复用 WMS 原始 Logo，移除 Workspace 标题、工厂选择区域和工作空间文案。导航和普通交互使用蓝色，保存、运行与登录等关键操作使用橙色；通信、设备作业和实时故障继续独立显示。统一 Noto Sans SC 字体、间距、按钮、表单、标签、表格及弹框。

## 自检

2026-11-15 标签页迭代（TASK-20261115-36B2B7E1）：参考 WMS 的 homePageTabs.vue 与 keep-alive 交互，55 个业务画面接入统一顶部标签。13 个菜单按打开顺序追加，同一菜单不重复打开；实时看板固定保留。切换标签保留模块的原型状态（包括任务选中节点和执行演示状态），关闭当前页返回左侧相邻页，关闭其他页保持当前页；关闭后重新打开回到模块首页并追加到末尾。标签容器支持横向滚动，活动标签配置滚动定位；编辑继续以弹框覆盖当前页面。

已检查保存后的交互规则，并在 Chrome 实际点击验证菜单追加、切换、关闭、REPEAT 节点状态保留和应用编辑弹框。新版预览见 [reefplex-tabs-task.png](reefplex-tabs-task.png)，最终节点、变量及检查回执见 [tabs-receipt.json](tabs-receipt.json)，行为范围见 [tabs-plan.json](tabs-plan.json)。[tabs-final-update.js](tabs-final-update.js) 为既有 Figma 文件的原位交互更新参考，[tabs-interactions.js](tabs-interactions.js) 为对应逻辑；不是生产前端代码，也不是新文件创建脚本。

2026-11-15 补充修正：右侧“节点名称（程序树显示）”与左侧选中节点保持一致，步骤编号跟随选中步骤；节点类型去除重复的英文前缀。“循环送料”对应名称“循环送料”、类型“REPEAT · 重复”、步骤 02。名称仅作显示标签，执行行为由类型及其参数决定。见 node-name-fix.js、node-name-fix-receipt.json 与 repeat-name-fixed.png。

初版逐页导出并查看 112 个画面及统一规范页；全菜单和维护入口均可从看板到达。检查了编辑入口的 Overlay/Swap 类型、关闭入口、字体与原生组件、文字和容器边界。修正了图标缩放、表格列宽、密集表单溢出、运行时编辑锁定、节点新增排序及分支跳过显示。品牌更新后检查了全部 112 个画面的品牌覆盖，并查看看板、REPEAT、登录、应用弹框、运行状态和规范页。原型以原生文字、矢量与组件构成，56 处小尺寸图片填充均为 WMS 原始 Logo，没有整页截图。

品牌来源、颜色、变更节点与检查回执见 [reefplex-brand-update.json](reefplex-brand-update.json)，Logo 存档为 [reefplex-logo.png](reefplex-logo.png)，新版预览为 [reefplex-dashboard.png](reefplex-dashboard.png) 和 [repeat-name-fixed.png](repeat-name-fixed.png)。

实际浏览器点击检查记录见 [交付检查](review.md)。结构回执与全部页面映射见 [figma-receipt.json](figma-receipt.json) 和 [final-inventory.json](final-inventory.json)。

## 文件用途

- `setup.js`、`common.js`、`special.js`、`screens.py`、`screens.json`：初始画面构建材料。
- `refinement-common.js`、`modal-conversion.js`：本轮增量调整参考；最终可编辑稿以 Figma 文件为准，不应重复执行创建脚本。
- `figma-assets.json`：变量、文字样式和组件标识。
- `icons.json`、`prepare_assets.py`、`LUCIDE-LICENSE`：Lucide 图标来源与许可。
- `final-inventory.json`、`figma-receipt.json`：最终覆盖范围和节点回执。

这是点击式交互原型。表单使用示例值，保存、设备指令和任务运行仅演示界面状态，不连接实际服务或设备。动态图与导入示例用于审阅流程，不代表已实现生产前端。
