export const navigation = [
  { frame:0, to: '/dashboard', label: '实时看板', description: '生产运行概览 · 通信、作业、故障分开显示', group: '运行中心' },
  { frame:1, to: '/task', label: '任务编排', description: '打开工程，选择步骤并编辑。运行位置直接显示在程序树中。', group: '运行中心' },
  { frame:-1, to: '/task-publication', label: '任务发布', description: '管理已保存的任务及对外发布版本。', group: '运行中心' },
  { frame:2, to: '/parameters', label: '参数设置', description: '维护系统共享参数与程序默认参数，运行时按作用域读取。', group: '运行中心' },
  { frame:3, to: '/alarm', label: '报警中心', description: '查看设备活动报警、处理记录及故障复位。', group: '运行中心' },
  { frame:4, to: '/stats', label: '运行统计', description: '按时间查看任务执行、设备利用率和报警分布。', group: '运行中心' },
  { frame:5, to: '/application', label: '应用管理', description: '集中维护上位应用、设备适配器和连接配置。', group: '设备与协议' },
  { frame:6, to: '/protocol', label: '协议管理', description: '按应用维护当前协议和点位，可复制协议后单独修改。', group: '设备与协议' },
  { frame:7, to: '/fault-code', label: '故障码', description: '按应用配置设备故障的名称、级别与处理建议。', group: '设备与协议' },
  { frame:8, to: '/connection', label: '连接监控', description: '统一查看设备连接、实时点位与采集状态。', group: '设备与协议' },
  { frame:9, to: '/binding-grant', label: '授权绑定', description: '为上位应用选择可指挥的设备，并核对协议契约。', group: '系统配置' },
  { frame:10, to: '/binding-detail', label: '绑定明细', description: '维护上位应用到下位设备的访问关系。', group: '系统配置' },
  { frame:11, to: '/webhook', label: 'Webhook', description: '配置事件回调订阅，查看投递与重试记录。', group: '系统配置' },
  { frame:12, to: '/dict', label: '数据字典', description: '维护设备类型、协议类型和系统业务枚举。', group: '系统配置' },
]
export const routeContexts: Record<string,string> = {
  '/dashboard':'dashboard','/task':'task','/task-publication':'task','/parameters':'parameters','/alarm':'alarm',
  '/stats':'stats','/application':'application','/protocol':'protocol','/fault-code':'fault',
  '/connection':'connection','/binding-grant':'grant','/binding-detail':'binding',
  '/webhook':'webhook','/dict':'dict',
}
