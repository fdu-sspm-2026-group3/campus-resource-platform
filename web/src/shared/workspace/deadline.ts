export function deadlineLabel(value: string, now: number): string {
  const deadline = Date.parse(value)
  if (!Number.isFinite(deadline)) return '截止时间以详情为准'
  const absolute = new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit',
  }).format(new Date(deadline))
  if (deadline <= now) return `${absolute} · 已到截止时间，以详情状态为准`
  const minutes = Math.ceil((deadline - now) / 60000)
  return `${absolute} · 剩余${minutes}分钟`
}
