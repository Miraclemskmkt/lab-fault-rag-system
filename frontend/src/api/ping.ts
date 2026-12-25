import http from './http'

export interface PingResult {
  status: string
  service: string
  time: string
}

/** 连通性探测：调用后端 /api/ping */
export function getPing(): Promise<PingResult> {
  return http.get<never, PingResult>('/ping')
}
