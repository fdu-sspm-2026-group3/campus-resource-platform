import type { InboxMessage } from '@/shared/api/notifications'

export function ticketMessageTitle(message: InboxMessage): string | null {
  if (message.businessTarget?.kind !== 'ticket') return null
  // 仅识别原厂模板的标题与正文组合；保留管理员自定义文本。
  const outcome = /^您上报的工单 (T\d{11}) 验收结果：(验收通过|退回维修)。说明：[\s\S]+。$/.exec(message.body)
  if (outcome && message.subject === `【报修】工单 ${outcome[1]} 验收结果`)
    return outcome[2] === '验收通过' ? '报修验收通过' : '报修已退回继续维修'
  const receipt = /^工单 (T\d{11}) 已验收通过，感谢您的评价（([1-5]) 星）。$/.exec(message.body)
  if (receipt && message.subject === `【报修】工单 ${receipt[1]} 已验收`)
    return `维修评价已记录（${receipt[2]} 星）`
  return null
}
