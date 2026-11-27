import { ref } from 'vue'
// 同页已读操作只触发重新读取服务端总量，不用当前分页推算全站未读数。
export const notificationRevision = ref(0)
export function notificationsChanged() { notificationRevision.value++ }
