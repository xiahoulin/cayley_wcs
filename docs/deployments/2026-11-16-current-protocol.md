# 协议原位维护与 Docker 更新

任务：TASK-20261116-45583420。仅维护协议管理的 version 文本字段；内部快照继续保存，不展示编号、指纹、历史列表或启用版本选择。

协议元数据及点位直接在原协议上保存，协议 ID 和人工版本不自动改变。完整定义自动生成内部快照并同步当前应用及仙工功能绑定；已打开连接在提交后重载。已有任务工程中的旧快照引用解析到同一个协议的当前定义，既有工程和参数映射不改写。无效的完整协议修改整体回滚；有活动程序、设备作业或待核对指令时拒绝修改。

新增协议逐个维护点位，定义完整后自动就绪；跨应用复用仍是复制独立协议，不是版本分支或切换。历史模板和已拆分的组合协议继续只读。

验证：前端 type-check / Vite build、Java 打包通过。CurrentProtocolMaintenanceTest 在独立 PostgreSQL + Redis 执行 9 项全部通过，包含真实 Node 程序读取模拟设备、连接自动重载、旧快照不变、旧工程兼容、故障回滚及归属约束。原有 H2 test-flyway 路线因既存 V32 CTE UPDATE SQL 不被 H2 支持，在启动阶段失败；本轮以实际 PostgreSQL 为验证依据，未改写历史迁移。

仅替换 WCS 前后端镜像与容器，沿用所有现有 Compose 覆盖文件、数据卷、环境及资源配置，数据库无结构变更、没有重复备份。数据库与 Redis 容器 ID 保持；9 张配置表（应用、协议、点位、快照、仙工功能绑定、程序、参数、故障码、授权）摘要一致。

部署脚本最初直接比较 Docker Mounts 元数据数组，得到 runtimeSettingsPreserved=false；随后按原始有效 Compose 配置及原镜像环境独立核对，前后端环境、内存、CPU、PID、端口与持久挂载共 12 项全一致。回执保留原始比较值和语义核对详情，脚本已改用按目标路径排序的挂载比较。

独立无头 Chromium 对正式页面只读验证；不操作桌面鼠标、键盘或窗口焦点，不提交保存、运行或设备命令。检查中发现点位编辑弹框 z-index 低于父列表遮罩，已调整为 120/130 并补发前端。13 项页面检查全部通过，无 JS 错误、无业务写请求；截图与逐项结果见 current-protocol-20261116/ui-check.json。

后端最终启动于 2026-11-16 16:08:49（Asia/Tokyo），前端最终补发启动于 16:15:02。后端健康、前端 HTTP 200。

所有本轮 PostgreSQL / Redis 测试容器已删除，无新增持久卷，正式服务保持。

证据：

- [部署回执](2026-11-16-current-protocol-receipt.json)
- [隔离环境清理回执](2026-11-16-current-protocol-test-cleanup.json)
- [页面只读检查](current-protocol-20261116/ui-check.json)
- [定向测试](../../backend/src/test/java/com/cayleywcs/protocol/CurrentProtocolMaintenanceTest.java)
- [验证及清理脚本](../../scripts/test_current_protocol.ps1)
- [部署脚本](../../scripts/deploy_current_protocol.ps1)
