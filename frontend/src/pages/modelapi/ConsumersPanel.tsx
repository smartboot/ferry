import { useEffect, useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Plus, KeyRound, Search, Loader2 } from 'lucide-react'
import { errorMessage, apiKeysApi } from '../../api'
import type { ModelApi, ApiKey } from '../../api'
import { Button } from '../../components/ui/Button'
import { Table, THead, TBody, TR, TH, TD } from '../../components/ui/Table'
import { TableSkeleton } from '../../components/ui/Skeleton'
import { Pagination } from '../../components/ui/Pagination'
import { useToast } from '../../components/ui/Toast'
import { EmptyState, ErrorState } from '../../components/list'
import { StatusBadge, ExpiryBadge } from '../../components/badges'
import { formatDateTime } from '../../lib/format'

// ---------------------------------------------------------------------------
// 消费者管理面板（详情工作区「消费者」tab 内嵌）：
// 查看 / 添加 / 移除对该模型 API 具备授权的消费者。
// 添加与移除统一走 replaceGrants 整体替换（后端会同步 api_id 主授权列）——
// 鉴权判定是 api_id 主授权 ∪ grants 两路 UNION，仅删授权表行不会让移除生效。
// 列表与候选均服务端分页（2 万级数据量下不能全量拉取）。
// ---------------------------------------------------------------------------

const PAGE_SIZE = 50
const CANDIDATE_PAGE_SIZE = 10

export function ConsumersPanel({ modelApi, modelApis }: {
  modelApi: ModelApi
  modelApis: ModelApi[]
}) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [actionError, setActionError] = useState<string | undefined>()
  const [page, setPage] = useState(1)
  // 添加候选按名称搜索（2 万级数据量下下拉列表不可用）
  const [candidateSearch, setCandidateSearch] = useState('')

  const { data, isLoading, error } = useQuery({
    queryKey: ['api-keys', 'by-api', modelApi.id, page],
    queryFn: () => apiKeysApi.list({ apiId: modelApi.id, page, pageSize: PAGE_SIZE }),
  })

  // 搜索防抖后查候选（服务端反向过滤排除已授权的）
  const [debouncedCandidateSearch, setDebouncedCandidateSearch] = useState('')
  useEffect(() => {
    const t = setTimeout(() => setDebouncedCandidateSearch(candidateSearch.trim()), 300)
    return () => clearTimeout(t)
  }, [candidateSearch])

  const { data: candidatesData, isFetching: candidatesFetching } = useQuery({
    queryKey: ['api-keys', 'candidates', modelApi.id, debouncedCandidateSearch],
    queryFn: () => apiKeysApi.list({
      excludeApiId: modelApi.id,
      name: debouncedCandidateSearch || undefined,
      page: 1,
      pageSize: CANDIDATE_PAGE_SIZE,
    }),
  })

  const items = data?.items ?? []
  const total = data?.total ?? 0
  const pageCount = Math.max(1, Math.ceil(total / PAGE_SIZE))
  const candidates = candidatesData?.items ?? []

  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['api-keys'] })

  /** 把某把 key 的当前授权集合（grantedApis 名称 → id）整体替换为 apiIds */
  const replaceMutation = useMutation({
    mutationFn: ({ key, apiIds }: { key: ApiKey; apiIds: number[] }) =>
      apiKeysApi.replaceGrants(key.id, apiIds),
    onSuccess: () => {
      invalidate()
      toast.success('授权已更新（即时生效）')
      setActionError(undefined)
    },
    onError: e => setActionError(errorMessage(e)),
  })

  /** 该 key 当前授权集合的 id 形式（名称映射回 id，名称找不到的授权忽略） */
  const currentApiIds = (k: ApiKey) =>
    (k.grantedApis ?? [])
      .map(name => modelApis.find(a => a.name === name)?.id)
      .filter((id): id is number => id != null)

  const add = (k: ApiKey) => {
    const apiIds = currentApiIds(k)
    if (!apiIds.includes(modelApi.id)) apiIds.push(modelApi.id)
    replaceMutation.mutate({ key: k, apiIds })
    setCandidateSearch('')
  }

  const remove = (k: ApiKey) => {
    const remaining = currentApiIds(k).filter(id => id !== modelApi.id)
    replaceMutation.mutate({ key: k, apiIds: remaining })
  }

  return (
    <div className="space-y-4">
      <p className="text-body text-slate-400 leading-relaxed">
        以下消费者的密钥可调用该入口（授权口径与鉴权一致：主授权 ∪ 多选授权，实时生效）。
        {modelApi.authEnabled
          ? <>该入口已开启鉴权，<b>未在列表中的密钥将被拒绝</b>。</>
          : <>该入口当前<b>免鉴权</b>——列表仅展示授权关系，实际不做校验。</>}
      </p>

      {actionError && (
        <div className="text-body text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
          {actionError}
        </div>
      )}

      {/* 添加消费者：按名称搜索候选（大数量级下下拉列表不可用） */}
      <div className="rounded-lg border border-[#E8EDF5]">
        <div className="flex items-center gap-2 px-3 py-2 border-b border-[#E8EDF5]">
          <Search className="w-3.5 h-3.5 text-slate-400 shrink-0" />
          <input
            className="flex-1 text-body text-slate-700 outline-none placeholder:text-slate-400"
            placeholder="搜索消费者名称以添加…"
            value={candidateSearch}
            onChange={e => setCandidateSearch(e.target.value)}
          />
          {candidatesFetching && <Loader2 className="w-3.5 h-3.5 text-slate-300 animate-spin" />}
        </div>
        {candidates.length > 0 && (
          <div className="max-h-[132px] overflow-y-auto divide-y divide-slate-50">
            {candidates.map(k => (
              <div key={k.id} className="flex items-center gap-2 px-3 py-1.5 hover:bg-slate-50">
                <span className="text-body font-medium text-slate-700 truncate">{k.name}</span>
                <span className="font-mono text-caption text-slate-400 shrink-0">{k.keyPrefix}…</span>
                <span className="ml-auto shrink-0">
                  <Button size="sm" variant="ghost" disabled={replaceMutation.isPending}
                    onClick={() => add(k)}>
                    <Plus className="w-3 h-3" /> 添加
                  </Button>
                </span>
              </div>
            ))}
          </div>
        )}
        {candidatesData && candidates.length === 0 && (
          <div className="px-3 py-2 text-body text-slate-400">
            {debouncedCandidateSearch ? '没有匹配且未授权的消费者' : '所有消费者均已授权本入口'}
          </div>
        )}
      </div>

      {isLoading ? (
        <TableSkeleton rows={4} cols={6} />
      ) : error ? (
        <ErrorState message={errorMessage(error)} />
      ) : !items.length ? (
        <EmptyState
          icon={KeyRound}
          title="暂无授权消费者"
          hint="从上方选择已有消费者添加，或在「消费者」页创建新密钥并授权本 API"
        />
      ) : (
        <div>
          <Table>
            <THead>
              <TR className="hover:bg-transparent">
                <TH>名称</TH>
                <TH>密钥前缀</TH>
                <TH>状态</TH>
                <TH>有效期</TH>
                <TH>最近使用</TH>
                <TH className="text-right">操作</TH>
              </TR>
            </THead>
            <TBody>
              {items.map(k => (
                <TR key={k.id}>
                  <TD className="font-medium text-slate-800">{k.name}</TD>
                  <TD className="font-mono text-caption text-slate-500">{k.keyPrefix}…</TD>
                  <TD><StatusBadge status={k.status} /></TD>
                  <TD><ExpiryBadge expiresAt={k.expiresAt} /></TD>
                  <TD className="text-slate-400 text-body tabular-nums">
                    {k.lastUsedAt ? formatDateTime(k.lastUsedAt) : '从未使用'}
                  </TD>
                  <TD>
                    <div className="flex justify-end">
                      <Button size="sm" variant="ghost" className="text-red-500 hover:bg-red-50"
                        disabled={replaceMutation.isPending}
                        onClick={() => remove(k)}>
                        移除
                      </Button>
                    </div>
                  </TD>
                </TR>
              ))}
            </TBody>
          </Table>
          {total > PAGE_SIZE && (
            <div className="mt-2">
              <Pagination page={page} pageCount={pageCount} total={total} onChange={setPage} />
            </div>
          )}
        </div>
      )}
    </div>
  )
}
