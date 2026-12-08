# JS/XML 程序工程

## 编辑与运行

顶部选择程序或新建，填写名称，点击“保存目录”浏览容器 `~/wcsdata/agv-script` 内的分类目录，可以新建目录。保存后生成以程序名命名的工程文件夹，重开页面恢复上次选择。

左侧显示步骤树，支持展开/折叠。右侧选择节点类型，填写应用/协议、参数、条件、重复次数或 JS 语句，再选择插入位置并添加。点击左树节点进入原位编辑，使用上移/下移/删除调整；ELSEIF/ELSE 须先选中 IF。CALL 的引用步骤展开为只读内容。

保存后点击“运行程序”。当前步骤在同一棵左树高亮并展开当前路径，引用子程序也显示具体步骤。右下方提供暂停、恢复、停止及完成/错误码。运行期间锁定当前编辑，使用启动时冻结的代码与步骤。本页不再显示实例计数、参数覆盖、历史列表或第二棵运行树。默认参数在“参数设置”维护，历史及 10 个并发工作线程仍在后台保留。

## 工程格式

```text
~/wcsdata/agv-script/
  生产线A/
    AP0搬运/
      program.js
      steps.xml
```

源程序原位更新两个文件，数据库保存同一程序 ID 的当前索引与节点定义。系统参数使用独立的并发写入校验，设备节点绑定协议 ID 并读取当前点位。已启动运行冻结当前代码及依赖，下一次保存不会改变运行中的动作。

旧数据库允许多个程序同名。迁移保留原名称与 ID，用 `新程序 (2)` 等文件夹区分，文件选择器显示实际工程路径；未改名/换目录时继续原位保存到各自文件夹，不产生重名冲突。

JS 从同一节点树生成可执行的 async WCS API 调用，示意如下：

```js
module.exports = async function program(wcs) {
  await wcs.step({id:"loop",type:"REPEAT",repeatMode:"count",repeatCount:3}, async () => {
    await wcs.step({id:"set",type:"SET",target:"task.ready",value:true}, async () => {}, []);
  }, []);
};
```

`wcs.step` 使用唯一的现有 JS 节点解释器，保留协议闭环、检查点、应用互斥和暂停控制。代码实际参与运行，SCRIPT 内容仍在有预算的 VM 内执行。“查看 JS”展示已保存代码，JS 语句在 SCRIPT 节点编辑。

XML 根为 `<WcsProject schema="1" main="程序ID">`，`<Program>` 记录 ID/名称，`<Parameters>` 保存默认参数，`<Steps>` 保存节点。`<Node>` 记录 ID/类型/名称；`<Field name="...">JSON</Field>` 保留其他字段的类型，`<Children>` 和 `<Branches>` 保存层级。引用子程序及其默认参数一同嵌入。schema 是文件格式标识，不是源程序版本。

## 导入、导出与持久化

- 导入文件：选择同一工程的 `program.js` 与 `steps.xml`，或导出产生的 ZIP。
- 导入文件夹：选择含上述两个文件的单个工程目录。
- 导入到当前选定的分类目录，重名创建 `程序名 (2)` 等副本，不覆盖原工程。
- 引用子程序随 XML 导入，重新分配程序 ID 并重接 CALL；节点 ID、输入输出和默认参数保留。系统参数属于当前系统配置，不随工程复制。
- JS/XML 不匹配、缺文件、损坏 XML、循环依赖、缺子程序或无效协议引用会拒绝导入。跨系统导入前必须核对目标系统的应用和协议 ID。V43 会转换本机数据库中的工程并刷新受管理的文件。旧款外部 JS/XML 文件如仍引用协议修订号，请从已转换的源工程重新导出。
- 每个工程文件最多 1MiB，最多 64 个依赖程序，CALL 深度最多 16 层；已有节点/快照预算继续生效。拒绝目录越界、符号链接及 XML 外部实体。

文件写入与数据库事务配合，失败恢复原文件并回滚定义；改名/换目录在提交后清理旧生成文件，程序默认参数修改也同步文件。`CAYLEYWCS_PROGRAM_ROOT` 配置根目录；Docker 固定挂载 `/root/wcsdata/agv-script` 到独立持久卷，容器重建仍保留工程。V31 只新增工程路径及索引，旧程序补路径并生成文件，定义和运行历史保持。

## 接口

全部为带 JWT 的 POST JSON：

| 路径 | 请求与结果 |
|---|---|
| `/program/save` | `{id?,name,directory?,definition}`，保存原工程，不需要源程序版本 |
| `/program/project` | `{programId}` → 程序及 `files:{"program.js":...,"steps.xml":...}` |
| `/program/directories` | `{path?,create?}` → 分类目录；create 新建目录 |
| `/program/import` | `{directory?,archive:base64ZIP}` 或 `{directory?,files:[{path,content}]}` → 新程序 |
| `/program/export` | `{programId}` → `{name,content:base64ZIP}` |
| `/program/current` | `{programId}` → 最近运行详情或空对象，不显示历史列表 |

实现：[工程服务](../backend/src/main/java/com/cayleywcs/program/ProgramProjectService.java)、[编解码及生成器](../backend/src/main/java/com/cayleywcs/program/ProgramProjectCodec.java)、[运行时](../backend/src/main/resources/program/runtime.cjs)、[页面](../frontend/src/views/TaskView.vue)。实施前审核见 [计划](program-project-plan.md)。
