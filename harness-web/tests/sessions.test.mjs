import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { compileScript, parse } from '@vue/compiler-sfc'
import ts from 'typescript'
import * as vue from 'vue'

// 运行真实组件的状态逻辑；子组件和浏览器事件不参与这些会话生命周期测试。
function boot({ stored = new Map(), mock, upload } = {}) {
  globalThis.localStorage = { getItem: key => stored.get(key) ?? null, setItem: (key, value) => stored.set(key, value), removeItem: key => stored.delete(key) }
  globalThis.window = { innerWidth: 1200, matchMedia: () => ({ matches: false }) }
  globalThis.document = { documentElement: { style: { setProperty() {} } } }
  globalThis.EventSource = class {
    close() {}
    addEventListener(name, listener) { this[name] = listener }
    emit(event) { this['run-event']({ data: JSON.stringify({ sessionId: 'session-1', runId: 'run-1', ...event }) }) }
  }
  const calls = [], saved = new Map(), runs = new Map()
  let rejectRun = false
  const request = async (path, body) => {
    calls.push({ path, body })
    const response = mock?.(path, body)
    if (response !== undefined) return response
    if (path === '/sessions' && body) {
      const session = { id: `session-${saved.size + 1}`, ...body, workspace: body.workspaceId ? 'E:/project' : '', modelProfileId: '', reasoningEffort: '', approvalMode: 'MANUAL' }
      saved.set(session.id, session)
      return session
    }
    if (path === '/sessions') return [...saved.values()]
    if (path === '/workspaces' && body) return { ...state.workspaces.value[0], ...body }
    if (path === '/workspaces') return state.workspaces.value
    if (path.endsWith('/attachments')) return []
    if (path.endsWith('/follow-ups')) return []
    if (path.endsWith('/runs')) {
      if (rejectRun) throw new Error('network unavailable')
      const id = path.split('/')[2]
      const run = { id: 'run-1', status: 'COMPLETED', ...body }
      runs.set(id, [run])
      return run
    }
    const id = path.split('/')[2]
    assert.ok(saved.has(id), path)
    return { session: saved.get(id), runs: runs.get(id) || [], lastSeq: 0, usage: null }
  }
  const cache = new Map(), nativeRequire = createRequire(import.meta.url)
  function load(path) {
    if (cache.has(path)) return cache.get(path).exports
    const module = { exports: {} }
    cache.set(path, module)
    let source = readFileSync(path, 'utf8')
    if (path.endsWith('.vue')) source = compileScript(parse(source).descriptor, { id: 'session-test' }).content
    const output = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText
    new Function('require', 'module', 'exports', output)(name => {
      if (name === 'vue') return { ...vue, onMounted() {}, onUnmounted() {} }
      if (name.endsWith('.vue')) return {}
      if (name === './preferences') {
        const pref = vue.ref({ chatFontSize: 'standard', autoScroll: true, sendShortcut: 'enter', startupAnimation: false, startupAnimationStyle: 'orbital' })
        return {
          preferences: pref,
          normalizeStartupAnimationStyle: value => value === 'prism' || value === 'terminal' ? value : 'orbital',
          updatePreferences: patch => { pref.value = { ...pref.value, ...patch } },
          shouldSendPrompt: () => true,
        }
      }
      if (name.startsWith('.')) {
        const exports = load(resolve(dirname(path), `${name}.ts`))
        return name === './api' ? { ...exports, api: request, upload: upload || exports.upload } : exports
      }
      return nativeRequire(name)
    }, module, module.exports)
    return module.exports
  }
  const scope = vue.effectScope()
  const state = scope.run(() => load(fileURLToPath(new URL('../src/App.vue', import.meta.url))).default.setup({}, { expose() {} }))
  state.profiles.value = [{ id: 'default', model: { configured: true } }]
  state.workspaces.value = [{ id: 'workspace-1', name: '项目', directories: ['E:/project'], icon: 'folder', color: '#123456', revision: 0 }]
  return { state, calls, saved, stored, rejectRun: value => { rejectRun = value },
    workspaceSettings: (props, emit) => scope.run(() => load(fileURLToPath(new URL('../src/WorkspaceSettings.vue', import.meta.url))).default.setup(props, { emit, expose() {} })),
    close: () => { scope.stop(); state.source?.close(); clearTimeout(state.refreshTimer); clearTimeout(state.watchdogTimer) } }
}

test('repeated new actions and workspace selection do not save or list empty conversations', async t => {
  const app = boot(); t.after(app.close)
  const s = app.state
  await s.createSession(); await s.createSession(); await s.createSession()
  await s.send()
  assert.equal(app.calls.length, 0)
  await s.createWorkspaceSession('workspace-1'); await s.createWorkspaceSession('workspace-1')
  s.prompt.value = '尚未发送'
  await s.chooseWorkspace('')
  await s.chooseWorkspace('workspace-1')
  await s.reloadSessions()
  assert.equal(app.saved.size, 0)
  assert.deepEqual(s.sessions.value, [])
  assert.equal(s.selectedId.value, '')
  assert.equal(s.snapshot.value.session.workspaceId, 'workspace-1')
  assert.equal(s.prompt.value, '尚未发送')
  assert.equal(app.calls.some(call => call.path === '/sessions' && call.body), false)
})

test('saving a multi-root workspace before sending updates only the draft', async t => {
  const app = boot(); t.after(app.close)
  const s = app.state
  await s.createSession()
  s.prompt.value = '尚未发送'
  let selected
  const settings = app.workspaceSettings({ initialPath: '', disabled: false }, (name, value) => { if (name === 'saved') selected = value })
  settings.name.value = '草稿项目'
  settings.directories.value = ['E:/project', 'E:/other']
  await settings.save()
  assert.ok(selected)
  await s.workspaceSaved(selected)
  assert.equal(app.saved.size, 0)
  assert.equal(s.selectedId.value, '')
  assert.equal(s.snapshot.value.session.workspace, '["E:/project","E:/other"]')
  assert.equal(s.prompt.value, '尚未发送')
  assert.equal(app.calls.some(call => call.path === '/sessions' && call.body), false)
})

test('unsaved workspace drafts isolate text, mentions and attachments even across first submission', async t => {
  const app = boot(); t.after(app.close)
  const s = app.state
  s.workspaces.value.push({ id: 'workspace-2', directories: ['E:/other'] })
  await s.createWorkspaceSession('workspace-1')
  s.prompt.value = '项目一'
  s.draftMentions.value = [{ root: 1, path: 'README.md', directory: false }]
  s.draftAttachments.value = [{ key: 'a', id: 'upload-1', name: 'a.txt', preview: '', error: '' }]
  await s.createWorkspaceSession('workspace-2')
  assert.equal(s.prompt.value, '')
  assert.deepEqual(s.draftMentions.value, [])
  assert.deepEqual(s.draftAttachments.value, [])
  s.prompt.value = '项目二'
  await s.chooseWorkspace('workspace-1')
  assert.equal(s.prompt.value, '项目一')
  assert.equal(s.draftMentions.value[0].path, 'README.md')
  assert.equal(s.draftAttachments.value[0].id, 'upload-1')
  await s.chooseWorkspace('workspace-2')
  await s.send()
  const run = app.calls.find(call => call.path.endsWith('/runs'))
  assert.equal(run.body.prompt, '项目二')
  assert.deepEqual(run.body.attachmentIds, [])
  assert.deepEqual(run.body.mentions, [])
  await s.createWorkspaceSession('workspace-1')
  assert.equal(s.prompt.value, '项目一')
  assert.equal(s.draftAttachments.value[0].id, 'upload-1')
  await s.createWorkspaceSession('workspace-2')
  assert.equal(s.hasDraftContent.value, false)
})

test('choosing a first project keeps the unassigned draft and later upload completion belongs only to that project', async t => {
  let finish
  const app = boot({ upload: () => new Promise(resolve => { finish = resolve }) }); t.after(app.close)
  const s = app.state
  s.workspaces.value.push({ id: 'workspace-2', directories: ['E:/other'] })
  await s.createSession()
  s.prompt.value = '初始提问'
  s.addFiles([new File(['hello'], 'draft.txt', { type: 'text/plain' })])
  await s.chooseWorkspace('workspace-1')
  assert.equal(s.prompt.value, '初始提问')
  assert.equal(s.draftAttachments.value.length, 1)
  await s.createWorkspaceSession('workspace-2')
  finish({ id: 'upload-1', name: 'draft.txt', mediaType: 'text/plain' })
  await vue.nextTick()
  assert.equal(s.hasDraftContent.value, false)
  await s.createWorkspaceSession('workspace-1')
  assert.equal(s.draftAttachments.value[0].id, 'upload-1')
  const reopened = boot({ stored: app.stored }); t.after(reopened.close)
  assert.equal(reopened.state.hasDraftContent.value, false)
  await reopened.state.createWorkspaceSession('workspace-1')
  assert.equal(reopened.state.prompt.value, '初始提问')
  assert.equal(reopened.state.draftAttachments.value[0].id, 'upload-1')
})

test('first send saves once and retains workspace, model choice, mentions and attachments', async t => {
  const app = boot(); t.after(app.close)
  const s = app.state
  await s.createWorkspaceSession('workspace-1')
  s.prompt.value = '分析项目'
  s.reasoningEffort.value = 'high'
  s.approvalMode.value = 'SMART'
  s.draftMentions.value = [{ root: 1, path: 'README.md', directory: false }]
  s.draftAttachments.value = [{ key: 'a', id: 'attachment-1', name: 'notes.txt', preview: '', error: '' }]
  assert.equal(app.saved.size, 0)
  await s.send()
  assert.equal(app.saved.size, 1)
  assert.equal(s.sessions.value.length, 1)
  assert.equal(s.selectedId.value, 'session-1')
  const created = app.calls.find(call => call.path === '/sessions' && call.body)
  assert.equal(created.body.workspaceId, 'workspace-1')
  const submitted = app.calls.find(call => call.path.endsWith('/runs'))
  assert.deepEqual(submitted.body.mentions, [{ root: 1, path: 'README.md', directory: false }])
  assert.deepEqual(submitted.body.attachmentIds, ['attachment-1'])
  assert.equal(submitted.body.reasoningEffort, 'high')
  assert.equal(submitted.body.approvalMode, 'SMART')
  assert.equal(s.prompt.value, '')
})

test('attachment-only first messages submit and uncertain retries reuse the same session and request', async t => {
  const app = boot(); t.after(app.close)
  const s = app.state
  await s.createSession()
  s.draftAttachments.value = [{ key: 'a', id: 'attachment-1', name: 'notes.txt', preview: '', error: '' }]
  app.rejectRun(true)
  await s.send()
  assert.equal(app.saved.size, 1)
  assert.ok(s.pending.value)
  app.rejectRun(false)
  await s.send()
  const submissions = app.calls.filter(call => call.path.endsWith('/runs'))
  assert.equal(app.saved.size, 1)
  assert.equal(submissions.length, 2)
  assert.equal(submissions[0].body.requestId, submissions[1].body.requestId)
  assert.equal(submissions[0].body.prompt, '见附件：notes.txt')
})

test('new drafts leave existing conversations and their unsent text intact', async t => {
  const app = boot(); t.after(app.close)
  const s = app.state
  await s.createWorkspaceSession('workspace-1')
  s.prompt.value = '已发送'
  await s.send()
  s.prompt.value = '原会话的未发送消息'
  s.approvalMode.value = 'SMART'
  await s.createSession()
  assert.equal(s.selectedId.value, '')
  assert.equal(s.approvalMode.value, 'MANUAL')
  assert.equal(app.saved.size, 1)
  await s.reloadSessions()
  assert.equal(s.sessions.value.length, 1)
  await s.selectSession('session-1')
  assert.equal(s.prompt.value, '原会话的未发送消息')
  assert.equal(s.snapshot.value.runs.length, 1)
})

// 每次使用真实的 App.vue 状态逻辑，只有请求和 SSE 来源为测试替身。
async function runningApp(t, options) {
  const app = boot(options); t.after(app.close)
  const s = app.state
  await s.createWorkspaceSession('workspace-1')
  s.prompt.value = '分析项目'
  await s.send()
  Object.assign(s.snapshot.value.runs[0], { status: 'RUNNING', output: '' })
  return app
}

test('live text is appended once, gaps reconcile and terminal events preempt the four-second poll', async t => {
  let latest
  const app = await runningApp(t, { mock: path => path === '/sessions/session-1' ? latest : undefined })
  const s = app.state
  const view = s.snapshot.value
  const stream = s.source
  s.scheduleRefresh('session-1', s.revision, 4000)
  const before = app.calls.length
  stream.emit({ seq: 1, type: 'TEXT', text: '你好' })
  stream.emit({ seq: 1, type: 'TEXT', text: '你好' })
  stream.emit({ seq: 2, type: 'REASONING' })
  stream.emit({ seq: 3, type: 'TEXT', text: '！' })
  assert.equal(view.runs[0].output, '你好！')
  assert.equal(view.lastSeq, 3)
  assert.equal(app.calls.length, before)
  stream.emit({ seq: 5, type: 'TEXT', text: '乱序' })
  assert.equal(view.runs[0].output, '你好！')
  latest = { ...view, lastSeq: 6, runs: [{ ...view.runs[0], status: 'COMPLETED', output: '你好！完成' }] }
  stream.emit({ seq: 6, type: 'STATE' })
  await new Promise(resolve => setTimeout(resolve, 350))
  assert.equal(s.snapshot.value.runs[0].status, 'COMPLETED')
  assert.equal(s.snapshot.value.runs[0].output, '你好！完成')
  assert.equal(app.calls.slice(before).filter(call => call.path === '/sessions/session-1').length, 1)
  await s.createSession()
  stream.emit({ seq: 7, type: 'TEXT', text: '旧会话' })
  assert.deepEqual(s.snapshot.value.runs, [])
})

test('in-flight attachment completes in its original draft and survives switching and reload with mentions', async t => {
  let finish
  const app = await runningApp(t, { upload: () => new Promise(resolve => { finish = resolve }) })
  const s = app.state
  s.prompt.value = '原会话的草稿'
  s.draftMentions.value = [{ root: 1, path: 'README.md', directory: false }]
  s.addFiles([new File(['hello'], 'notes.txt', { type: 'text/plain' })])
  await s.createSession()
  finish({ id: 'upload-1', name: 'notes.txt', mediaType: 'text/plain' })
  await vue.nextTick()
  assert.equal(s.draftAttachments.value.length, 0)
  assert.equal(s.draftMentions.value.length, 0)
  await s.selectSession('session-1')
  assert.equal(s.draftAttachments.value[0].id, 'upload-1')
  assert.equal(s.draftMentions.value[0].path, 'README.md')
  const reloaded = boot({ stored: app.stored }); t.after(reloaded.close)
  reloaded.saved.set('session-1', app.saved.get('session-1'))
  await reloaded.state.selectSession('session-1')
  assert.equal(reloaded.state.draftAttachments.value[0].id, 'upload-1')
  assert.equal(reloaded.state.draftMentions.value[0].path, 'README.md')
  assert.equal(reloaded.state.prompt.value, '原会话的草稿')
  await reloaded.state.send()
  assert.equal(app.stored.has('harness.inputs.session-1'), false)
})

test('steering is explicit, queued retries keep identity and paused messages never auto-send', async t => {
  let items = [], fail = true
  const app = await runningApp(t, { mock: (path, body) => {
    if (!path.endsWith('/follow-ups')) return
    if (!body) return items
    if (body.mode === 'QUEUE' && fail) { fail = false; throw new Error('offline') }
    items = [...items, { ...body, status: 'PENDING', revision: 0 }]
    return items
  } })
  const s = app.state
  s.prompt.value = '不要修改数据库'
  await s.send()
  assert.equal(items[0].mode, 'STEER')
  assert.equal(items[0].runId, 'run-1')
  assert.equal(s.prompt.value, '')
  s.prompt.value = '再跑一次测试'
  await s.submitFollowUp('QUEUE')
  const retry = s.pending.value.requestId
  await s.send()
  assert.equal(items[1].mode, 'QUEUE')
  assert.equal(items[1].requestId, retry)
  assert.equal(s.queuedMessages.value.length, 2)
  items = [{ ...items[0], status: 'DELIVERED' }, { ...items[1], status: 'PAUSED' }]
  s.snapshot.value.runs[0].status = 'CANCELLED'
  s.source.emit({ seq: 1, type: 'FOLLOW_UP' })
  await vue.nextTick()
  assert.equal(s.delivered.value.get('run-1')[0].prompt, '不要修改数据库')
  assert.equal(s.queuedMessages.value.length, 1)
  assert.equal(s.queuedMessages.value[0].status, 'PAUSED')
  assert.equal(app.calls.filter(c => c.body?.action === 'SEND').length, 0)
})

test('unsupported running inputs remain in the draft without silent attachment loss', async t => {
  const app = await runningApp(t)
  const s = app.state
  const before = app.calls.length
  s.prompt.value = '补充'
  s.draftAttachments.value = [{ key: 'a', id: 'uploaded', name: 'file.txt', preview: '', error: '' }]
  await s.send()
  assert.match(s.followUpProblem.value, /只能发送文字/)
  assert.equal(s.draftAttachments.value.length, 1)
  s.draftAttachments.value = []
  s.current.value.recoveryOf = 'old'
  await s.send()
  assert.match(s.followUpProblem.value, /任务结束后/)
  s.current.value.recoveryOf = null
  s.prompt.value = 'a'.repeat(4001)
  await s.submitFollowUp('QUEUE')
  assert.match(s.followUpProblem.value, /4000/)
  assert.equal(app.calls.length, before)
})

test('queue mutations use the displayed revision and a late response cannot undo a newer SSE update', async t => {
  let release, server = []
  const app = await runningApp(t, { mock: (path, body) => {
    if (path.endsWith('/follow-ups')) return server
    if (!path.endsWith('/follow-ups/q1')) return
    if (body.action === 'EDIT') return new Promise(resolve => { release = resolve })
    return server
  } })
  const s = app.state
  const item = { requestId: 'q1', runId: 'run-1', mode: 'QUEUE', status: 'PENDING', prompt: '测试', revision: 0 }
  server = [item]
  await s.loadFollowUps()
  const editing = s.changeFollowUp(item, 'EDIT', '先跑测试')
  server = [{ ...item, prompt: '已被另一窗口修改', revision: 2 }]
  s.source.emit({ seq: 1, type: 'FOLLOW_UP' })
  await vue.nextTick()
  release([{ ...item, prompt: '先跑测试', revision: 1 }])
  await editing
  assert.equal(s.queuedMessages.value[0].prompt, '已被另一窗口修改')
  for (const action of ['UP', 'DOWN', 'DELETE']) await s.changeFollowUp(server[0], action)
  await s.changeFollowUp(server[0], 'SEND')
  const sent = app.calls.filter(c => c.path.endsWith('/follow-ups/q1')).map(c => c.body)
  assert.deepEqual(sent.map(c => c.action), ['EDIT', 'UP', 'DOWN', 'DELETE'])
  assert.deepEqual(sent.map(c => c.revision), [0, 2, 2, 2])
  assert.equal(sent[0].prompt, '先跑测试')
  s.current.value.status = 'CANCELLED'
  await s.changeFollowUp({ ...server[0], status: 'PAUSED' }, 'SEND')
  assert.equal(app.calls.at(-1).body.action, 'SEND')
})

test('review notes append to a draft and verification or read-only recovery leaves it intact', async t => {
  const app = await runningApp(t, { mock: path => /\/(verify|resume)$/.test(path) ? { id: 'run-2' } : undefined })
  const s = app.state
  s.current.value.status = 'COMPLETED'
  s.prompt.value = '已有意见'
  s.addComment('README.md:2 修改文案')
  await s.continueRun('run-1', 'verify')
  assert.deepEqual(app.calls.find(c => c.path.endsWith('/run-1/verify')).body, {})
  s.snapshot.value.runs[0].status = 'INTERRUPTED'
  await s.continueRun('run-1', 'resume')
  assert.ok(app.calls.find(c => c.path.endsWith('/run-1/resume')).body.requestId)
  assert.equal(s.prompt.value, '已有意见\n\nREADME.md:2 修改文案')
})
