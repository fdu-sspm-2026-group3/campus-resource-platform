export type FieldIssue = { id: string; label: string; message: string }
export function passwordProgress(value: string): string {
  const length = [...value].length, bytes = new TextEncoder().encode(value).length
  if (bytes > 72) return `当前${bytes}字节，超过72字节上限，请缩短密码。输入已保留。`
  if (!length) return '至少12个字符，可以使用容易记住的长短语。'
  if (length < 12) return `已输入${length}个字符，还差${12 - length}个。`
  return '已满足长度要求。长度合规不代表密码强度。'
}
export function passwordError(value: string): string {
  const length = [...value].length
  if (!value.trim() || length < 12) return `密码至少12个字符，当前${length}个，请再输入${Math.max(0, 12 - length)}个。`
  if (new TextEncoder().encode(value).length > 72) return '密码UTF-8长度不超过72字节，请缩短后重试。'
  return ''
}
