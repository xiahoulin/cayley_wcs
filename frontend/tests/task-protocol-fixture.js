import {createApp,h} from 'vue'
import {createRouter,createMemoryHistory,RouterView} from 'vue-router'
import TaskView from '../src/views/TaskView.vue'
import ProtocolView from '../src/views/ProtocolView.vue'
import ApplicationView from '../src/views/ApplicationView.vue'

const router=createRouter({history:createMemoryHistory(),routes:[
  {path:'/task',component:TaskView},{path:'/protocol',component:ProtocolView},{path:'/application',component:ApplicationView},
]})
await router.push({path:'/task',query:{programId:'fixture'}})
const app=createApp({render:()=>h(RouterView)})
app.directive('modal',{})
app.use(router).mount('#app')
window.fixtureRoute=path=>router.push(path)
window.showDirectoryPicker=()=>navigator.storage.getDirectory()
