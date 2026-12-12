import { useId } from 'react'
import { Input } from './ui/Input'

/**
 * 上游模型输入：自由文本 + 目录联想（datalist）。
 * 留空 = 透传（沿用请求模型名）；输入的名字保存时后端在该供应商名下
 * select-or-create 目录条目——目录是路由的附属物，不需要预先维护。
 */
export function UpstreamModelInput({ value, onChange, suggestions, disabled }: {
  value: string
  onChange: (v: string) => void
  suggestions: string[]
  disabled?: boolean
}) {
  const listId = useId()
  return (
    <div className="w-full">
      <Input
        placeholder="留空 = 透传；输入即改写（如 glm-5.2）"
        value={value}
        disabled={disabled}
        onChange={e => onChange(e.target.value)}
        list={listId}
      />
      <datalist id={listId}>
        {suggestions.map(name => (
          <option key={name} value={name} />
        ))}
      </datalist>
    </div>
  )
}
