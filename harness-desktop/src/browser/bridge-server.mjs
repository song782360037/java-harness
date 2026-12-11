// 本机回环 HTTP JSON-RPC Bridge（127.0.0.1:0 + 启动级一次性 Bearer Token）：
// 供 Java 后端（ElectronBrowserBackend）零新增依赖直接驱动 Electron 主进程内的 WebContentsView 与 CDP。

import { timingSafeEqual } from 'node:crypto'
import http from 'node:http'

const MAX_BODY_BYTES = 2 * 1024 * 1024

function tokenMatches(actual, expected) {
  if (typeof actual !== 'string' || typeof expected !== 'string' || !expected) return false
  const a = Buffer.from(actual, 'utf8')
  const b = Buffer.from(expected, 'utf8')
  if (a.length !== b.length) return false
  return timingSafeEqual(a, b)
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = []
    let total = 0
    req.on('data', chunk => {
      total += chunk.length
      if (total > MAX_BODY_BYTES) {
        reject(Object.assign(new Error('请求体过大'), { statusCode: 413 }))
        req.destroy()
        return
      }
      chunks.push(chunk)
    })
    req.on('end', () => {
      const raw = Buffer.concat(chunks).toString('utf8').trim()
      if (!raw) { resolve({}); return }
      try { resolve(JSON.parse(raw)) }
      catch { reject(Object.assign(new Error('无效的 JSON 请求体'), { statusCode: 400 })) }
    })
    req.on('error', reject)
  })
}

function writeJson(res, statusCode, payload) {
  if (res.writableEnded) return
  const body = JSON.stringify(payload)
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Length': Buffer.byteLength(body),
  })
  res.end(body)
}

export async function startBrowserBridgeServer({ manager, token }) {
  if (!manager || typeof manager.rpc !== 'function') throw new Error('BrowserBridgeServer 需要有效的 BrowserManager')
  if (!token) throw new Error('BrowserBridgeServer 需要一次性认证令牌')

  const server = http.createServer(async (req, res) => {
    const authHeader = String(req.headers.authorization || '')
    const provided = authHeader.startsWith('Bearer ') ? authHeader.slice(7).trim() : ''
    if (!tokenMatches(provided, token)) {
      writeJson(res, 401, { ok: false, code: 'UNAUTHORIZED', error: '无效的浏览器桥接令牌' })
      return
    }

    const url = new URL(req.url || '/', 'http://127.0.0.1')
    if (req.method === 'GET' && url.pathname === '/health') {
      writeJson(res, 200, { ok: true, state: manager.snapshot() })
      return
    }

    if (req.method === 'POST' && url.pathname === '/rpc') {
      const controller = new AbortController()
      res.on('close', () => {
        if (!res.writableEnded) controller.abort(new Error('客户端断开连接'))
      })
      try {
        const body = await readJsonBody(req)
        const method = String(body?.method || '').trim()
        if (!method) {
          writeJson(res, 400, { ok: false, code: 'INVALID_REQUEST', error: '缺少 method 字段' })
          return
        }
        const data = await manager.rpc(method, body.params || {}, { signal: controller.signal })
        writeJson(res, 200, { ok: true, data })
      } catch (error) {
        const status = Number(error?.statusCode) || (error?.code === 'USER_TOOK_OVER' ? 409 : 400)
        writeJson(res, status, {
          ok: false,
          code: error?.code || 'RPC_ERROR',
          error: error?.message || String(error),
        })
      }
      return
    }

    writeJson(res, 404, { ok: false, code: 'NOT_FOUND', error: '未知接口' })
  })

  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', () => {
      server.off('error', reject)
      resolve()
    })
  })

  const address = server.address()
  const port = typeof address === 'object' && address ? address.port : 0
  const baseUrl = `http://127.0.0.1:${port}`

  return {
    port,
    url: baseUrl,
    token,
    close() {
      return new Promise(resolve => server.close(() => resolve()))
    },
  }
}
