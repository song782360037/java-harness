const { contextBridge, ipcRenderer } = require('electron')

// 悬浮状态窗仅允许读取自身控制状态与触发急停，不暴露其他主进程能力。
contextBridge.exposeInMainWorld('harnessDesktopOverlay', {
  getState: () => ipcRenderer.invoke('desktopControl:overlay:state'),
  triggerEmergencyStop: () => ipcRenderer.invoke('desktopControl:overlay:emergencyStop'),
  onState: listener => {
    const handler = (_event, state) => listener(state)
    ipcRenderer.on('desktopControl:overlayState', handler)
    return () => ipcRenderer.removeListener('desktopControl:overlayState', handler)
  },
})
