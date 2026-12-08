import { test } from 'node:test'
import assert from 'node:assert/strict'
import { buildTimeline, condenseTimeline, elapsedSeconds, exploreSummary, formatDuration, toolLabel } from '../src/executionTimeline.ts'

const tool = (step, callId, name, args, status = 'COMPLETED') => ({ runId: 'r', step, callId, name, arguments: JSON.stringify(args), status, output: '', startedAt: null, finishedAt: null })
const step = (number, outputStart, reasoning = '', startedAt = '2026-01-01T00:00:00Z', reasoningAt = null, finishedAt = null) => ({ step: number, outputStart, reasoning, startedAt, reasoningAt, finishedAt })

test('condensing hides brief finished reasoning, keeps long or live reasoning and merges adjacent exploration', () => {
  const read = callId => ({ kind: 'tool', key: callId, tool: tool(1, callId, 'read_file', { path: 'A.java' }) })
  const items = [read('a'), { kind: 'reasoning', key: 'r1', text: '短', seconds: 4, live: false }, { kind: 'explore', key: 'e', tools: [tool(2, 'b', 'search_files', { query: 'x' }), tool(2, 'c', 'list_directory', {})] },
    { kind: 'reasoning', key: 'r2', text: '长', seconds: 12, live: false }, read('d'), { kind: 'reasoning', key: 'r3', text: '进行中', seconds: 0, live: true }]
  const { items: condensed, hidden } = condenseTimeline(items)
  assert.equal(hidden, 1)
  assert.deepEqual(condensed.map(item => item.key), ['a', 'r2', 'd', 'r3'])
  assert.deepEqual(condensed[0].tools.map(value => value.callId), ['a', 'b', 'c'])
  assert.equal(items.length, 6)
})

test('steps interleave reasoning, text and tools and keep the final answer outside the process', () => {
  const output = '先读取代码分析完成'
  const steps = [step(1, 0, '想一想', '2026-01-01T00:00:00Z', '2026-01-01T00:00:03Z'), step(2, 5)]
  const tools = [tool(1, 'a', 'read_file', { path: 'App.java' }), tool(1, 'b', 'search_files', { query: 'class' })]
  const { items, answer } = buildTimeline(output, steps, tools, false)
  assert.deepEqual(items.map(item => item.kind), ['reasoning', 'text', 'explore'])
  assert.equal(items[0].seconds, 3)
  assert.equal(items[1].text, '先读取代码')
  assert.equal(items[2].tools.length, 2)
  assert.equal(answer, '分析完成')
})
test('active runs keep streaming text inside the process and mark live reasoning', () => {
  const { items, answer } = buildTimeline('', [step(1, 0, '思考中')], [], true)
  assert.equal(answer, '')
  assert.equal(items[0].live, true)
})
test('failed runs ending in tools have no answer and non-explore tools stay single rows', () => {
  const tools = [tool(1, 'a', 'read_file', { path: 'a' }), tool(1, 'b', 'propose_command', { command: 'npm test' }), tool(1, 'c', 'read_file', { path: 'b' })]
  const { items, answer } = buildTimeline('', [step(1, 0)], tools, false)
  assert.equal(answer, '')
  assert.deepEqual(items.map(item => item.kind), ['tool', 'tool', 'tool'])
})
test('legacy runs without steps show tools and the whole output as answer', () => {
  const { items, answer } = buildTimeline('完整回答', [], [tool(1, 'a', 'git_status', {})], false)
  assert.equal(items.length, 1)
  assert.equal(answer, '完整回答')
})
test('labels, summaries and durations are readable', () => {
  assert.deepEqual(toolLabel(tool(1, 'a', 'read_file', { path: 'a.ts', start_line: 3, end_line: 9 })), { icon: 'file', verb: '读取', target: 'a.ts:3-9' })
  assert.equal(toolLabel(tool(1, 'a', 'mcp_tool', {})).raw, true)
  assert.deepEqual(toolLabel(tool(1, 'a', 'external_agent_tool', { title: 'Run tests', input: { cmd: 'mvn test' } })), { icon: 'puzzle', verb: '调用', target: 'Run tests', raw: true })
  assert.deepEqual(toolLabel(tool(1, 'a', 'delegate_task', { agent: 'explore', description: '调查存储层', prompt: 'x' })), { icon: 'branch', verb: '委派 explore', target: '调查存储层' })
  assert.equal(toolLabel({ ...tool(1, 'a', 'read_file', {}), arguments: '{bad' }).target, '')
  assert.equal(exploreSummary([tool(1, 'a', 'read_file', { path: 'x' }), tool(1, 'b', 'read_file', { path: 'x' }), tool(1, 'c', 'search_files', { query: 'q' }, 'RUNNING')]), '正在探索 1 个文件，1 次搜索')
  assert.equal(exploreSummary([tool(1, 'a', 'read_file', { path: 'x' }, 'FAILED'), tool(1, 'b', 'read_file', { path: 'y' })]), '已探索 2 个文件（1 次失败）')
  assert.equal(formatDuration(0), '1 秒')
  assert.equal(formatDuration(125), '2 分 5 秒')
  assert.equal(elapsedSeconds([step(1, 0, '', '2026-01-01T00:00:00Z', null, '2026-01-01T00:00:42Z')], 0), 42)
  assert.deepEqual(toolLabel(tool(1, 'a', 'find_files', { pattern: '**/*.java', path: 'src' })), { icon: 'search', verb: '查找文件', target: '**/*.java · src' })
  assert.deepEqual(toolLabel(tool(1, 'a', 'search_files', { query: 'foo.*bar', regex: true, file_glob: '*.ts' })), { icon: 'search', verb: '搜索', target: '"foo.*bar" (正则 · *.ts)' })
  assert.deepEqual(toolLabel(tool(1, 'a', 'web_search', { query: 'Spring Boot 3.5' })), { icon: 'globe', verb: '联网搜索', target: 'Spring Boot 3.5' })
  assert.deepEqual(toolLabel(tool(1, 'a', 'web_fetch', { url: 'https://example.com' })), { icon: 'globe', verb: '读取网页', target: 'https://example.com' })
  assert.deepEqual(toolLabel(tool(1, 'a', 'propose_file_change', { operation: 'delete', path: 'old.txt' })), { icon: 'edit', verb: '提议删除', target: 'old.txt' })
  assert.deepEqual(toolLabel(tool(1, 'a', 'desktop_windows', {})), { icon: 'monitor', verb: '列出桌面窗口', target: '' })
  assert.deepEqual(toolLabel(tool(1, 'a', 'desktop_observe', { app: 'Notepad' })), { icon: 'eye', verb: '观测桌面', target: 'Notepad' })
  assert.deepEqual(toolLabel(tool(1, 'a', 'desktop_click', { element_token: 'btn_save' })), { icon: 'monitor', verb: '点击桌面元素', target: 'btn_save' })
  assert.deepEqual(toolLabel(tool(1, 'a', 'desktop_click', { x: 120, y: 80 })), { icon: 'monitor', verb: '点击桌面元素', target: '(120, 80)' })
  assert.deepEqual(toolLabel(tool(1, 'a', 'desktop_key', { keys: ['Ctrl', 'S'] })), { icon: 'terminal', verb: '发送快捷键', target: 'Ctrl + S' })
  assert.deepEqual(toolLabel(tool(1, 'a', 'desktop_app', { action: 'launch', app: 'Calculator' })), { icon: 'monitor', verb: '桌面应用 launch', target: 'Calculator' })
  assert.equal(exploreSummary([tool(1, 'a', 'find_files', { pattern: '*.ts' }), tool(1, 'b', 'web_search', { query: 'docs' })]), '已探索 1 次查找，1 次联网检索')
})
