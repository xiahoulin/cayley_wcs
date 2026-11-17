# REPEAT 两种重复方式

任务：`TASK-20261113-BE561B98`。根据用户要求，将原先填写 UNTIL 条件的 REPEAT 编辑器改为“一直重复”和“重复几次”。

## 行为与兼容

- 一直重复：持续执行全部子节点，每轮让出 100ms，支持暂停、恢复和停止。
- 重复几次：输入 1～1000000 的整数，完整执行指定轮数后继续下一节点，新节点默认 1 次；前后端均拒绝空值、零、负数、小数和超范围次数。
- 支持循环嵌套和协议子节点。重复计数写入 `iteration` 事件，执行步数按每轮限制，内部及外层 WHILE、JS 脚本仍有执行预算。
- 保存字段为 `repeatMode=forever/count` 和 `repeatCount`。旧 `UNTIL true/false` 等价显示为 1 次/一直重复，旧自定义条件继续按原语义运行，选择新模式才替换旧条件。现有数据库定义和运行历史不批量改写。

实现：[任务页](../../frontend/src/views/TaskView.vue)、[节点模型](../../frontend/src/program/model.ts)、[程序校验](../../backend/src/main/java/com/cayleywcs/program/ProgramJson.java)、[JS 运行时](../../backend/src/main/resources/program/runtime.cjs)。使用说明见 [任务引擎](../js-program-engine.md)。

## 验证

- 16 项 [JS 运行时测试](../../backend/src/test/js/runtime.test.cjs) 全部通过，包括精确次数、2×3 嵌套、长期重复、停止及内外层失控保护。
- 18 项 [后端集成测试](../../backend/src/test/java/com/cayleywcs/program/ProgramRuntimeIntegrationTest.java) 全部通过，包括真实 sim 协议执行 3 次、正常释放应用占用，以及一直重复的暂停/恢复/停止。
- 前端类型检查、Vite 构建和后端打包通过。
- 18 项 [浏览器验收](../../frontend/tests/repeat-modes-ui.mjs) 全部通过：在隔离 Docker 的实际页面和后端中验证选项、数字输入、保存回显、3 次完成、一直重复控制、非法次数拦截和旧条件兼容；无浏览器异常。已检查次数与暂停状态截图。

## 当前 Docker

前后端于 **2026-11-13 18:27:12（Asia/Tokyo）** 更新并重启，镜像分别为 `cayley_wcs-backend:repeat-modes-20261113` 和 `cayley_wcs-frontend:repeat-modes-20261113`。部署后健康接口与前端代理正常，后端 JAR 和全部前端文件的 SHA-256 与测试产物一致。

数据库仍为 V30。对比更新前后的 32 张业务表，程序、参数、设备配置和历史数据保持一致，仅排除应用在线状态/更新时间与 webhook 游标的正常变化字段。PostgreSQL/Redis 没有重建或重启，环境变量、挂载文件、端口和资源配置保持原样，AGV 连接状态为 RUNNING。未执行实车运动、数据库迁移、全量数据库备份或 JVM 排查。

结果见 [脱敏验收证据](2026-11-13-repeat-modes-evidence.json)。原始配置、日志和截图保存在仓库外的本机部署目录。刷新当前页面即可使用新的选项。
