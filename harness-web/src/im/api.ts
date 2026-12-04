import { api } from '../api'

export type ImPlatformId = 'WECHAT' | 'WECOM' | 'FEISHU' | 'TELEGRAM' | 'QQ_ONEBOT' | 'QQ_OFFICIAL'

export interface ImMetaOption {
  id: string
  label: string
}

export interface ImMeta {
  platforms: ImMetaOption[]
  events: ImMetaOption[]
}

export interface ImConnectionState {
  status: 'DISCONNECTED' | 'CONNECTING' | 'CONNECTED' | 'ERROR' | string
  detail: string
  connectedAt: string | null
  lastEventAt: string | null
}

export interface ImPairingRequest {
  id: string
  channelId: string
  code: string
  peerType: 'PRIVATE' | 'GROUP'
  peerId: string
  senderId: string
  senderName: string
  createdAt: string
  expiresAt: string
}

export interface ImChannelView {
  id: string
  name: string
  platform: ImPlatformId
  platformLabel: string
  enabled: boolean
  targetMode: 'BOT' | 'WORKSPACE'
  targetBotId: string
  targetWorkspaceId: string
  modelProfileId: string
  approvalMode: 'MANUAL' | 'SMART' | 'FULL_ACCESS'
  groupRequireMention: boolean
  allowRemoteApproval: boolean
  config: Record<string, string>
  secretsConfigured: Record<string, boolean>
  subscribedEvents: string[]
  revision: number
  createdAt: string
  updatedAt: string
  connection: ImConnectionState
  peerCount: number
  pendingPairings: ImPairingRequest[]
}

export interface ImChannelDraft {
  id?: string
  name: string
  platform: ImPlatformId
  enabled: boolean
  targetMode: 'BOT' | 'WORKSPACE'
  targetBotId: string
  targetWorkspaceId: string
  modelProfileId: string
  approvalMode: 'MANUAL' | 'SMART' | 'FULL_ACCESS'
  groupRequireMention: boolean
  allowRemoteApproval: boolean
  config: Record<string, string>
  secrets: Record<string, string>
  subscribedEvents: string[]
  revision: number
}

export interface ImPeer {
  id: string
  channelId: string
  peerType: 'PRIVATE' | 'GROUP'
  peerId: string
  senderId: string
  displayName: string
  pushEnabled: boolean
  activeBotId: string
  createdAt: string
  lastSeenAt: string
}

export interface ImDeliveryLog {
  id: string
  channelId: string
  direction: 'INBOUND' | 'OUTBOUND'
  eventKind: string
  peerId: string
  status: 'SUCCESS' | 'FAILED'
  summary: string
  detail: string
  createdAt: string
}

export interface WeChatQrStart {
  sessionId: string
  qrcodeImgContent: string
}

export interface WeChatQrPoll {
  status: 'wait' | 'scaned' | 'confirmed' | 'expired' | string
  detail: string
  ilinkUserId: string
  bound: boolean
}

export const imApi = {
  meta: () => api<ImMeta>('/im/meta'),
  listChannels: () => api<ImChannelView[]>('/im/channels'),
  getChannel: (id: string) => api<ImChannelView>(`/im/channels/${encodeURIComponent(id)}`),
  createChannel: (draft: ImChannelDraft) => api<ImChannelView>('/im/channels', draft),
  updateChannel: (id: string, draft: ImChannelDraft) => api<ImChannelView>(`/im/channels/${encodeURIComponent(id)}`, draft),
  toggleChannel: (id: string, enabled: boolean) =>
    api<ImChannelView>(`/im/channels/${encodeURIComponent(id)}/toggle`, { enabled }),
  deleteChannel: (id: string) => api<{ deleted: boolean }>(`/im/channels/${encodeURIComponent(id)}/delete`, {}),
  testChannel: (id: string, body: { peerId?: string; text?: string } = {}) =>
    api<{ sent: number; total: number; errors: string[] }>(`/im/channels/${encodeURIComponent(id)}/test`, body),
  startWeChatQr: (id: string) => api<WeChatQrStart>(`/im/channels/${encodeURIComponent(id)}/wechat/qr`, {}),
  pollWeChatQr: (id: string, sessionId: string) =>
    api<WeChatQrPoll>(`/im/channels/${encodeURIComponent(id)}/wechat/qr/${encodeURIComponent(sessionId)}`),
  listPeers: (id: string) => api<ImPeer[]>(`/im/channels/${encodeURIComponent(id)}/peers`),
  addPeer: (id: string, body: { peerType: 'PRIVATE' | 'GROUP'; peerId: string; displayName: string; pushEnabled: boolean }) =>
    api<ImPeer>(`/im/channels/${encodeURIComponent(id)}/peers`, body),
  togglePeer: (id: string, peerRowId: string, enabled: boolean) =>
    api<{ pushEnabled: boolean }>(`/im/channels/${encodeURIComponent(id)}/peers/${encodeURIComponent(peerRowId)}/toggle`, { enabled }),
  deletePeer: (id: string, peerRowId: string) =>
    api<{ deleted: boolean }>(`/im/channels/${encodeURIComponent(id)}/peers/${encodeURIComponent(peerRowId)}/delete`, {}),
  confirmPair: (id: string, body: { code: string; displayName?: string }) =>
    api<ImPeer>(`/im/channels/${encodeURIComponent(id)}/pair/confirm`, body),
  listDeliveries: (id: string, limit = 30) =>
    api<ImDeliveryLog[]>(`/im/channels/${encodeURIComponent(id)}/deliveries?limit=${limit}`),
}
