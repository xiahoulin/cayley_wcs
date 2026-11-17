import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
import './styles/theme.css'
import { modalDirective } from './directives/modal'

createApp(App).directive('modal',modalDirective).use(router).mount('#app')
