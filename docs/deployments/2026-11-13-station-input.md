# 导航站点直接输入与输出参数说明

任务：`TASK-20261113-6B1D639C`。当前 Docker 前端已更新为 `cayley_wcs-frontend:station-input-20261113`，入口仍为 `http://localhost:5186`。后端、PostgreSQL、Redis 容器保持原实例，数据库仍为 V30；本次无迁移。

## 输入与映射

导航节点的“目标站点”直接填写 `AP0`，前端保存为字符串，现有仙工适配器生成 `{"id":"AP0"}` 和 TCP 帧。旧的引号输入 `"AP0"`、表达式 `=task.station` 继续兼容；数字站点 `123` 不转换为数字。旧节点重开直接显示站点名。

返回值及节点完成信息右侧填写变量目标，可自定义有效名字，例如：

| 左侧返回字段 | 右侧目标示例 | 后续使用 |
|---|---|---|
| ret_code | task.navCode | JS 读取 task.navCode |
| arrived | task.arrived | IF 条件 task.arrived === true |
| current_station | task.currentStation | 后续站点输入 =task.currentStation |

`task.xxx` 在本次运行自动创建/覆盖，当前程序及其内嵌节点共享，不要求预先登记，不回写程序默认参数，也不跨运行共享。引用子程序的 task 独立，须通过 CALL 输入/输出传递。`system.xxx` 必须事先在参数设置中创建同名、类型匹配的系统参数，同租户各任务共享且持久保存。只填写 `arrived` 不合法，必须带 task. 或 system. 前缀。留空不做映射。

所有映射只在节点成功完成后写入；导航失败查看运行错误码，失败回执不作为成功输出赋值。返回为 null 的字段不能写入 string/number/boolean 系统参数，可按需使用 json 类型。

界面增加对应说明和示例；返回映射改为输入时即保存草稿值，修复未失去焦点就切换节点类型时最后一项映射可能丢失的问题。

## 验证与保留

- 前端类型检查、构建及差异格式检查通过。
- 站点输入与映射的浏览器验证 14 项通过：AP0、旧引号写法、表达式、数字/Unicode 站点、切换节点、保存重开和两类映射。保存请求只在浏览器内存中接收，未写入实际 WCS 程序。
- 独立协议浏览器验证 15 项通过；原生 TCP 9 项、JS 运行时 12 项通过。
- 部署保留检查 25 项通过，全部 40 个静态文件与构建产物匹配；原程序、参数、应用配置、协议、快照及导航记录保持一致。

测试未下发实车运动。私有部署配置、数据库比对快照及旧镜像标记保存在仓库外 `%LOCALAPPDATA%/CayleyWCS/deploy/20261113-station-input`；旧前端镜像保留为 `cayley_wcs-frontend:before-station-input-20261113`。机器可读结果见 [验收证据](2026-11-13-station-input-evidence.json)。
