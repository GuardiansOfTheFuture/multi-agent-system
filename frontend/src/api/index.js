import axios from 'axios'

const request = axios.create({
  baseURL: '/api',
  timeout: 300000
})

// 请求拦截器：自动带 Token
request.interceptors.request.use(config => {
  const token = localStorage.getItem('paperai_token')
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

// 响应拦截器
request.interceptors.response.use(
  response => {
    const res = response.data
    if (res.code !== 200 && res.code !== 0) {
      if (res.code === 401) {
        localStorage.removeItem('paperai_token')
        localStorage.removeItem('paperai_user')
        window.location.href = '/login'
      }
      // 提取友好错误消息
      const friendlyMsg = extractErrorMessage(res)
      return Promise.reject(new Error(friendlyMsg))
    }
    return res
  },
  error => {
    console.error('Request Error:', error.message)
    // 网络错误或 HTTP 错误
    let userMsg = '网络请求失败，请检查网络连接'
    if (error.response) {
      const res = error.response.data
      if (res && res.message) {
        userMsg = res.message
      } else if (error.response.status === 404) {
        userMsg = '请求的资源不存在'
      } else if (error.response.status === 500) {
        userMsg = '服务器内部错误，请稍后重试'
      } else if (error.response.status >= 400) {
        userMsg = '请求失败 (' + error.response.status + ')'
      }
    } else if (error.code === 'ECONNABORTED') {
      userMsg = '请求超时，AI 服务响应较慢，请稍后重试'
    }
    return Promise.reject(new Error(userMsg))
  }
)

/**
 * 从后端返回的 Result 对象中提取对用户友好的错误消息
 */
function extractErrorMessage(res) {
  if (!res) return '未知错误'
  let msg = res.message || '请求失败'

  // 去掉 HTTP 状态码前缀（如 "400 - "）
  msg = msg.replace(/^\d{3}\s*-?\s*/, '').trim()

  // 尝试解析 DashScope JSON 格式的错误
  const dashScopeMatch = msg.match(/"code"\s*:\s*"([^"]+)"\s*,\s*"message"\s*:\s*"([^"]+)"/
  )
  if (dashScopeMatch) {
    const dCode = dashScopeMatch[1]
    const dMsg = dashScopeMatch[2]
    if (dCode === 'InvalidParameter') {
      return 'AI 模型参数错误，请检查模型名称和配置'
    }
    if (dCode === 'InvalidApiKey') {
      return 'AI 服务密钥无效，请联系管理员'
    }
    return 'AI 服务错误：' + dMsg
  }

  // 截断过长的错误消息
  if (msg.length > 150) {
    msg = msg.substring(0, 150) + '...'
  }
  return msg
}

// ===== 认证 =====
export function login(data) { return request.post('/auth/login', data) }
export function register(data) { return request.post('/auth/register', data) }
export function getProfile() { return request.get('/user/me') }

// ===== 论文 =====
export function createPaper(data) { return request.post('/paper/create', data) }
export function startWriting(paperId, data) { return request.post(`/paper/write/${paperId}`, data) }
export function getWriteCheckpoint(id) { return request.get(`/paper/write/${id}/checkpoint`) }
export function resumeWriting(id) { return request.post(`/paper/write/${id}/resume`) }
export function stopWriting(paperId) { return request.post(`/paper/write/${paperId}/stop`) }
export function writePaper(data) { return request.post('/paper/write', data) }
export function doResearch(data) { return request.post('/paper/research', data) }
export function getPaperList(page = 1, size = 10) { return request.get('/paper/list', { params: { page, size } }) }
export function getPaperDetail(id) { return request.get(`/paper/${id}`) }
export function getPaperTasks(id) { return request.get(`/paper/${id}/tasks`) }
export function deletePaper(id) { return request.delete(`/paper/${id}`) }
export function getAgentList() { return request.get('/agent/list') }
export function chatWithAgent(agentName, topic, message, model) {
  return request.post(`/agent/${agentName}/chat`, null, { params: { topic, message, model } })
}
export function listCustomAgents() { return request.get('/agent/custom') }
export function createCustomAgent(data) { return request.post('/agent/custom', data) }
export function updateCustomAgent(id, data) { return request.put(`/agent/custom/${id}`, data) }
export function deleteCustomAgent(id) { return request.delete(`/agent/custom/${id}`) }
export function getAgentModels() { return request.get('/agent/models') }

// ===== 对话 =====
export function getConversationList() { return request.get('/chat/list') }
export function createConversation(title) { return request.post('/chat/create', { title }) }
export function getConversationMessages(convId) { return request.get(`/chat/${convId}/messages`) }
export function sendChatMessage(convId, message, thinking = false) {
  return request.post(`/chat/${convId}/send`, { message, thinking })
}
export function deleteConversation(convId) { return request.delete(`/chat/${convId}`) }

/**
 * 流式发送消息 — SSE
 * @param {number} convId
 * @param {string} message
 * @param {boolean} thinking
 * @param {object} callbacks - { onThink, onTasklist, onTaskUpdate, onThinking, onToken, onDoc, onDone, onError }
 * @returns {function} abort - 调用可中断请求
 */
export function sendChatMessageStream(convId, message, thinking, callbacks) {
  const { onThink, onTasklist, onTaskUpdate, onThinking, onToken, onDoc, onDone, onError } = callbacks
  const token = localStorage.getItem('paperai_token') || ''
  const controller = new AbortController()

  fetch(`/api/chat/${convId}/stream`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Authorization': `Bearer ${token}`,
    },
    body: JSON.stringify({ message, thinking }),
    signal: controller.signal,
  }).then(async response => {
    if (!response.ok) {
      const text = await response.text()
      onError?.(new Error(text || `HTTP ${response.status}`))
      return
    }
    const reader = response.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''

    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })

      // 解析 SSE 事件
      const lines = buffer.split('\n')
      buffer = lines.pop() || ''  // 最后一个不完整行放回 buffer

      let eventType = ''
      for (const line of lines) {
        if (line.startsWith('event: ')) {
          eventType = line.slice(7).trim()
        } else if (line.startsWith('data: ')) {
          const jsonStr = line.slice(6)
          try {
            const data = JSON.parse(jsonStr)
            if (eventType === 'think') onThink?.(data.round, data.content, data.streaming)
            else if (eventType === 'tasklist') onTasklist?.(data.tasks)
            else if (eventType === 'task_update') onTaskUpdate?.(data.index, data.status, data.summary)
            else if (eventType === 'thinking') onThinking?.(data.content)
            else if (eventType === 'token') onToken?.(data.content)
            else if (eventType === 'doc') onDoc?.(data.content)
            else if (eventType === 'done') onDone?.(data)
            else if (eventType === 'error') onError?.(new Error(data.error || '未知错误'))
          } catch (e) {
            // 忽略解析失败
          }
          eventType = ''
        }
      }
    }
  }).catch(err => {
    if (err.name !== 'AbortError') onError?.(err)
  })

  return () => controller.abort()
}

/**
 * 流式改写选中文本 — SSE
 * @param {number} convId
 * @param {string} selectedText
 * @param {string} instruction
 * @param {object} callbacks - { onToken, onDone, onError }
 * @returns {function} abort
 */
export function sendRewriteStream(convId, selectedText, instruction, callbacks) {
  const { onToken, onDone, onError } = callbacks
  const token = localStorage.getItem('paperai_token') || ''
  const controller = new AbortController()

  fetch(`/api/chat/${convId}/rewrite`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Authorization': `Bearer ${token}`,
    },
    body: JSON.stringify({ selectedText, instruction }),
    signal: controller.signal,
  }).then(async response => {
    if (!response.ok) {
      onError?.(new Error(`HTTP ${response.status}`))
      return
    }
    const reader = response.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''

    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })

      const lines = buffer.split('\n')
      buffer = lines.pop() || ''

      let eventType = ''
      for (const line of lines) {
        if (line.startsWith('event: ')) {
          eventType = line.slice(7).trim()
        } else if (line.startsWith('data: ')) {
          try {
            const data = JSON.parse(line.slice(6))
            if (eventType === 'token') onToken?.(data.content)
            else if (eventType === 'done') onDone?.(data.content)
            else if (eventType === 'error') onError?.(new Error(data.error || '未知错误'))
          } catch (e) { /* ignore */ }
          eventType = ''
        }
      }
    }
  }).catch(err => {
    if (err.name !== 'AbortError') onError?.(err)
  })

  return () => controller.abort()
}

/**
 * Agent 审阅文档 — SSE
 * @param {number} convId
 * @param {string} agentRole - SUPERVISOR / REVIEWER / POLISHER / RESEARCHER
 * @param {object} callbacks - { onStart, onToken, onDone, onError }
 * @returns {function} abort
 */
export function sendAgentReviewStream(convId, agentRole, callbacks) {
  const { onStart, onToken, onDone, onError } = callbacks
  const token = localStorage.getItem('paperai_token') || ''
  const controller = new AbortController()

  fetch(`/api/chat/${convId}/agent-review`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Authorization': `Bearer ${token}`,
    },
    body: JSON.stringify({ agentRole }),
    signal: controller.signal,
  }).then(async response => {
    if (!response.ok) {
      onError?.(new Error(`HTTP ${response.status}`))
      return
    }
    const reader = response.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''

    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })

      const lines = buffer.split('\n')
      buffer = lines.pop() || ''

      let eventType = ''
      for (const line of lines) {
        if (line.startsWith('event: ')) {
          eventType = line.slice(7).trim()
        } else if (line.startsWith('data: ')) {
          try {
            const data = JSON.parse(line.slice(6))
            if (eventType === 'start') onStart?.(data.agentName, data.agentRole)
            else if (eventType === 'token') onToken?.(data.content)
            else if (eventType === 'done') onDone?.(data.content)
            else if (eventType === 'error') onError?.(new Error(data.error || '未知错误'))
          } catch (e) { /* ignore */ }
          eventType = ''
        }
      }
    }
  }).catch(err => {
    if (err.name !== 'AbortError') onError?.(err)
  })

  return () => controller.abort()
}

export function healthCheck() { return request.get('/paper/health') }

// ===== 流程管理 =====
export function getFlowList() { return request.get('/flow/list') }  // 兼容旧调用
export function listFlows() { return request.get('/flow/list') }
export function getFlow(id) { return request.get(`/flow/${id}`) }
export function createFlow(data) { return request.post('/flow', data) }
export function updateFlow(id, data) { return request.put(`/flow/${id}`, data) }
export function deleteFlow(id) { return request.delete(`/flow/${id}`) }
export function duplicateFlow(id) { return request.post(`/flow/${id}/duplicate`) }

// ===== 知识图谱 =====
export function listKg(params)          { return request.get('/kg', { params }) }
export function getKg(id)              { return request.get(`/kg/${id}`) }
export function createKg(data)         { return request.post('/kg', data) }
export function updateKg(id, data)     { return request.put(`/kg/${id}`, data) }
export function deleteKg(id)           { return request.delete(`/kg/${id}`) }
export function duplicateKg(id)        { return request.post(`/kg/${id}/duplicate`) }
export function extractKg(data)        { return request.post('/kg/extract', data) }
export function extractKgFromFile(file) {
  const formData = new FormData()
  formData.append('file', file)
  const token = localStorage.getItem('paperai_token')
  return fetch('/api/kg/extract-file', {
    method: 'POST',
    headers: token ? { Authorization: `Bearer ${token}` } : {},
    body: formData
  }).then(r => r.json())
}

// ===== 论文导出 =====
export async function exportPaper(paperId, format, versionNo, title) {
  let url = `/api/paper/${paperId}/export?format=${format}`
  if (versionNo) url += `&versionNo=${versionNo}`
  const token = localStorage.getItem('paperai_token')
  const resp = await fetch(url, {
    headers: token ? { Authorization: `Bearer ${token}` } : {}
  })
  if (!resp.ok) {
    const err = await resp.text()
    throw new Error(err || '导出失败')
  }
  // 优先用传入的论文标题，兜底从 header 解析
  let filename = title ? title.replace(/[\\/:*?\"<>|]/g, '_') + '.' + format : `paper.${format}`
  const blob = await resp.blob()
  const downloadUrl = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = downloadUrl
  a.download = filename
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(downloadUrl)
}

// ===== 参考文献管理 =====
export function listReferences(paperId) { return request.get(`/paper/${paperId}/references`) }
export function addReference(paperId, data) { return request.post(`/paper/${paperId}/references`, data) }
export function updateReference(paperId, refId, data) { return request.put(`/paper/${paperId}/references/${refId}`, data) }
export function deleteReference(paperId, refId) { return request.delete(`/paper/${paperId}/references/${refId}`) }
export function importBibtex(paperId, bibtex) { return request.post(`/paper/${paperId}/references/import-bibtex`, { bibtex }) }
export function extractReferences(paperId) { return request.post(`/paper/${paperId}/references/extract`) }

// ===== 版本管理 =====
export function getPaperVersions(paperId) { return request.get(`/paper/${paperId}/versions`) }
export function getPaperVersion(paperId, versionNo) { return request.get(`/paper/${paperId}/versions/${versionNo}`) }
export function getLatestVersion(paperId) { return request.get(`/paper/${paperId}/versions/latest`) }

// ===== 手动编辑 & Agent 修改 =====
export function updatePaperContent(paperId, versionNo, content) {
  return request.put(`/paper/${paperId}/content`, { versionNo, content })
}
export function agentEditPaper(paperId, selectedText, instruction, fullText, reviewComments) {
  return request.post(`/paper/${paperId}/agent-edit`, { selectedText, instruction, fullText, reviewComments })
}
export function savePaperVersion(paperId, content, summary, editType = 'MANUAL', changeSummary = '') {
  return request.post(`/paper/${paperId}/versions`, { content, summary, editType, changeSummary })
}

export default request
