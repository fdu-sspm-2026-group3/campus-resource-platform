import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
import './shared/styles/base.css'

// 学生端（/student/*）与管理端（/admin/*）同属一个应用，按路由分区（ADR-0006）
createApp(App).use(router).mount('#app')
