import type { InboxMessage } from '@/shared/api/notifications'
import { campusTime } from '@/student/room-booking/types'

export function approvalMessage(message: InboxMessage) {
  const target = message.businessTarget
  if (target?.kind !== 'room-booking' || message.subject !== `【教室预约】申请 ${target.id} 状态更新`) return null
  // 仅改写已知旧模板；自定义模板和未知状态仍保留原文。
  const event = /^申请 ([1-9]\d*)，教室 ([1-9]\d*)。事件：([A-Z_]+)，状态：([A-Z0-9_]+)，当前级别：([0-8])。预约时间：(\S+) 至 (\S+)。请在教室预约页面查看详情。$/.exec(message.body)
  if (!event || Number(event[1]) !== target.id || !Number.isSafeInteger(Number(event[2]))
      || !Number.isFinite(Date.parse(event[6])) || !(Date.parse(event[6]) < Date.parse(event[7]))) return null
  const [, , room, action, status, , from, to] = event
  const next = /^PENDING_L([1-8])$/.exec(status)
  const title = action === 'APPROVED' && next && Number(next[1]) > 1
    ? `第 ${Number(next[1]) - 1} 级已通过，等待第 ${next[1]} 级审批`
    : action === 'APPROVED' && status === 'APPROVAL_PENDING_SYNC' ? '终审通过，正在确认教室'
    : action === 'SYNC_CONFIRMED' && status === 'APPROVED' ? '教室已为你预留'
    : action === 'SYNC_FAILED' && status === 'REJECTED' ? '所选时段冲突，教室未预留'
    : action === 'SUBMITTED' && next ? `申请已提交，等待第 ${next[1]} 级审批`
    : action === 'REJECTED' && status === 'REJECTED' ? '教室申请未通过'
    : action === 'EXPIRED' && status === 'EXPIRED' ? '审批超时，教室未预留'
    : action === 'CANCEL_REQUESTED' ? '撤销已提交，等待审批'
    : action === 'CANCEL_REJECTED' ? '撤销未通过，保留原申请'
    : status === 'CANCELLED' ? '教室申请已撤销'
    : null
  if (!title) return null
  return { title, roomId: Number(room), time: `${campusTime(from)} 至 ${campusTime(to)}（北京时间）` }
}
