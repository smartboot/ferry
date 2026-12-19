import { useEffect, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Plus, Network, MoreHorizontal, Search, Pencil, Trash2, PlayCircle, Layers, CheckCircle, Boxes, TrendingUp } from 'lucide-react'
import { RequestError, errorMessage, isYamlModeError, modelApisApi, adminApi, getManagedScope } from '../../api'
import type { ModelApi } from '../../api'
import { Button } from '../../components/ui/Button'
import { Input } from '../../components/ui/Input'
import { Select } from '../../components/ui/Select'
import { TableSkeleton } from '../../components/ui/Skeleton'
import { useToast } from '../../components/ui/Toast'
import { PageHeader, YamlNotice } from '../../components/list'
import { ProtocolBadge } from '../../components/badges'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../../components/ui/AlertDialog'
import { ModelApiEditor } from './Editor'
import { ApiDetail } from './Detail'

// ---------------------------------------------------------------------------
// 页面外壳：Master-Detail 工作区
// 左：API 列表（可搜索/筛选/选中）；右：选中 API 的详情工作区（由 Detail 组件承担，
//   含 5 个 tab：概览 / 模型路由 / 消费者 / 调试测试 / 日志）。
// 选中态与编辑态都由 URL search param 驱动（可分享/浏览器前进后退）：
//   ?api=<id>           选中
//   ?api=<id>&edit=1    右侧原地编辑该 API（编辑器替代详情工作区）
//   ?edit=new           右侧渲染创建表单
// ---------------------------------------------------------------------------

export function ModelApiPage() {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [searchParams, setSearchParams] = useSearchParams()
  const [deleting, setDeleting] = useState<ModelApi | null>(null)
  const [confirmName, setConfirmName] = useState('')
  const [statusFilter, setStatusFilter] = useState('')
  const [search, setSearch] = useState('')
  // 外部请求切换到调试 tab（左侧列表「测试」操作触发，传给 Detail 切 tab 后清零）
  const [debugTargetId, setDebugTargetId] = useState<number | null>(null)
  // 远程网关上下文：/admin/usage、/admin/logs 不在可转发白名单内 → 相关数据不可用
  const remoteGw = getManagedScope() != null

  const { data, isLoading, error } = useQuery({
    queryKey: ['model-apis'],
    queryFn: () => modelApisApi.list(),
  })
  const yamlMode = isYamlModeError(error)

  const { data: usageData } = useQuery({
    queryKey: ['usage'],
    queryFn: () => adminApi.usage(),
    enabled: !yamlMode,
    refetchInterval: 15000,
  })

  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['model-apis'] })

  // ---- 选中态 + 编辑态：URL ?api=<id> / ?edit=1|new ----
  const rawSelectedId = searchParams.get('api')
  const selectedId = rawSelectedId ? Number(rawSelectedId) : null
  const editParam = searchParams.get('edit')
  const items = (data?.items ?? [])
    .filter(a => !statusFilter || a.status === statusFilter)
    .filter(a => {
      if (!search.trim()) return true
      const q = search.trim().toLowerCase()
      return a.name.toLowerCase().includes(q)
        || (a.basePath || '/').toLowerCase().includes(q)
        || a.models.some(m => m.publicName.toLowerCase().includes(q))
    })
  // 只在过滤后列表里查找（URL 指向的 id 即使不在过滤结果里也仍然高亮选中）
  const allItems = data?.items ?? []
  const selected = selectedId != null ? allItems.find(a => a.id === selectedId) ?? null : null
  // 编辑视图的 source：?edit=new 创建（null）；?edit=1 编辑选中项（选中项无效则忽略）
  const editingSource: ModelApi | null =
    editParam === 'new' ? null
    : editParam != null && selected != null ? selected
    : null
  const isEditing = editParam != null && (editParam === 'new' || editingSource != null)

  const openCreate = () => {
    const next = new URLSearchParams(searchParams)
    next.set('edit', 'new')
    next.delete('api')
    setSearchParams(next, { replace: true })
  }
  const openEdit = (api: ModelApi) => {
    const next = new URLSearchParams(searchParams)
    next.set('api', String(api.id))
    next.set('edit', '1')
    setSearchParams(next, { replace: true })
  }
  const closeEdit = (created?: ModelApi) => {
    const next = new URLSearchParams(searchParams)
    next.delete('edit')
    // 创建成功后选中新建的条目，直接落到详情工作区
    if (created?.id != null) next.set('api', String(created.id))
    setSearchParams(next, { replace: true })
  }

  useEffect(() => {
    // 数据回来后：URL 指向不存在的 id（或 edit=1 但没有有效选中项）时清掉
    if (selectedId != null && data && !allItems.some(a => a.id === selectedId)
      || editParam === '1' && data && selectedId == null) {
      const next = new URLSearchParams(searchParams)
      next.delete('api')
      next.delete('edit')
      setSearchParams(next, { replace: true })
    }
  }, [selectedId, editParam, data])  // eslint-disable-line react-hooks/exhaustive-deps

  // ---- 状态 / 删除 mutation ----
  const statusMutation = useMutation({
    mutationFn: (a: ModelApi) => a.status === 'active' ? modelApisApi.disable(a.id) : modelApisApi.enable(a.id),
    onSuccess: (_r, a) => {
      toast.success(a.status === 'active' ? `模型 API 已停用：${a.name}` : `模型 API 已启用：${a.name}`)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const deleteMutation = useMutation({
    mutationFn: (a: ModelApi) => modelApisApi.remove(a.id),
    onSuccess: (_r, a) => {
      toast.success(`模型 API 已删除：${a.name}`)
      setDeleting(null)
      setConfirmName('')
      if (selectedId === a.id) {
        const next = new URLSearchParams(searchParams)
        next.delete('api')
        setSearchParams(next, { replace: true })
      }
      invalidate()
    },
    onError: e => {
      if (e instanceof RequestError && e.status === 409) return
      toast.error(errorMessage(e))
    },
  })

  const select = (id: number) => {
    const next = new URLSearchParams(searchParams)
    // 编辑表单初值只在挂载时构造——切选中项必须退出编辑态（丢弃语义与旧抽屉点外部关闭一致）
    next.delete('edit')
    next.set('api', String(id))
    setSearchParams(next, { replace: true })
  }

  const confirmDelete = (a: ModelApi) => {
    setDeleting(a)
    setConfirmName('')
  }

  // ---- 统计卡：真实数据，不虚构 ----
  const activeCount = allItems.filter(a => a.status === 'active').length
  const disabledCount = allItems.length - activeCount
  const modelCount = allItems.reduce((s, a) => s + a.models.length, 0)
  const totalRequests = usageData
    ? usageData.routes
        .filter(r => allItems.some(a => a.name === r.api))
        .reduce((s, r) => s + r.requests, 0)
    : null

  // ---- 渲染 ----
  return (
    <div className="space-y-5">
      <PageHeader
        title="模型 API"
        desc="管理模型 API 入口，配置模型路由和访问策略"
        actions={!yamlMode && (
          <Button onClick={openCreate}>
            <Plus className="w-3.5 h-3.5" /> 创建模型 API
          </Button>
        )}
      />

      {yamlMode && <YamlNotice />}

      {!yamlMode && (
        <>
          {/* 统计卡片 */}
          <div className="grid grid-cols-4 gap-4">
            <StatCard
              icon={Layers}
              bg="#F0EEFF"
              color="#4F46E5"
              label="API 总数"
              value={String(allItems.length)}
              sub={`启用中 ${activeCount} · 已停用 ${disabledCount}`}
            />
            <StatCard
              icon={CheckCircle}
              bg="#ECFDF5"
              color="#16A36A"
              label="已启用"
              value={String(activeCount)}
              sub={disabledCount > 0 ? `${disabledCount} 个已停用` : '全部启用'}
            />
            <StatCard
              icon={Boxes}
              bg="#EFF6FF"
              color="#3B82F6"
              label="公开模型"
              value={String(modelCount)}
              sub="跨全部入口累计"
            />
            <StatCard
              icon={TrendingUp}
              bg="#F0EEFF"
              color="#4F46E5"
              label="累计请求量"
              value={totalRequests != null ? (totalRequests >= 1000 ? `${(totalRequests / 1000).toFixed(1)}k` : String(totalRequests)) : '—'}
              sub={remoteGw ? '远程网关上下文不可用' : '进程周期内 · 重启清零'}
            />
          </div>

          {/* Master-Detail：左列表 + 右工作区 */}
          <div className="flex gap-5 min-h-0" style={{ height: 'calc(100vh - 260px)' }}>
            {/* 左侧 API 列表 */}
            <ApiListCard
              items={items}
              allItems={allItems}
              isLoading={isLoading}
              error={error}
              selectedId={selectedId}
              search={search}
              statusFilter={statusFilter}
              onSearch={setSearch}
              onStatusFilter={setStatusFilter}
              onSelect={select}
              onCreate={openCreate}
              onDelete={confirmDelete}
              onEdit={openEdit}
              onTest={(api) => {
                select(api.id)
                setDebugTargetId(api.id)
              }}
            />

            {/* 右侧工作区：编辑态渲染编辑器，否则渲染详情（或空态） */}
            {isEditing ? (
              <div className="flex-1 min-w-0 rounded-xl border border-[#E8EDF5] bg-white shadow-sm flex flex-col min-h-0 overflow-hidden">
                <ModelApiEditor
                  key={editParam === 'new' ? 'new' : editingSource?.id ?? 'null'}
                  source={editingSource}
                  onClose={() => closeEdit()}
                  onCreated={(created) => closeEdit(created)}
                />
              </div>
            ) : (
              <div className="flex-1 min-w-0 overflow-y-auto">
                {selected ? (
                  <ApiDetail
                    api={selected}
                    onEdit={() => openEdit(selected)}
                    onToggleStatus={() => statusMutation.mutate(selected)}
                    onDelete={() => confirmDelete(selected)}
                    debugTargetId={debugTargetId}
                    onDebugConsumed={() => setDebugTargetId(null)}
                  />
                ) : (
                  <div className="rounded-xl border border-dashed border-[#E8EDF5] bg-white/50 h-full flex flex-col items-center justify-center text-center py-16">
                    <Network className="w-10 h-10 text-slate-200 mb-3" />
                    <div className="text-title text-slate-400">选择一个模型 API</div>
                    <div className="text-body text-slate-300 mt-1 mb-4">从左侧列表点击一个入口查看详情，或创建新的</div>
                    <Button size="sm" onClick={openCreate}>
                      <Plus className="w-3 h-3" /> 创建模型 API
                    </Button>
                  </div>
                )}
              </div>
            )}
          </div>
        </>
      )}

      {/* 删除确认对话框 */}
      <AlertDialog open={deleting != null} onOpenChange={(open) => !open && setDeleting(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>确认删除模型 API</AlertDialogTitle>
            <AlertDialogDescription asChild>
              <div>
                删除 <b className="text-slate-700">{deleting?.name}</b> 将<b className="text-red-500">级联删除</b>
                其下的公开模型、路由、Fallback 配置，以及关联的所有 API Key。
                <span className="block mt-1 text-slate-400">输入 API 名称 <b className="font-mono text-slate-600">{deleting?.name}</b> 以确认删除：</span>
              </div>
            </AlertDialogDescription>
            <div className="px-6 pt-2">
              <Input placeholder={deleting?.name} value={confirmName}
                onChange={e => setConfirmName(e.target.value)} autoComplete="off" />
            </div>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel disabled={deleteMutation.isPending}>取消</AlertDialogCancel>
            <AlertDialogAction
              variant="destructive"
              disabled={deleteMutation.isPending || confirmName !== deleting?.name}
              onClick={e => { e.preventDefault(); if (deleting) deleteMutation.mutate(deleting) }}
            >
              {deleteMutation.isPending ? '删除中…' : '删除'}
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </div>
  )
}

// ---------------------------------------------------------------------------
// 统计卡
// ---------------------------------------------------------------------------

function StatCard({ icon: Icon, bg, color, label, value, sub }: {
  icon: React.ComponentType<{ className?: string; style?: React.CSSProperties }>
  bg: string; color: string; label: string; value: string; sub?: string
}) {
  return (
    <div className="rounded-xl border border-[#E8EDF5] bg-white shadow-sm px-4 py-3.5 flex items-start gap-3">
      <div className="w-9 h-9 rounded-lg flex items-center justify-center shrink-0" style={{ background: bg }}>
        <Icon className="w-4 h-4" style={{ color }} />
      </div>
      <div className="min-w-0">
        <div className="text-caption text-slate-400">{label}</div>
        <div className="text-display font-semibold text-slate-800 tabular-nums leading-tight mt-0.5">{value}</div>
        {sub && <div className="text-caption text-slate-400 mt-0.5 truncate">{sub}</div>}
      </div>
    </div>
  )
}

// ---------------------------------------------------------------------------
// 左侧 API 列表卡
// ---------------------------------------------------------------------------

function ApiListCard({ items, allItems, isLoading, error, selectedId,
  search, statusFilter, onSearch, onStatusFilter, onSelect, onCreate, onDelete, onEdit, onTest,
}: {
  items: ModelApi[]
  allItems: ModelApi[]
  isLoading: boolean
  error: unknown
  selectedId: number | null
  search: string
  statusFilter: string
  onSearch: (v: string) => void
  onStatusFilter: (v: string) => void
  onSelect: (id: number) => void
  onCreate: () => void
  onDelete: (a: ModelApi) => void
  onEdit: (a: ModelApi) => void
  onTest: (api: ModelApi) => void
}) {
  const [menuOpenId, setMenuOpenId] = useState<number | null>(null)

  return (
    <div className="w-[340px] shrink-0 rounded-xl border border-[#E8EDF5] bg-white shadow-sm flex flex-col min-h-0">
      {/* 工具栏 */}
      <div className="p-3 space-y-2 border-b border-[#E8EDF5]">
        <div className="relative">
          <Search className="w-3.5 h-3.5 absolute left-3 top-1/2 -translate-y-1/2 text-slate-400" />
          <input
            className="w-full h-8 pl-8 pr-3 rounded-lg border border-[#E8EDF5] bg-white text-body text-slate-700 outline-none placeholder:text-slate-400 focus:border-[#4F46E5]/40"
            placeholder="搜索 API 名称…"
            value={search}
            onChange={e => onSearch(e.target.value)}
          />
        </div>
        <Select
          placeholder="全部状态"
          value={statusFilter}
          onChange={onStatusFilter}
          options={[
            { value: 'active', label: '启用中' },
            { value: 'disabled', label: '已停用' },
          ]}
        />
      </div>

      {/* 列表 */}
      <div className="flex-1 overflow-y-auto">
        {isLoading ? (
          <TableSkeleton rows={5} cols={4} />
        ) : error ? (
          <div className="px-4 py-10 text-center text-body text-red-400">{errorMessage(error)}</div>
        ) : !items.length ? (
          allItems.length ? (
            <div className="px-4 py-10 text-center text-body text-slate-400">当前筛选条件下没有模型 API</div>
          ) : (
            <div className="px-4 py-10 text-center">
              <Network className="w-10 h-10 mx-auto text-slate-200 mb-3" />
              <div className="text-title text-slate-400">暂无模型 API</div>
              <div className="text-body text-slate-300 mt-1 mb-4">创建模型 API 后，业务系统即可按入口地址调用模型</div>
              <Button size="sm" onClick={onCreate}>
                <Plus className="w-3 h-3" /> 创建模型 API
              </Button>
            </div>
          )
        ) : (
          <div className="divide-y divide-slate-50">
            {items.map(a => {
              const isSelected = a.id === selectedId
              return (
                <div
                  key={a.id}
                  className={`px-3.5 py-3 cursor-pointer transition-colors ${
                    isSelected ? 'bg-[#F0EEFF]' : 'hover:bg-slate-50'
                  }`}
                  onClick={() => onSelect(a.id)}
                >
                  <div className="flex items-start justify-between gap-2">
                    <div className="min-w-0 flex-1">
                      <div className="flex items-center gap-2">
                        <span className="text-body font-semibold text-slate-800 truncate">{a.name}</span>
                        <span className={`shrink-0 w-1.5 h-1.5 rounded-full ${a.status === 'active' ? 'bg-[#16A36A]' : 'bg-slate-300'}`} />
                      </div>
                      <div className="flex items-center gap-1.5 mt-1">
                        <ProtocolBadge protocol={a.protocol} />
                        <span className="font-mono text-caption text-slate-400 truncate">{a.basePath || '/'}</span>
                      </div>
                      <div className="text-caption text-slate-400 mt-1">{a.models.length} 个公开模型</div>
                    </div>
                    <div className="flex items-center gap-1 shrink-0">
                      <MoreButton
                        open={menuOpenId === a.id}
                        onToggle={() => setMenuOpenId(menuOpenId === a.id ? null : a.id)}
                        onEdit={() => { onEdit(a); setMenuOpenId(null) }}
                        onDelete={() => { onDelete(a); setMenuOpenId(null) }}
                        onTest={() => { onTest(a); setMenuOpenId(null) }}
                      />
                    </div>
                  </div>
                </div>
              )
            })}
          </div>
        )}
      </div>
    </div>
  )
}

// ---------------------------------------------------------------------------
// 列表项更多操作按钮（点击外部关闭）
// ---------------------------------------------------------------------------

function MoreButton({ open, onToggle, onEdit, onDelete, onTest }: {
  open: boolean
  onToggle: () => void
  onEdit: () => void
  onDelete: () => void
  onTest: () => void
}) {
  // 点击外部关闭
  useEffect(() => {
    if (!open) return
    const handler = (e: MouseEvent) => {
      if (!(e.target as Element).closest('[data-more-menu]')) onToggle()
    }
    document.addEventListener('mousedown', handler)
    return () => document.removeEventListener('mousedown', handler)
  }, [open, onToggle])

  return (
    <div className="relative" data-more-menu>
      <button
        className="w-6 h-6 flex items-center justify-center rounded text-slate-400 hover:text-slate-600 hover:bg-slate-100"
        onClick={e => { e.stopPropagation(); onToggle() }}
        title="更多操作"
      >
        <MoreHorizontal className="w-4 h-4" />
      </button>
      {open && (
        <div className="absolute right-0 top-7 z-20 w-36 rounded-lg border border-[#E8EDF5] bg-white shadow-lg py-1">
          <button className="w-full px-3 py-1.5 text-left text-body text-slate-700 hover:bg-slate-50 flex items-center gap-2"
            onClick={e => { e.stopPropagation(); onEdit() }}>
            <Pencil className="w-3.5 h-3.5" /> 编辑
          </button>
          <button className="w-full px-3 py-1.5 text-left text-body text-slate-700 hover:bg-slate-50 flex items-center gap-2"
            onClick={e => { e.stopPropagation(); onTest() }}>
            <PlayCircle className="w-3.5 h-3.5" /> 测试
          </button>
          <div className="border-t border-slate-100 my-1" />
          <button className="w-full px-3 py-1.5 text-left text-body text-red-600 hover:bg-red-50 flex items-center gap-2"
            onClick={e => { e.stopPropagation(); onDelete() }}>
            <Trash2 className="w-3.5 h-3.5" /> 删除
          </button>
        </div>
      )}
    </div>
  )
}
