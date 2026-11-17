"""Design inventory from current Vue routes. Demonstration values are synthetic."""
import json
from pathlib import Path

ROOT=Path(__file__).parent
S=[]
def add(id,title,kind='listing',**kw):
    S.append(dict(id=id,title=title,kind=kind,**kw))
def A(*items): return {'actions':items}
def T(label,kind='success'): return {'tag':label,'kind':kind}
def edit(id,title,active,back,groups,**kw): add(id,title,'editor',active=active,back=back,groups=groups,**kw)
def fields(title,*rows,**kw): return dict(title=title,fields=rows,**kw)

add('dashboard','实时看板','dashboard')
add('task','任务编排','task',node='PROTOCOL')
add('parameters','参数设置',subtitle='系统参数跨程序共享；任务参数在每次运行中独立。',filterLabel='参数作用域',filter='系统参数 · system',filterTarget='parameters-task',add=['新建参数','parameter-new'],headers=['参数名','类型','当前值','作用域','操作'],widths=[2,1,2,1,1.4],rows=[['system.test_param','number','0','当前租户',A(['编辑','parameter-edit'],['删除','parameter-delete'])]],note='修改系统参数将在任务下一次检查点读取时生效。',bottom=[['切换任务参数','parameters-task']])
add('alarm','报警中心',subtitle='实时报警与历史记录分离；报警内容来自应用故障码配置。',tabs=[['活动报警','alarm','primary'],['历史记录','alarm-history']],filter='仙工 AGV 01',add=['故障复位','alarm-reset'],headers=['级别','设备 / 故障码','报警信息','状态','触发时间','操作'],widths=[.8,1.5,2,1,1.5,1.3],rows=[[T('错误','danger'),'仙工 AGV 01 / 52200','机器人被阻挡',T('待确认','warning'),'11-15 15:24:18',A(['详情','alarm-detail'],['确认','alarm-ack'])]],note='此页为报警场景示例，展示设备反馈、配置释义和处理流程。',noteKind='warning')
add('stats','运行统计','stats')
add('application','应用管理',subtitle='集中维护上位应用、设备适配器和连接配置。',add=['新建应用','app-new'],headers=['应用名称 / 编码','方向','设备类型','适配器 / 协议','状态','操作'],widths=[2.2,.8,1,1.8,.8,1.8],rows=[['仙工 AGV 01\nSEER_AGV_01','下位','AGV','仙工 SRC · 4 个独立协议',T('启用'),A(['编辑','app-edit'],['协议','protocol'],['密钥','app-secret'])],['立库堆垛机\nPALLET_SIM','下位','堆垛机','标准适配器 · OPC UA',T('启用'),A(['编辑','app-standard'],['协议','protocol'])],['主 WMS\nWMS-MAIN','上位','业务系统','标准适配器',T('启用'),A(['编辑','app-upstream'],['授权','binding-grant'])],['振动传感器\nSENSOR_1_80','下位','传感器','共享 Modbus 网关',T('启用'),A(['编辑','app-sensor'],['采集','conn-collection'])],['噪声传感器\nSENSOR_1_1','下位','传感器','共享 Modbus 网关',T('启用'),A(['编辑','app-sensor'])],['红外温度传感器\nSENSOR_1_2','下位','传感器','共享 Modbus 网关',T('启用'),A(['编辑','app-sensor'])]],bottom=[['删除应用示例','app-delete']])
add('protocol','协议管理',subtitle='先选择应用，再维护该应用下独立的协议与点位。',filter='仙工 AGV 01',filterLabel='所属应用',add=['新建协议','protocol-new'],headers=['协议名称','功能号','类型','版本','发布状态','操作'],widths=[2.3,.8,1,.9,1,2],rows=[['站点导航','3051','SEER TCP','v1.0',T('已发布'),A(['点位与版本','protocol-points'],['复制草稿','protocol-copy'])],['导航状态','1020','SEER TCP','v1.0',T('已发布'),A(['点位与版本','protocol-status'])],['定位查询','1004','SEER TCP','v1.0',T('已发布'),A(['点位与版本','protocol-location'])],['速度查询','1005','SEER TCP','v1.0',T('已发布'),A(['点位与版本','protocol-speed'])],['站点导航 · 调整草稿','3051','SEER TCP','v1.1',T('草稿','warning'),A(['编辑','protocol-edit'],['点位','protocol-draft'])]],bottom=[['历史组合协议与模板','protocol-legacy'],['应用配置','app-edit']])
add('fault-code','故障码',subtitle='每个应用独立维护故障码；运行时只使用此处已配置的释义。',filter='仙工 AGV 01',filterLabel='所属应用',add=['新建故障码','fault-new'],headers=['故障码','级别','名称','处理建议','资料来源','操作'],widths=[.7,.7,1.6,2.4,1.5,.7],rows=[['52101',T('错误','danger'),'激光数据无效','核对激光滤波参数','仙工交付手册',A(['编辑','fault-edit'])],['52200',T('错误','danger'),'机器人被阻挡','移除障碍物，检查碰撞 DI','仙工交付手册',A(['编辑','fault-edit'])],['52202',T('错误','danger'),'自动充电失败','核对充电桩、识别文件与充电反馈','仙工交付手册',A(['编辑','fault-edit'])],['52701',T('错误','danger'),'找不到目标点','核对站点是否在地图中，区分大小写','仙工交付手册',A(['编辑','fault-edit'])],['54004',T('警告','warning'),'控制器急停触发','检查急停按钮与电气连接','仙工交付手册',A(['编辑','fault-edit'])]],total='共 299 条配置 · 本页展示 5 条',note='未配置的设备码显示为“待配置”，不会被自动解释为某项已知故障。',bottom=[['删除配置示例','fault-delete']])
add('connection','连接监控',subtitle='连接状态、设备实际作业和点位反馈分开查看。',add=['接入 AGV / 传感器','conn-vehicle'],headers=['设备应用','适配器','通信状态','最近心跳','操作'],widths=[1.8,1.4,1.2,1.3,3.1],rows=[['仙工 AGV 01','仙工 SRC TCP',T('通信正常'),'15:24:32',A(['状态','conn-state'],['导航','conn-navigation'],['配置','conn-collection'],['重连','conn-reconnect'],['断开','conn-close'])],['立库堆垛机','标准 OPC UA',T('通信正常'),'15:24:32',A(['状态','conn-stacker'],['重连','conn-reconnect'])],['振动传感器','共享 Modbus 网关',T('未连接','muted'),'—',A(['状态','conn-sensor'],['采集配置','conn-collection'])],['噪声传感器','共享 Modbus 网关',T('未连接','muted'),'—',A(['状态','conn-sensor'],['采集配置','conn-collection'])],['红外温度传感器','共享 Modbus 网关',T('未连接','muted'),'—',A(['状态','conn-sensor'],['采集配置','conn-collection'])]],metrics=[['设备应用','5'],['通信正常','2','success'],['连接槽','2 / 10'],['待接入传感器','3','muted']])
add('binding-grant','授权绑定','grant')
add('binding-detail','绑定明细',subtitle='按上位应用和下位设备查看精确授权范围。',add=['新建绑定','binding-new'],headers=['上位应用','下位设备','权限范围','状态','备注','操作'],widths=[1.4,1.6,1.3,.8,1.6,1.3],rows=[['主 WMS','立库堆垛机','读取 / 下发',T('启用'),'生产物流设备',A(['编辑','binding-edit'],['删除','binding-delete'])]],bottom=[['批量授权','binding-grant']])
add('webhook','Webhook',subtitle='统一管理业务事件回调及投递记录。',add=['新建订阅','webhook-new'],headers=['订阅名称','回调地址','订阅事件','作用域','状态','操作'],widths=[1.3,2,1.6,1.1,.7,1.5],rows=[['WMS 作业回执','https://wms.example.com/wcs/hook','task.completed\ntask.failed','全部设备',T('启用'),A(['投递','webhook-deliveries'],['编辑','webhook-edit'])],['设备告警通知','https://wms.example.com/alarm','alarm.raised\nalarm.cleared','仙工 AGV 01',T('启用'),A(['投递','webhook-deliveries'],['编辑','webhook-edit'])]],bottom=[['删除订阅示例','webhook-delete']])
add('dict','数据字典','dictionary')
add('login','登录','login')

edit('dashboard-edit','看板展示编辑','dashboard','dashboard',[dict(title='仙工 AGV 01',note='只选择需要在设备卡片中展示的点位，通信与故障状态始终独立显示。',checks=[['当前站点',True],['目标站点',True],['导航任务状态',True],['电池电量',True],['实时速度',True],['定位置信度',False]])],aside='卡片内每行显示两个点位；选项按账号和应用保存。',saveLabel='保存展示',summary=[['已选择','5 个点位'],['应用','仙工 AGV 01']])
add('dashboard-fault','实时看板','dashboard',fault=True)
add('dashboard-clear','实时看板','dashboard',cleared=True)

# Every supported program-node editor and program project dialog is represented.
for node,title in [('IF','IF 条件'),('ELSEIF','ELSEIF 分支'),('ELSE','ELSE 分支'),('WHILE','WHILE 循环'),('WAIT','WAIT 等待'),('REPEAT','REPEAT 一直重复'),('SET','SET 参数'),('CALL','CALL 子程序'),('SCRIPT','JS 语句块'),('BLOCK','节点组')]:
    add('task-'+node.lower(),'任务编排','task',node=node)
add('task-repeat-count','任务编排','task',node='REPEAT',repeatCount=True)
add('task-node-menu','任务编排','task',node='MENU')
add('task-protocol-select','任务编排','task',node='SELECT')
edit('task-output','导航节点 · 超时与返回映射','task','task',[fields('超时设置',['下发超时 / ms','10000'],['到站等待上限 / ms','0 · 持续等待']),fields('协议原生返回值',['ret_code →','task.navCode'],['err_msg →','task.navMessage']),fields('节点完成信息 · WCS 判定',['arrived →','task.arrived'],['task_status →','task.navStatus'],['target_id →','task.target'],['current_station →','task.currentStation'],['is_stop →','task.isStop']),dict(note='留空不映射。task.* 在本程序运行中使用；system.* 写入系统参数。')],saveLabel='应用到节点',aside='3051 原生回执与 WCS 到站判定分开展示。到站等待上限为 0 时，持续等待最终目标到位或设备报错。')
for state in ['running','paused','completed','failed','stopped','added','moved','collapsed']:
    add('task-'+state,'任务编排','task',node='PROTOCOL',state=state)
edit('task-new','新建程序','task','task',[fields('工程信息',['程序名称 *','产线送料'],['保存目录','/生产任务','select','task-directory']),dict(title='工程文件',text='每个程序对应同名文件夹，保存 program.js 与 steps.xml。直接编辑源程序，不建立程序版本。')],saveLabel='创建工程',save='task',aside='程序名同时作为工程文件夹名称。目录位于容器持久化数据区。',summary=[['根目录','~/wcsdata/agv-script'],['文件格式','program.js + steps.xml']])
edit('task-open','打开程序','task','task',[dict(title='程序工程',headers=['名称','目录','步骤','操作'],widths=[2,2,.5,1],rows=[['产线送料','生产任务',8,A(['打开','task'])],['成品入库','生产任务',6,A(['打开','task'])],['测试程序','根目录',3,A(['打开','task'])]])],saveLabel='打开选中程序',save='task',aside='打开工程后在左侧查看程序树，右侧编辑选中的步骤。')
edit('task-import','导入程序工程','task','task',[dict(title='选择导入内容',actions=[['选择工程文件夹','task-import-ready','primary','folder-open'],['选择工程压缩包','task-import-ready','neutral','upload']],text='支持包含 program.js 与 steps.xml 的工程。'),fields('保存位置',['目标目录','/生产任务','select','task-directory'])],saveLabel='选择示例工程',save='task-import-ready',aside='导入前展示文件清单与程序结构；同名工程不会静默覆盖。')
edit('task-import-ready','导入工程预览','task','task-import',[dict(title='已解析 · 产线送料',headers=['文件','用途','检查结果'],rows=[['program.js','执行脚本',T('已识别')],['steps.xml','步骤说明与树结构',T('已识别')]]),fields('工程名称',['导入为 *','产线送料（导入）'],cols=1),dict(title='步骤预览',text='REPEAT → 导航 AP0 → WAIT → 调用入库子程序')],saveLabel='确认导入',save='task',aside='检测到原程序名称已存在，请使用新名称保留现有工程。',status='文件已解析')
edit('task-directory','选择保存目录','task','task',[dict(title='~/wcsdata/agv-script',headers=['文件夹','说明'],rows=[['生产任务','常用生产流程'],['子程序','可复用流程'],['设备维护','维护与调试程序']]),fields('新建分类目录',['目录名称','生产任务'],cols=1)],saveLabel='使用此目录',aside='这里选择的是容器持久化目录。程序名将自动成为目录下的独立工程文件夹。')
edit('task-source','生成的 JS 脚本','task','task',[dict(title='产线送料 / program.js',code='// 由步骤树生成，与 steps.xml 配套保存\nawait runtime.repeat({ count: 3 }, async () => {\n  const result = await runtime.protocol({\n    appId: 23, protocol: "3051",\n    inputs: { nav_station: "AP0" }\n  });\n  task.arrived = result.completion.arrived;\n  await runtime.wait(2000);\n});',height=310),dict(text='示意代码展示节点与 JS 的对应关系，最终接口以 WCS 实际生成器为准。')],saveLabel='返回编辑',aside='JS 与 XML 一起保存和导出；本页只读查看。')
edit('task-delete','删除所选节点','task','task',[dict(title='删除节点及其子节点',note='将删除「WAIT · 等待输送完成」，删除后需保存工程。',kind='warning')],saveLabel='确认删除节点',aside='仅影响当前工程的步骤树，不删除应用或协议。')

add('parameters-task','参数设置',active='parameters',subtitle='当前程序默认值在运行开始时复制到独立任务。',filterLabel='参数作用域',filter='任务参数 · 产线送料',filterTarget='parameters',add=['新建参数','parameter-new'],headers=['参数名','类型','默认值','作用域','操作'],widths=[2,1,2,1.4,1.2],rows=[['task.station','string','AP0','产线送料',A(['编辑','parameter-edit'])],['task.arrived','boolean','false','产线送料',A(['编辑','parameter-edit'])],['task.count','number','3','产线送料',A(['编辑','parameter-edit'])]],bottom=[['系统参数','parameters'],['返回程序','task']])
for mode in ['new','edit']:
 edit('parameter-'+mode,'新建参数' if mode=='new' else '编辑参数','parameters','parameters-task',[fields('参数定义',['作用域','任务参数 · 产线送料','select','parameters'],['参数名 *','station' if mode=='edit' else 'target_station'],['类型 *','string','select'],['参数值 *','AP0']),dict(note='STRING 直接输入 AP0。表达式中使用 task.station；系统参数使用 system.name。')],aside='任务参数默认值供本程序新运行使用。运行中的任务参数互相独立；系统参数属于共享值。',summary=[['可选类型','number / string / boolean / json'],['引用示例','task.station']])
edit('parameter-delete','删除参数','parameters','parameters',[dict(title='system.test_param',note='删除前请确认没有程序引用此参数。此处仅展示删除确认流程。',kind='warning')],saveLabel='确认删除',aside='真实实施时应提示引用关系，避免误删程序依赖。')

add('alarm-history','报警历史',active='alarm',subtitle='保留设备上报、人工确认和故障解除时间。',tabs=[['活动报警','alarm'],['历史记录','alarm-history','primary']],headers=['级别','设备 / 故障码','报警信息','状态','解除时间','操作'],widths=[.8,1.5,2,1,1.5,1],rows=[[T('错误','danger'),'仙工 AGV 01 / 52200','机器人被阻挡',T('已恢复'),'11-15 15:26:40',A(['详情','alarm-detail'])]])
edit('alarm-detail','报警详情','alarm','alarm',[fields('设备反馈',['设备','仙工 AGV 01','readonly'],['故障码','52200','readonly'],['级别','Error / 错误','readonly'],['状态','待确认','readonly']),dict(title='机器人被阻挡',text='机器人被障碍物阻挡。检查碰撞 DI 是否被误触发，并核对线路、区域的膨胀宽度。'),dict(title='处理建议',text='移除障碍物，检查相关传感器和线路配置。以设备后续实时反馈确认故障是否解除。'),dict(title='事件时间线',text='15:24:18  设备上报 → WCS 建立活动报警\n15:24:32  最新状态仍包含 52200')],saveLabel='确认已知悉',save='alarm-ack',aside='释义来源：当前应用故障码配置。确认表示已知悉，不会让设备真实故障消失。')
edit('alarm-ack','报警已确认','alarm','alarm',[dict(note='52200 已标记为已知悉。设备仍在报错时，作业状态继续显示故障。',kind='success')],saveLabel='查看恢复示例',save='dashboard-clear',aside='收到最新完整反馈且该故障码消失后，看板恢复设备实际作业状态。')
edit('alarm-reset','故障复位','alarm','alarm',[fields('复位对象',['设备应用 *','仙工 AGV 01','select']),dict(note='复位需要设备和适配器支持。请先确认现场故障原因已处理。',kind='warning')],saveLabel='确认复位（原型）',aside='原型只展示操作流程，不发送任何设备指令。')

for id,title,adapter,device,direction in [('app-new','新建应用','仙工 SRC TCP','AGV','下位设备'),('app-edit','编辑仙工 AGV','仙工 SRC TCP','AGV','下位设备'),('app-standard','编辑堆垛机应用','标准适配器','堆垛机','下位设备'),('app-upstream','编辑上位应用','标准适配器','业务系统','上位系统'),('app-sensor','编辑传感器应用','共享传感器采集','振动传感器','下位设备')]:
 groups=[fields('基本信息',['应用编码 *','SEER_AGV_01' if device=='AGV' else 'WMS-MAIN' if direction=='上位系统' else 'PALLET_SIM' if device=='堆垛机' else 'SENSOR_1_80'],['应用名称 *','仙工 AGV 01' if device=='AGV' else title[2:]],['方向 *',direction,'select'],['设备类型 *',device,'select'],['应用适配器 *',adapter,'select'],['启用状态','启用','select']),fields('连接与协议',['连接地址','192.0.2.10（示例）'],['心跳间隔 / ms','5000'])]
 if device=='AGV': groups.append(dict(note='导航、导航状态、定位、速度使用独立协议；状态采集与导航共用车辆地址。',actions=[['查看 4 个独立协议','protocol']]))
 else: groups.append(fields('协议选择',['启用协议','本应用已发布协议','select'],['固定发布版本','当前发布版本','select']))
 groups.append(dict(title='高级连接参数',code='{"endpointRef": "configured_endpoint"}',height=70))
 edit(id,title,'application','application',groups,saveLabel='注册并配置协议' if id=='app-new' else '保存修改',save='protocol' if id=='app-new' else 'application',aside='基础信息、连接设置分组编辑。敏感密钥使用单独操作入口，不在列表明文显示。',summary=[['配置范围','仅当前应用'],['连接地址','使用脱敏示例']])
edit('app-secret','应用凭据','application','application',[fields('WCS AppID / 23',['AppKey','•••• •••• •••• 9021','readonly'],['AppSecret','•••• •••• •••• ••••','readonly']),dict(note='重置后旧密钥立即失效，需要同步更新上位系统。',kind='warning')],saveLabel='重置密钥（原型）',aside='原型不包含生产凭据。实际操作应单独确认，并限制显示和复制时长。')
edit('app-delete','删除应用确认','application','application',[dict(title='示例应用',note='应用存在任务、授权或运行引用时，禁止删除。请先关闭连接并处理引用。',kind='warning')],saveLabel='返回应用列表',aside='删除范围、引用阻挡和设备连接状态在同一界面说明，避免误删。')

for mode in ['new','edit']:
 edit('protocol-'+mode,'新建协议' if mode=='new' else '编辑协议草稿','protocol','protocol',[fields('所属应用与协议',['所属应用 *','仙工 AGV 01','select','app-edit'],['协议类型 *','SEER TCP','select'],['协议编码 *','SEER_NAV_3051'],['协议名称 *','站点导航'],['对接系统','SEER SRC'],['版本说明','v1.1']),fields('状态与备注',['状态','启用','select'],['备注','导航指令独立协议'])],saveLabel='保存草稿并配置点位',save='protocol-draft',aside='任务编排只选择已发布协议。草稿修改后通过点位校验才能发布。')
for id,title,api,rows in [('protocol-points','站点导航',3051,[['nav_station','目标站点','请求','STRING','必填'],['ret_code','下发返回码','响应','INT32','可空'],['err_msg','下发错误信息','响应','STRING','可空']]),('protocol-status','导航状态',1020,[['task_status','导航状态','响应','INT32','可空'],['target_id','目标站点','响应','STRING','可空']]),('protocol-location','定位查询',1004,[['current_station','当前站点','响应','STRING','可空'],['x / y / angle','当前位置','响应','FLOAT64','可空']]),('protocol-speed','速度查询',1005,[['vx / vy / w','实时速度','响应','FLOAT64','可空'],['is_stop','是否停止','响应','BOOL','可空']]),('protocol-draft','站点导航 · 草稿',3051,[['nav_station','目标站点','请求','STRING','必填'],['ret_code','下发返回码','响应','INT32','可空']])]:
 add(id,title+' · 点位与版本',active='protocol',subtitle=f'仙工 AGV 01 / 功能号 {api} · 发布协议只读，复制草稿后修改。',add=['新增点位','protocol-point-edit'] if id.endswith('draft') else ['复制为草稿','protocol-copy'],headers=['逻辑字段','中文名称','方向','类型','约束','操作'],widths=[1.6,1.5,.8,1,.8,1],rows=[r+[A(['编辑' if id.endswith('draft') else '查看','protocol-point-edit'])] for r in rows],bottom=[['返回协议','protocol'],['检查并发布','protocol-publish','primary'] if id.endswith('draft') else ['应用配置','app-edit']],note='导航回执只表示设备已接收。任务节点的到站结果由 WCS 等待流程单独产生。' if api==3051 else '只读查询协议，与导航下发各自独立。')
edit('protocol-point-edit','编辑协议点位','protocol','protocol-draft',[fields('字段定义',['逻辑字段编码 *','nav_station'],['中文名称','目标站点'],['设备模板','agv','select'],['模板版本','1'],['操作','dispatch','select'],['方向','请求','select'],['用途','对外业务','select'],['逻辑类型','STRING','select']),fields('协议映射',['原生类型','STRING','select'],['原生地址','3051 / id'],['必填','是','select'],['允许空值','否','select'],['默认值','AP0'],['排序','10']),dict(title='点位约束',text='最短 1 字符 · 最长 128 字符 · UTF-8',actions=[['编辑范围与完整约束','protocol-constraints']])],aside='逻辑类型与原生类型分开配置。请求参数用于编排输入，响应参数用于输出映射。',saveLabel='保存点位')
edit('protocol-constraints','编辑点位约束','protocol','protocol-point-edit',[fields('数值与长度',['最小值',''],['最大值',''],['字符串最大长度','128'],['数组固定长度',''],['数组元素类型',''],['字符编码','UTF-8'],['单位',''],['传输编码','']),fields('结构',['完整枚举 / JSON',''],['数组维度 / JSON','']),dict(title='完整约束 JSON',code='{"min_length": 1, "max_length": 128, "encoding": "UTF-8"}',height=78)],aside='图形字段与完整 JSON 保持一致。未识别的附加约束应保留。',saveLabel='保存约束')
edit('protocol-copy','复制协议草稿','protocol','protocol',[fields('复制目标',['源协议','站点导航 / 3051','readonly'],['目标应用 *','仙工 AGV 01','select']),dict(note='复制点位与故障码配置，生成独立草稿；现有发布协议继续工作。')],saveLabel='复制并编辑',save='protocol-draft',aside='选择明确的应用归属后再复制，避免协议和设备混在一起。')
edit('protocol-publish','发布协议确认','protocol','protocol-draft',[dict(title='发布前检查',headers=['检查项','结果'],rows=[['字段编码与逻辑类型',T('通过')],['请求与响应约束',T('通过')],['应用归属与模板',T('通过')]]),dict(note='发布后该版本只读。应用启用版本仍需在应用配置中明确选择。')],saveLabel='确认发布',save='protocol',aside='发布协议不会自动启动任何任务或设备动作。')
add('protocol-legacy','历史协议与模板',active='protocol',subtitle='历史组合协议仅供查阅和复制，不直接用于新的任务节点。',headers=['名称','状态','用途','操作'],rows=[['AGV_POINTS_23',T('已拆分','muted'),'保留原任务兼容',A(['查看','protocol-points'])],['历史模板',T('待归属','warning'),'复制到指定应用后发布',A(['复制','protocol-copy'])]],bottom=[['返回独立协议','protocol']])

for mode in ['new','edit']:
 edit('fault-'+mode,'新建故障码' if mode=='new' else '编辑故障码','fault-code','fault-code',[fields('归属与级别',['所属应用','仙工 AGV 01','readonly'],['故障码 *','52200' if mode=='edit' else ''],['级别 *','Error / 错误','select'],['名称 *','机器人被阻挡']),fields('释义与处理',['报警信息','机器人被障碍物阻挡'],['处理建议','移除障碍物，检查碰撞 DI 及线路区域配置。'],cols=1),fields('资料来源',['资料来源 / 适用版本','仙工交付手册 · 2026-11-15 用户提供'],cols=1)],aside='看板、报警中心与故障详情从此处读取名称、级别和处理建议。设备原文不替代已配置释义。',summary=[['所属应用','AppID 23'],['故障解除','按设备最新反馈同步']])
edit('fault-delete','删除故障码配置','fault-code','fault-code',[dict(title='52200 · 机器人被阻挡',note='删除后，该设备码将显示“待配置”。历史报警记录仍保留。',kind='warning')],saveLabel='确认删除配置',aside='删除业务释义不会清除设备自身的故障。')

edit('binding-match','协议匹配详情','binding-grant','binding-grant',[dict(title='主 WMS → 立库堆垛机',headers=['检查项','上位要求','下位提供','结果'],rows=[['模板','stacker v1','stacker v1',T('匹配')],['任务字段','taskId / type','taskId / type',T('匹配')],['返回字段','status / error','status / error',T('匹配')]])],saveLabel='返回授权',aside='只有契约兼容的设备才能勾选授权。显示具体字段差异，避免只提示“失败”。')
add('binding-saved','授权绑定','grant',saved=True)
for mode in ['new','edit']:
 edit('binding-'+mode,'新建绑定' if mode=='new' else '编辑绑定','binding-detail','binding-detail',[fields('授权关系',['上位应用 *','主 WMS','select'],['下位设备 *','立库堆垛机','select'],['权限范围 *','读取 + 下发','select'],['启用','启用','select']),fields('业务备注',['备注','生产物流设备'],cols=1),dict(note='模板与必填字段匹配通过。',kind='success',actions=[['查看匹配详情','binding-match']])],aside='建立授权前校验协议契约，按所选范围限制读取和任务下发。')
edit('binding-delete','删除授权绑定','binding-detail','binding-detail',[dict(title='主 WMS → 立库堆垛机',note='删除后该上位应用无法再通过这条授权操作设备。',kind='warning')],saveLabel='确认删除',aside='设备配置、协议和任务历史不会随绑定删除。')

for id,title,device in [('conn-state','仙工 AGV 实时状态','agv'),('conn-stacker','堆垛机状态设置','stacker'),('conn-sensor','传感器实时状态','sensor')]: add(id,title,'state',device=device)
edit('conn-point','设置设备点位','connection','conn-stacker',[fields('点位信息',['点位','作业模式','readonly'],['当前反馈','正常','readonly']),fields('设置值',['作业模式 *','维护','select'],cols=1),dict(note='只对适配器声明可写且满足条件的点位提供设置入口。',kind='warning')],saveLabel='提交设置（原型）',aside='提交结果与设备回读分开呈现。禁止把成功发送当成设备已执行。')
edit('conn-navigation','手动导航至站点','connection','connection',[fields('车辆信息',['设备','仙工 AGV 01','readonly'],['当前站点','AP12','readonly']),fields('导航目标',['目标站点 *','AP0'],cols=1),dict(note='只填写站点 ID。适配器自动构造导航报文，保留站点大小写。'),dict(title='下发前核对',text='车辆空闲且已停稳。历史失败任务占用在核对通过后自动解除。')],saveLabel='发送导航指令（原型）',save='conn-nav-sent',aside='手动导航入口展示设备接收回执。到站情况查看实时状态；任务编排导航节点会持续等待到位。')
edit('conn-nav-sent','导航下发结果','connection','connection',[dict(note='设备已接收导航指令。返回码 0。',kind='success'),fields('本次请求',['目标站点','AP0','readonly'],['下发状态','已接收，尚未到站','readonly']),dict(title='导航进度',text='任务状态：运行中\n当前位置：AP12 → AP0\n实时速度：0.35 m/s',actions=[['查看实时状态','conn-state']])],saveLabel='返回连接监控',aside='下发成功与到站完成分别显示，避免误认为车辆已经到位。')
for id,title in [('conn-reconnect','重连设备'),('conn-close','断开设备连接')]:
 edit(id,title,'connection','connection',[dict(title='仙工 AGV 01',note='此操作影响 WCS 与设备的通信，请先确认相关任务状态。',kind='warning')],saveLabel='确认操作（原型）',aside='原型只演示确认流程，不会操作现有容器或车辆。')
add('conn-collection','采集配置与历史','collection')
edit('conn-vehicle','接入车辆','connection','connection',[fields('新车辆',['车辆编码 *','AGV_02'],['车辆名称 *','仙工 AGV 02'],['仙工状态端点引用 *','seer_agv_02'],['适配器','仙工 SRC TCP','readonly'])],saveLabel='创建采集档案',save='conn-collection',aside='车辆状态、导航与传感器档案按应用归属统一管理。')
edit('conn-gateway','编辑传感器采集档案','connection','conn-collection',[fields('共享网关',['采集端点引用 *','sensor_gateway'],['红外零基寄存器','0x0000','select'],['量程下限 / °C','0'],['量程上限 / °C','600']),dict(title='传感器应用',text='振动 Unit 80 · 噪声 Unit 1 · 红外 Unit 2\n三个应用分别启停，共用一条采集连接。')],aside='采集期间禁止修改网关配置。设备地址和量程使用现场确认值。')
edit('conn-power','供电记录','connection','conn-collection',[fields('确认供电信息',['上电时间','2026-11-15 08:00'],['记录来源','现场电源操作记录']),dict(note='没有可靠依据时应标记供电未知，不能用网络连接时间推定上电时间。',kind='warning')],saveLabel='保存供电记录',aside='供电时间仅由明确记录维护，帮助解释传感器预热与数据质量。')
add('conn-history','连续采集历史','collection',history=True)

for mode in ['new','edit']:
 edit('webhook-'+mode,'新建 Webhook' if mode=='new' else '编辑 Webhook','webhook','webhook',[fields('回调配置',['订阅名称 *','WMS 作业回执'],['回调 URL *','https://wms.example.com/wcs/hook'],['签名密钥','•••• •••• ••••'],['启用状态','启用','select']),dict(title='订阅事件',checks=[['任务完成 · task.completed',True],['任务失败 · task.failed',True],['报警触发 · alarm.raised',False],['报警解除 · alarm.cleared',False]]),fields('作用域',['应用范围','全部设备','select'],['备注','生产作业回执'])],aside='回调地址与签名配置集中维护。投递结果在独立记录页查看，避免挤占编辑区。')
add('webhook-deliveries','Webhook 投递记录',active='webhook',subtitle='WMS 作业回执 · 展示每次事件的投递结果和重试信息。',headers=['事件','业务编号','状态','次数','下次投递','响应'],widths=[1.6,1.3,1,1,1.3,1.7],rows=[['task.completed','RUN-20261115-01',T('成功'),'1','—','HTTP 200 / accepted'],['task.failed','RUN-20261115-02',T('等待重试','warning'),'2','15:30:00','HTTP 503 / unavailable']],bottom=[['返回订阅','webhook'],['编辑订阅','webhook-edit']])
edit('webhook-delete','删除 Webhook','webhook','webhook',[dict(title='WMS 作业回执',note='停止向此订阅发送后续业务事件。已有投递记录保留用于追溯。',kind='warning')],saveLabel='确认删除',aside='删除只影响当前订阅，不改变设备与任务配置。')

for kind in ['type','item']:
 for mode in ['new','edit']:
  f=[['类型编码 *','device_type','readonly' if mode=='edit' else 'text'],['类型名称 *','设备类型'],['排序','10'],['备注','设备分类']] if kind=='type' else [['字典项编码 *','agv'],['字典项名称 *','AGV'],['字典值 *','agv'],['排序','10'],['备注','移动机器人']]
  edit('dict-'+kind+'-'+mode,('新建' if mode=='new' else '编辑')+('字典类型' if kind=='type' else '字典项'),'dict','dict',[fields('类型定义' if kind=='type' else '设备类型 / 字典项',*f)],aside='统一字段命名、排序与备注输入。已使用的类型编码在编辑时只读。')
edit('dict-delete','删除字典项','dict','dict',[dict(title='设备类型 / 示例字典项',note='请确认业务配置不再使用该字典值。',kind='warning')],saveLabel='确认删除',aside='用于展示删除确认和返回列表流程。')

(ROOT/'screens.json').write_text(json.dumps(S,ensure_ascii=False,indent=2),encoding='utf-8')
print(f'{len(S)} screen/state definitions')
