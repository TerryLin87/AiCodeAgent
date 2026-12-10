#!/usr/bin/env node
/**
 * 合同审查质量基线评测。
 *
 * 流程：上传评测合同 -> 调用审查 SSE -> 拉取结构化风险/要素 -> 与标注比对 -> 输出报告。
 * 依赖：主服务（默认 8001）与 agentmcp（8082）均已启动；会真实调用模型并产生 token 消耗。
 *
 * 用法：
 *   node eval/run-review-eval.mjs --help
 *   node eval/run-review-eval.mjs --case EVAL-01
 *   node eval/run-review-eval.mjs --elements --profile 1
 *   node eval/run-review-eval.mjs --min-recall 80 --max-fp-rate 25
 */

import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const scriptDir = path.dirname(fileURLToPath(import.meta.url))
const argv = process.argv.slice(2)

const has = (name) => argv.includes(name)
const valueOf = (name, fallback = null) => {
  const i = argv.indexOf(name)
  if (i < 0) return fallback
  const next = argv[i + 1]
  return next && !next.startsWith('--') ? next : fallback
}
const numberOrNull = (raw) => {
  if (raw === null || raw === undefined || raw === '') return null
  const n = Number(raw)
  return Number.isFinite(n) ? n : null
}

if (has('--help') || has('-h')) {
  printUsage()
  process.exit(0)
}

const baseUrl = String(valueOf('--base-url', process.env.BASE_URL || 'http://localhost:8001'))
  .replace(/\/+$/, '')
const profileId = valueOf('--profile', process.env.PROFILE_ID || null)
const onlyCase = valueOf('--case', null)
const caseIds = onlyCase
  ? onlyCase.split(',').map((s) => s.trim()).filter(Boolean)
  : null
const withElements = has('--elements')
const timeoutMs = Number(valueOf('--timeout', '600000'))
const minRecall = numberOrNull(valueOf('--min-recall', null))
const maxFpRate = numberOrNull(valueOf('--max-fp-rate', null))
const manifestPath = valueOf('--manifest')
  ? path.resolve(process.cwd(), valueOf('--manifest'))
  : path.join(scriptDir, 'manifest.json')

main().catch((e) => {
  console.error(`\n评测失败: ${e.message}`)
  process.exit(1)
})

async function main() {
  const manifest = JSON.parse(await fs.readFile(manifestPath, 'utf8'))
  let cases = Array.isArray(manifest.cases) ? manifest.cases : []
  if (caseIds) {
    cases = cases.filter((c) => caseIds.includes(c.id))
    if (!cases.length) throw new Error(`manifest 中不存在用例: ${caseIds.join(', ')}`)
  }
  if (!cases.length) throw new Error('manifest 没有可运行的用例')

  const runAt = new Date()
  console.log(`合同审查质量基线: ${manifest.name || manifestPath}`)
  console.log(`服务地址: ${baseUrl}${profileId ? `，审查方案: ${profileId}` : ''}${withElements ? '，含要素抽取' : ''}`)
  console.log(`用例数: ${cases.length}\n`)

  const results = []
  for (const c of cases) {
    try {
      results.push(await runCase(c, manifest))
    } catch (e) {
      console.error(`\n[${c.id}] 失败: ${e.message}`)
      results.push({ id: c.id, error: e.message })
    }
  }

  const report = buildReport(manifest, runAt, results)
  const reportsDir = path.join(scriptDir, 'reports')
  await fs.mkdir(reportsDir, { recursive: true })
  const stamp = timestamp(runAt)
  const jsonPath = path.join(reportsDir, `review-eval-${stamp}.json`)
  const mdPath = path.join(reportsDir, `review-eval-${stamp}.md`)
  await fs.writeFile(jsonPath, JSON.stringify(report, null, 2), 'utf8')
  await fs.writeFile(mdPath, renderMarkdown(report), 'utf8')

  printSummary(report)
  console.log(`\n报告已写入:\n  ${jsonPath}\n  ${mdPath}`)
  if (report.contractIds.length) {
    console.log(`\n本次评测写入台账的合同 ID: ${report.contractIds.join(', ')}`)
    console.log('清理评测数据: mysql <你的连接参数> < eval/cleanup-eval-data.sql')
  }

  let failed = false
  if (report.errors.length) failed = true
  if (minRecall !== null && report.aggregate.recallPercent !== null
      && report.aggregate.recallPercent < minRecall) {
    console.error(`\n未达召回门槛: ${report.aggregate.recallPercent}% < ${minRecall}%`)
    failed = true
  }
  if (maxFpRate !== null && report.aggregate.falsePositiveRatePercent > maxFpRate) {
    console.error(`\n超过误报率上限: ${report.aggregate.falsePositiveRatePercent}% > ${maxFpRate}%`)
    failed = true
  }
  if (failed) process.exitCode = 1
}

async function runCase(c, manifest) {
  const started = Date.now()
  const filePath = path.isAbsolute(c.file) ? c.file : path.join(scriptDir, c.file)
  const upload = await uploadContract(filePath)
  process.stderr.write(`[${c.id}] 已上传 ${upload.filePath}\n[${c.id}] 审查中 `)

  const result = await reviewContract(upload.filePath)
  const durationMs = Date.now() - started
  if (!result.contractId) throw new Error('审查结果缺少 contractId')

  const risks = await fetchRisks(result.contractId)
  const evaluatedSources = new Set(manifest.evaluateSources || [])
  for (const exp of c.expectedRisks || []) {
    if (exp.source) evaluatedSources.add(exp.source)
  }
  const evaluated = evaluatedSources.size
    ? risks.filter((r) => evaluatedSources.has(r.source))
    : risks
  const matching = matchRisks(evaluated, c.expectedRisks || [])

  let elements = null
  if (withElements && c.expectedElements) {
    process.stderr.write(`[${c.id}] 要素抽取中 `)
    try {
      elements = await extractElements(result.contractId)
      process.stderr.write('ok\n')
    } catch (e) {
      elements = []
      process.stderr.write(`失败(${e.message})\n`)
    }
  }
  const elementEval = elements === null ? null : evaluateElements(elements, c.expectedElements)

  const expected = (c.expectedRisks || []).length
  const produced = evaluated.length
  const matched = matching.matched.length
  const recallPercent = expected === 0 ? null : percent(matched, expected)
  const precisionPercent = produced === 0 ? null : percent(matched, produced)
  const falsePositiveRatePercent = produced === 0 ? 0 : percent(produced - matched, produced)

  console.log(
    `[${c.id}] contractId=${result.contractId}, 耗时=${(durationMs / 1000).toFixed(1)}s, `
    + `期望=${expected}, 检出=${produced}, 命中=${matched}, `
    + `召回=${recallPercent === null ? '-' : recallPercent + '%'}, `
    + `精确=${precisionPercent === null ? '-' : precisionPercent + '%'}, `
    + `tokens=${result.totalTokens ?? '-'}`
  )
  if (result.profileName) console.log(`[${c.id}] 审查方案: ${result.profileName}`)

  return {
    id: c.id,
    contractId: result.contractId,
    reportFileName: result.fileName || null,
    profileName: result.profileName || null,
    durationMs,
    tokens: {
      prompt: result.promptTokens ?? null,
      completion: result.completionTokens ?? null,
      total: result.totalTokens ?? null
    },
    expected,
    produced,
    matched,
    missed: matching.missed,
    extra: matching.extra,
    recallPercent,
    precisionPercent,
    falsePositiveRatePercent,
    risks: evaluated.map((r) => ({
      id: r.id,
      source: r.source,
      title: r.title,
      level: r.riskLevel,
      ruleKey: r.ruleKey,
      originalClause: r.originalClause,
      matched: matching.matched.some((m) => m.risk.id === r.id)
    })),
    allRiskCount: risks.length,
    elements: elementEval
  }
}

async function uploadContract(filePath) {
  const bytes = await fs.readFile(filePath)
  const form = new FormData()
  form.append('file', new Blob([bytes], { type: 'text/plain' }), path.basename(filePath))
  const json = await fetchJson(`${baseUrl}/api/contract/upload`, { method: 'POST', body: form })
  if (!json.success || !json.filePath) {
    throw new Error(json.message || '上传合同失败')
  }
  return json
}

async function reviewContract(filePath) {
  const qs = new URLSearchParams({ filePath })
  if (profileId) qs.set('profileId', profileId)
  const resp = await fetch(`${baseUrl}/api/contract/review-stream?${qs}`, {
    signal: AbortSignal.timeout(timeoutMs)
  })
  if (!resp.ok || !resp.body) throw new Error(`审查流连接失败: HTTP ${resp.status}`)

  const reader = resp.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''
  let result = null

  while (true) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    const events = buffer.split(/\r?\n\r?\n/)
    buffer = events.pop() || ''

    for (const raw of events) {
      const parsed = parseSse(raw)
      if (!parsed) continue
      if (parsed.event === 'progress') {
        process.stderr.write('.')
      } else if (parsed.event === 'result') {
        result = JSON.parse(parsed.data)
      } else if (parsed.event === 'error') {
        throw new Error(parsed.data || '审查流返回错误')
      }
    }
  }
  process.stderr.write('\n')
  if (!result) throw new Error('审查流结束但未收到 result 事件')
  return result
}

function parseSse(raw) {
  let event = 'message'
  const dataLines = []
  for (const line of raw.split(/\r?\n/)) {
    if (line.startsWith('event:')) event = line.slice(6).trim()
    else if (line.startsWith('data:')) dataLines.push(line.slice(5).replace(/^ /, ''))
  }
  if (!dataLines.length) return null
  return { event, data: dataLines.join('\n') }
}

async function fetchRisks(contractId) {
  const json = await fetchJson(`${baseUrl}/api/contract/${contractId}/risks`)
  return Array.isArray(json.list) ? json.list : []
}

async function extractElements(contractId) {
  const json = await fetchJson(`${baseUrl}/api/contract/${contractId}/elements/extract`, {
    method: 'POST'
  })
  if (!json.success) throw new Error(json.message || '要素抽取失败')
  return Array.isArray(json.list) ? json.list : []
}

async function fetchJson(url, options = {}) {
  const resp = await fetch(url, options)
  const text = await resp.text()
  let json
  try {
    json = JSON.parse(text)
  } catch {
    throw new Error(`HTTP ${resp.status} 返回非 JSON: ${text.slice(0, 160)}`)
  }
  if (!resp.ok) throw new Error(`HTTP ${resp.status}: ${json.message || text.slice(0, 160)}`)
  return json
}

function matchRisks(produced, expected) {
  const used = new Set()
  const matched = []
  const missed = []
  for (const exp of expected) {
    const idx = produced.findIndex((risk, i) => !used.has(i) && matchesExpectation(risk, exp))
    if (idx >= 0) {
      used.add(idx)
      matched.push({ expected: exp, risk: produced[idx] })
    } else {
      missed.push(exp)
    }
  }
  return {
    matched,
    missed,
    extra: produced.filter((_, i) => !used.has(i))
  }
}

function matchesExpectation(risk, exp) {
  if (exp.source && risk.source !== exp.source) return false
  if (exp.level && String(risk.riskLevel || '').toUpperCase() !== String(exp.level).toUpperCase()) {
    return false
  }
  const title = String(risk.title || '')
  if (exp.title && title && (title.includes(exp.title) || exp.title.includes(title))) return true
  if (Array.isArray(exp.keywords) && exp.keywords.length) {
    const haystack = [
      risk.title, risk.originalClause, risk.standardRequirement,
      risk.suggestion, risk.legalBasis
    ].filter(Boolean).join('\n').toLowerCase()
    return exp.keywords.some((k) => haystack.includes(String(k).toLowerCase()))
  }
  return Boolean(exp.title) && Boolean(title) && title.includes(exp.title)
}

function evaluateElements(elements, expectedElements) {
  const rows = []
  for (const [type, alternatives] of Object.entries(expectedElements || {})) {
    const candidates = elements.filter((e) => e.elementType === type)
    const hit = candidates.some((e) => elementMatches(e.value, alternatives))
    rows.push({
      type,
      expected: alternatives,
      actual: candidates.map((e) => e.value).filter(Boolean),
      hit
    })
  }
  const total = rows.length
  const hits = rows.filter((r) => r.hit).length
  return { total, hits, accuracyPercent: total ? percent(hits, total) : null, rows }
}

function elementMatches(actual, alternatives) {
  const a = normalizeElementValue(actual)
  if (!a) return false
  return (alternatives || []).some((alt) => {
    const e = normalizeElementValue(alt)
    if (!e || e.length < 2) return false
    return a.includes(e) || e.includes(a)
  })
}

function normalizeElementValue(raw) {
  return String(raw ?? '')
    .toLowerCase()
    .replace(/人民币|rmb|￥|¥/g, '')
    .replace(/[\s,，、]/g, '')
    .replace(/元整|元/g, '')
    .replace(/年|月/g, '-')
    .replace(/日/g, '')
    .replace(/%/g, '')
    .replace(/(\d+(?:\.\d+)?)万/g, (_, n) => String(Number(n) * 10000))
    .replace(/-0(\d)/g, '-$1')
}

function buildReport(manifest, runAt, results) {
  const ok = results.filter((r) => !r.error)
  const expectedTotal = sum(ok, 'expected')
  const producedTotal = sum(ok, 'produced')
  const matchedTotal = sum(ok, 'matched')
  const elementRows = ok.flatMap((r) => r.elements?.rows || [])
  const elementHits = elementRows.filter((r) => r.hit).length

  const aggregate = {
    cases: results.length,
    succeeded: ok.length,
    expected: expectedTotal,
    produced: producedTotal,
    matched: matchedTotal,
    missed: expectedTotal - matchedTotal,
    extra: producedTotal - matchedTotal,
    recallPercent: expectedTotal ? percent(matchedTotal, expectedTotal) : null,
    precisionPercent: producedTotal ? percent(matchedTotal, producedTotal) : null,
    falsePositiveRatePercent: producedTotal ? percent(producedTotal - matchedTotal, producedTotal) : 0,
    durationMs: sum(ok, 'durationMs'),
    tokens: sumTokens(ok),
    elements: elementRows.length
      ? { total: elementRows.length, hits: elementHits, accuracyPercent: percent(elementHits, elementRows.length) }
      : null
  }

  return {
    runAt: runAt.toISOString(),
    baseUrl,
    profileId,
    dataset: manifest.name,
    evaluateSources: manifest.evaluateSources || [],
    aggregate,
    cases: results,
    errors: results.filter((r) => r.error).map((r) => ({ id: r.id, error: r.error })),
    contractIds: ok.map((r) => r.contractId).filter(Boolean)
  }
}

function renderMarkdown(report) {
  const a = report.aggregate
  const lines = []
  lines.push(`# 合同审查质量基线报告`)
  lines.push('')
  lines.push(`- 运行时间：${new Date(report.runAt).toLocaleString('zh-CN')}`)
  lines.push(`- 数据集：${report.dataset || '-'}`)
  lines.push(`- 服务地址：${report.baseUrl}`)
  const caseProfiles = [...new Set(report.cases.filter((c) => c.profileName).map((c) => c.profileName))]
  lines.push(`- 审查方案：${report.profileId ?? (caseProfiles.length ? `${caseProfiles.join(' / ')}（系统默认）` : '默认')}`)
  lines.push(`- 评估来源：${(report.evaluateSources || []).join(', ') || '全部'}`)
  lines.push('')
  lines.push('## 汇总')
  lines.push('')
  lines.push('| 指标 | 数值 |')
  lines.push('| --- | --- |')
  lines.push(`| 用例数 | ${a.cases}（成功 ${a.succeeded}） |`)
  lines.push(`| 期望风险 / 检出 / 命中 | ${a.expected} / ${a.produced} / ${a.matched} |`)
  lines.push(`| 漏检 / 多余检出 | ${a.missed} / ${a.extra} |`)
  lines.push(`| 召回率 | ${fmtPercent(a.recallPercent)} |`)
  lines.push(`| 准确率（精确率） | ${fmtPercent(a.precisionPercent)} |`)
  lines.push(`| 误报候选率 | ${fmtPercent(a.falsePositiveRatePercent)} |`)
  lines.push(`| 总耗时 | ${(a.durationMs / 1000).toFixed(1)}s |`)
  lines.push(`| 总 tokens | ${a.tokens ?? '-'} |`)
  if (a.elements) {
    lines.push(`| 要素准确率 | ${fmtPercent(a.elements.accuracyPercent)}（${a.elements.hits}/${a.elements.total}） |`)
  }
  lines.push('')
  lines.push('## 分案结果')
  lines.push('')
  lines.push('| 用例 | 合同ID | 期望 | 检出 | 命中 | 召回 | 准确率 | 耗时 | tokens |')
  lines.push('| --- | --- | --- | --- | --- | --- | --- | --- | --- |')
  for (const c of report.cases) {
    if (c.error) {
      lines.push(`| ${c.id} | - | - | - | - | - | - | - | 失败: ${escapeCell(c.error)} |`)
      continue
    }
    lines.push(`| ${c.id} | ${c.contractId} | ${c.expected} | ${c.produced} | ${c.matched} | `
      + `${fmtPercent(c.recallPercent)} | ${fmtPercent(c.precisionPercent)} | `
      + `${(c.durationMs / 1000).toFixed(1)}s | ${c.tokens.total ?? '-'} |`)
  }
  lines.push('')

  const missed = report.cases.filter((c) => !c.error && c.missed?.length)
  if (missed.length) {
    lines.push('## 漏检明细')
    lines.push('')
    for (const c of missed) {
      for (const m of c.missed) {
        lines.push(`- ${c.id}: ${m.title || m.keywords?.join('/') || '未命名期望'}（${m.level || '任意等级'}）`)
      }
    }
    lines.push('')
  }

  const extra = report.cases.filter((c) => !c.error && c.extra?.length)
  if (extra.length) {
    lines.push('## 多余检出（误报候选，需人工确认）')
    lines.push('')
    for (const c of extra) {
      for (const r of c.extra) {
        lines.push(`- ${c.id}: [${r.source}] ${r.title || '未命名'}（${r.riskLevel || '-'}）`)
      }
    }
    lines.push('')
  }

  const elementCases = report.cases.filter((c) => !c.error && c.elements)
  if (elementCases.length) {
    lines.push('## 要素抽取')
    lines.push('')
    for (const c of elementCases) {
      lines.push(`### ${c.id}（${c.elements.hits}/${c.elements.total}）`)
      lines.push('')
      lines.push('| 类型 | 期望 | 实际 | 结果 |')
      lines.push('| --- | --- | --- | --- |')
      for (const row of c.elements.rows) {
        lines.push(`| ${row.type} | ${escapeCell((row.expected || []).join(' / '))} | `
          + `${escapeCell((row.actual || []).join(' / ') || '-')} | ${row.hit ? '命中' : '未命中'} |`)
      }
      lines.push('')
    }
  }

  lines.push('## 口径说明')
  lines.push('')
  lines.push('- 召回率 = 命中的期望风险 / 全部期望风险；衡量规则与模型是否漏检。')
  lines.push('- 准确率 = 命中风险 / 本次检出风险；多余检出只是误报候选，不等于确认误报。')
  lines.push('- 误报最终以律师在复核时勾选“AI 误报”为准，看板质量面板按该口径统计。')
  lines.push('- 合规轮（compliance）默认不计入本报告指标，可在 manifest 的 evaluateSources 中调整。')
  lines.push('- 每次评测会真实调用模型并写入合同台账，结束后按提示清理。')
  lines.push('')
  return lines.join('\n')
}

function printSummary(report) {
  const a = report.aggregate
  console.log('\n===== 汇总 =====')
  console.log(`用例: ${a.cases}（成功 ${a.succeeded}）`)
  console.log(`期望/检出/命中: ${a.expected}/${a.produced}/${a.matched}`)
  console.log(`召回率: ${fmtPercent(a.recallPercent)}，准确率: ${fmtPercent(a.precisionPercent)}`)
  console.log(`误报候选率: ${fmtPercent(a.falsePositiveRatePercent)}`)
  console.log(`总耗时: ${(a.durationMs / 1000).toFixed(1)}s，总 tokens: ${a.tokens ?? '-'}`)
  if (a.elements) console.log(`要素准确率: ${fmtPercent(a.elements.accuracyPercent)}`)
  if (report.errors.length) console.log(`失败用例: ${report.errors.map((e) => e.id).join(', ')}`)
}

function sum(items, key) {
  return items.reduce((total, item) => total + (Number(item[key]) || 0), 0)
}

function sumTokens(items) {
  return items.reduce((total, item) => total + (Number(item.tokens?.total) || 0), 0)
}

function percent(numerator, denominator) {
  if (!denominator) return 0
  return Math.round((numerator * 1000) / denominator) / 10
}

function fmtPercent(value) {
  return value === null || value === undefined ? '-' : `${value}%`
}

function escapeCell(value) {
  return String(value ?? '').replace(/\|/g, '\\|').replace(/\n/g, ' ')
}

function timestamp(date) {
  const p = (n) => String(n).padStart(2, '0')
  return `${date.getFullYear()}${p(date.getMonth() + 1)}${p(date.getDate())}-`
    + `${p(date.getHours())}${p(date.getMinutes())}${p(date.getSeconds())}`
}

function printUsage() {
  console.log(`合同审查质量基线评测

用法:
  node eval/run-review-eval.mjs [选项]

选项:
  --base-url <url>       主服务地址，默认 http://localhost:8001
  --profile <id>         审查方案 id，默认使用系统默认方案
  --case <ids>           只运行指定用例，多个用逗号分隔，如 EVAL-02,EVAL-03
  --elements             同时执行要素抽取并评估 expectedElements
  --manifest <path>      指定数据集清单，默认 eval/manifest.json
  --timeout <ms>         单案审查超时，默认 600000（10 分钟）
  --min-recall <n>       召回率低于 n% 时返回非零退出码
  --max-fp-rate <n>      误报候选率高于 n% 时返回非零退出码
  --help                 显示本帮助

说明:
  - 每个用例会上传合同、真实调用模型审查并写入台账，产生 token 消耗。
  - 结束后按输出提示执行 eval/cleanup-eval-data.sql 清理评测数据。
  - 报告输出到 eval/reports/。`)
}
