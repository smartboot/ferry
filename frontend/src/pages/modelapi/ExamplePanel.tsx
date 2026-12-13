import { useEffect, useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { KeyRound } from 'lucide-react'
import { apiKeysApi, errorMessage } from '../../api'
import type { ModelApi, CreateApiKeyResponse } from '../../api'
import { Button } from '../../components/ui/Button'
import { Select } from '../../components/ui/Select'
import { useToast } from '../../components/ui/Toast'
import { CopyButton } from '../../components/CopyButton'
import { PROTOCOL_ENDPOINTS } from './Editor'

// ---------------------------------------------------------------------------
// 调试测试面板（详情工作区「调试测试」tab 内嵌）：BaseURL + 端点选择 + 消费者密钥 + curl 示例。
// 消费者选择后按需回显完整密钥（服务端解密副本；历史密钥无副本 → null），
// 只用于生成 curl，不在界面单独展示密钥。
// ---------------------------------------------------------------------------

export function ExamplePanel({ modelApi }: { modelApi: ModelApi }) {
  const queryClient = useQueryClient()
  const toast = useToast()
  // 前端由 Ferry 自身托管，管理台地址即数据面地址
  const base = window.location.origin + (modelApi.basePath || '')
  const model = modelApi.models[0]?.publicName ?? '<公开模型名>'

  // 端点选择（与 RouterTable 注册一致），切换后 curl 跟随
  const endpoints = PROTOCOL_ENDPOINTS[modelApi.protocol] ?? []
  const [endpoint, setEndpoint] = useState(endpoints[0] ?? '')
  const full = `${base}${endpoint}`

  // 消费者选择：已授权本 API 的 active 消费者列表（取前 100 个；
  // 非 active 的密钥鉴权必 401，不进候选）
  const { data: consumersData } = useQuery({
    queryKey: ['api-keys', 'authorized', modelApi.id],
    queryFn: () => apiKeysApi.list({ apiId: modelApi.id, status: 'active', page: 1, pageSize: 100 }),
  })
  const consumers = consumersData?.items ?? []
  const [selectedConsumerId, setSelectedConsumerId] = useState<number | null>(null)
  const selectedConsumer = consumers.find(c => c.id === selectedConsumerId)

  // 默认选中第一个消费者：弹窗一打开 curl 就是可运行形态，
  // 不给「拷贝示例 → 占位符 → 运行 401」留默认出场机会
  useEffect(() => {
    if (selectedConsumerId == null && consumers.length > 0) {
      setSelectedConsumerId(consumers[0].id)
    }
  }, [consumers, selectedConsumerId])

  // 选中消费者后按需回显完整密钥（服务端解密副本；历史密钥无副本 → null）。
  // 只用于生成 curl，不在界面单独展示密钥
  const { data: revealed } = useQuery({
    queryKey: ['api-keys', 'reveal', selectedConsumerId],
    queryFn: () => apiKeysApi.revealKey(selectedConsumerId!),
    enabled: selectedConsumerId != null,
  })

  // 即用测试密钥：创建即授权本 API，完整密钥直接填入 curl
  const [createdKey, setCreatedKey] = useState<CreateApiKeyResponse | null>(null)
  const createKeyMutation = useMutation({
    mutationFn: () => apiKeysApi.create({
      name: `示例验证-${modelApi.name}`,
      apiIds: [modelApi.id],
      expiresAt: null,
    }),
    onSuccess: response => {
      setCreatedKey(response)
      queryClient.invalidateQueries({ queryKey: ['api-keys'] })
    },
    onError: e => toast.error(errorMessage(e)),
  })

  // 端点形态决定请求体：/models 列表是 GET 无请求体；embeddings 是 input；
  // messages 是 anthropic 形态；其余为 openai chat 形态
  const body = endpoint.endsWith('/models')
    ? null
    : endpoint.endsWith('/embeddings')
      ? `{"model": "${model}", "input": "你好"}`
      : endpoint === '/v1/messages'
        ? `{"model": "${model}", "max_tokens": 32, "messages": [{"role": "user", "content": "你好"}]}`
        : `{"model": "${model}", "messages": [{"role": "user", "content": "你好"}], "max_tokens": 32}`

  // Bearer 凭证优先级：已选消费者（回显的真实密钥）> 新建测试密钥 > 占位符。
  // 前缀永远不进命令——它只是管理页的辨识标识，不能鉴权，放进去只会诱导复制后 401
  const bearerCredential = selectedConsumer
    ? (revealed?.key ?? '<完整密钥>')
    : createdKey
      ? createdKey.key
      : '<完整密钥>'

  // 鉴权头与请求体独立：/models 虽是 GET 无请求体，开了鉴权一样要带 Authorization
  const parts = [`curl ${full}`]
  if (modelApi.authEnabled) parts.push(`-H "Authorization: Bearer ${bearerCredential}"`)
  if (body) {
    parts.push(`-H "Content-Type: application/json"`)
    parts.push(`-d '${body}'`)
  }
  const curl = parts.map((p, i) => i === parts.length - 1 ? p : `${p} \\`).join('\n')

  return (
    <div className="space-y-4">
      {/* Base URL */}
      <div>
        <div className="text-body font-medium text-slate-700 mb-1.5">Base URL</div>
        <code className="w-full block bg-slate-50 border border-slate-200 rounded-lg px-3 py-2 font-mono text-body text-slate-700 truncate">
          {base}
        </code>
      </div>

      {/* 端点选择：curl 示例跟随切换 */}
      <div>
        <div className="text-body font-medium text-slate-700 mb-1.5">调用端点</div>
        <Select
          value={endpoint}
          onChange={setEndpoint}
          options={endpoints.map(ep => ({ value: ep, label: ep }))}
        />
      </div>

      {/* 消费者密钥（仅鉴权开启时显示）：选中后真实密钥填入 curl */}
      {modelApi.authEnabled && (
        <div>
          <div className="text-body font-medium text-slate-700 mb-1.5">
            选择消费者
            <span className="ml-2 text-body text-slate-400 font-normal">
              选中后真实密钥填入 curl
            </span>
          </div>
          <Select
            value={selectedConsumerId ? String(selectedConsumerId) : ''}
            onChange={v => setSelectedConsumerId(v ? Number(v) : null)}
            placeholder={consumers.length ? '选择消费者' : '暂无已授权消费者'}
            options={consumers.map(c => ({
              value: String(c.id),
              label: `${c.name}（${c.keyPrefix}…）`,
            }))}
          />

          <div className="mt-2 flex items-center gap-1.5">
            <div className="flex-1 min-w-0 text-caption text-slate-400">
              {createdKey ? `已创建 ${createdKey.name}，未选消费者时命令用这把密钥` : '没有合用密钥时可创建一把新的'}
            </div>
            <Button size="sm" variant="ghost" loading={createKeyMutation.isPending}
              onClick={() => createKeyMutation.mutate()}>
              <KeyRound className="w-3 h-3" /> 创建测试密钥
            </Button>
          </div>
        </div>
      )}

      {/* curl 示例（随端点联动）——复制按钮放在标题旁，不压在代码块上 */}
      <div>
        <div className="flex items-center justify-between mb-1.5">
          <div className="text-body font-medium text-slate-700">curl 示例</div>
          <CopyButton text={curl} label="复制命令" title="复制完整 curl 命令" />
        </div>
        <pre className="bg-slate-900 text-slate-100 font-mono text-body rounded-lg p-4 overflow-x-auto whitespace-pre leading-relaxed">
          {curl}
        </pre>
      </div>

      <div className="text-body text-slate-400 bg-slate-50 rounded-lg px-3 py-2 leading-relaxed">
        {modelApi.authEnabled
          ? selectedConsumer
            ? revealed?.key
              ? <>curl 已填入 <b>{selectedConsumer.name}</b> 的真实密钥，复制后可直接运行。</>
              : <>命令中的 <code className="font-mono">&lt;完整密钥&gt;</code> 需替换为你保存的完整密钥。</>
            : createdKey
              ? <>curl 已填入测试密钥的完整值，复制后可直接运行。</>
              : <>该入口已开启鉴权：选择消费者（或创建测试密钥）后真实密钥填入 <b>Bearer</b> 头。</>
          : <>该入口当前<b>免鉴权</b>：无需 Authorization 头即可调用。</>}
        {endpoint.endsWith('/models') && <> 列表端点为 GET，无需请求体。</>}
        {modelApi.status !== 'active' && <> 该入口已停用，调用会被拒绝。</>}
      </div>
    </div>
  )
}
