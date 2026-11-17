# 2026-11-16 应用采集重构

任务：`TASK-20261116-BE2BE247`。

统一适配器采集计划，新增应用协议绑定、原点位引用和看板勾选；界面共用原点位编辑器，使用固定应用名称。用户最初要求代码完成后稍后部署，随后明确告知已停止任务并授权本轮部署及后台浏览器验证。

范围与迁移细节见 [应用采集说明](../application-collection.md)。生产部署使用 `scripts/deploy_unified_collection.ps1`，仅更新 WCS 后端/前端，不替换 PostgreSQL/Redis，不改现有挂载、端口及 JVM 运行资源。

## 验证结果

- [后端结果](unified-collection-20261116/backend-checks.json)：54 项通过，0 失败、0 错误、0 跳过。包含 PostgreSQL/Flyway 迁移、SRC 状态与故障、共享传感器、MQTT 实际订阅、HTTP/TCP 点位传输、原导航程序和协议原位更新。保存顺序的兼容修正另外重跑相关采集测试，通过。
- [界面夹具结果](unified-collection-20261116/ui-checks.json)：13 项通过，覆盖固定应用、命令禁止采集、多来源保存、采集与展示联动、共用点位增删改、冲突提示以及 1280/800px 布局。仅使用本机独立后台浏览器和接口夹具。
- [部署后浏览器结果](unified-collection-20261116/deployed-ui-checks.json)：在 `5186` 实际页面验证应用与连接入口、独立 1050、3051 禁止采集、编辑器、范围/周期持久化、传感器订阅及原“往返测试”程序树。暂改一个非关键点位的采集范围和周期，关闭重开确认保存后恢复原设置。看板仍选择原 10 项，按稳定点位身份显示，浏览器控制台错误为 0。
- [恢复核对](unified-collection-20261116/post-browser-preservation.json)：全应用采集范围/周期摘要一致，看板原字段顺序摘要一致；导航记录 327→327，活动程序 0，未请求实车动作。
- [清理回执](2026-11-16-unified-collection-test-cleanup.json)：本任务 PostgreSQL、Redis、MQTT 三个测试容器全部删除，无残留任务容器或持久测试卷；开发服务器已停止。

## 部署与保留

首次部署于 22:47（Asia/Tokyo）完成 V34 迁移，见 [首次迁移回执](unified-collection-20261116/initial-deployment.json)。旧 11 个协议、220 个点位和 11 份快照保持，增加 1050 协议及其 3 个点位、1 份快照。创建 8 个采集绑定、71 个点位引用。

最终版本于 **22:51:46 / 22:51:47（Asia/Tokyo）** 更新重启后端/前端，见 [最终部署回执](2026-11-16-unified-collection-receipt.json)：

- 后端 `cayley_wcs-backend:unified-collection-final-20261116`；前端 `cayley_wcs-frontend:unified-collection-20261116`。
- 后端健康与前端 API 代理通过。原 PostgreSQL/Redis 容器、挂载、端口、环境和运行资源保持。
- 12 张既有配置表的原行摘要保持；6 个应用、8 个程序、程序参数、347 条故障码、设备绑定、网关和传感器配置保留。验证保存将当前用户的旧展示字段名转换为点位身份，展示内容和顺序保持。
- 页面现场仍收到 AGV `54030`，该码未在交付的故障码配置中定义，继续显示“设备码待配置”，未擅自填写含义或判定为无故障。三个传感器原来未配置实际采集端点，继续保留原状态。

实际页面截图：[采集配置](unified-collection-20261116/deployed-collection.jpg)、[实时看板](unified-collection-20261116/deployed-dashboard.jpg)。

## 工作区结构检查

技能同步检查通过（23 个技能、3 个生成端一致）。根 `tools/doctor.py` 仍报告已有的其他工作树/WMS 文档薄指针问题，以及 Windows 子进程编码导致的生成器自检异常；未修改这些跨项目文件。上述问题不属于本次 WCS 业务变更，WCS 编译和定向验证已通过。
