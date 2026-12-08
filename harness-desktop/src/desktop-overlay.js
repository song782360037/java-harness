(() => {
  const bridge = window.harnessDesktopOverlay
  const root = document.documentElement
  const statusNode = document.getElementById('status-text')
  const shortcutNode = document.getElementById('shortcut-badge')
  const stopButton = document.getElementById('stop-btn')

  /** 仅通过 textContent 与属性更新 DOM，不注入原始 HTML。 */
  function render(state) {
    if (!state || typeof state !== 'object') return
    const phase = typeof state.phase === 'string' ? state.phase : 'hidden'
    root.dataset.phase = phase

    if (statusNode) {
      const text = typeof state.message === 'string' && state.message.trim()
        ? state.message.trim()
        : 'AI 正在操控 本机桌面'
      statusNode.textContent = text
      const detail = [state.targetApp, state.targetWindowTitle].filter(Boolean).join(' — ')
      statusNode.title = detail || text
    }

    if (shortcutNode) {
      const label = state.shortcutRegistered && typeof state.shortcutLabel === 'string'
        ? state.shortcutLabel.trim()
        : ''
      if (label && phase !== 'stopped') {
        shortcutNode.textContent = label
        shortcutNode.hidden = false
      } else {
        shortcutNode.textContent = ''
        shortcutNode.hidden = true
      }
    }

    if (stopButton) {
      if (phase === 'stopped') {
        stopButton.hidden = true
        stopButton.disabled = true
      } else {
        stopButton.hidden = false
        stopButton.disabled = phase === 'stopping'
        stopButton.textContent = phase === 'stopping' ? '急停中…' : '急停接管'
      }
    }
  }

  if (stopButton) {
    stopButton.addEventListener('click', () => {
      if (stopButton.disabled || !bridge?.triggerEmergencyStop) return
      stopButton.disabled = true
      stopButton.textContent = '急停中…'
      void bridge.triggerEmergencyStop().catch(() => {
        stopButton.disabled = false
        stopButton.textContent = '急停接管'
      })
    })
  }

  if (bridge?.onState) {
    bridge.onState(render)
  }
  if (bridge?.getState) {
    void bridge.getState().then(render).catch(() => {})
  }
})()
