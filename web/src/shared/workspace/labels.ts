export const actionLabel = (action: string) => ({
  SUBMITTED: '提交申请', APPROVED: '审批通过', REJECTED: '驳回申请', CANCELLED: '撤销',
  TRANSFERRED: '转交审批', TAKEN_OVER: '管理员接管', EXPIRED: '超时结束',
  REPORT: '上报故障', DISPATCH: '派单', REASSIGN: '改派', START: '开始维修',
  COMPLETE: '提交完工', ACCEPT: '验收通过', REJECT: '退回维修', CANCEL: '取消工单', RATING: '提交评价',
} as Record<string, string>)[action] ?? action
export const nodeLabel = (status: string) => ({
  PENDING: '等待处理', APPROVED: '已通过', REJECTED: '已驳回', SKIPPED: '未进入',
  CANCELLED: '已取消', EXPIRED: '已超时',
} as Record<string, string>)[status] ?? status
