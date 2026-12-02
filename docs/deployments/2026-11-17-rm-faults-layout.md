# RM故障反馈与双系统页面布局

任务：`TASK-20261117-733ACAC7`。

WCS的13个业务页在共同的`MainLayout.vue`中移除重复标题、描述和页码区，保留菜单、可关闭标签、各页操作区及编辑弹框。后台IAB逐个点击所有菜单，均确认标题区为0、控件仍存在，浏览器无控制台错误。

RM新增按机器人维护的故障码模块，并修复仙工1050原生警告解析。WCS的`RobotManagerAdapter.readFaults`接收`faults_known=false`时返回未知状态，兼容旧版RM未带该标记的反馈；不修改WCS原有应用的故障字典。11项`RobotManagerPlatformConnectionTest`通过，包括在线设备故障反馈不完整的用例。

两系统生产编译、类型检查及前后端Docker替换完成；本次WCS镜像为`cayley_wcs-backend:rm-faults-ui-20261117`与`cayley_wcs-frontend:rm-faults-ui-20261117`。健康检查、前端代理通过，Flyway保持V35。

部署时活动程序为0；原20张业务表已有行的稳定字段摘要一致，8个程序、37次运行、1544条事件、1条参数配置和327条原导航记录全部保留。PostgreSQL/Redis容器、挂载卷、发布端口、资源限制和JVM配置保留。未备份全库、未改动原仙工应用及任务参数；未向实车发送动作。

完整本机部署回执：`.logs/2026-11-17-rm-faults-ui-deployment.json`。RM功能与验证详见其项目`docs/verification-2026-11-17.md`。

![WCS去除重复标题后的应用管理页](../../.logs/screenshots/2026-11-17-page-heading-removed.jpg)
