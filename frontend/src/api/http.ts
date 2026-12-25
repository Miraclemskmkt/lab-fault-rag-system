import axios from 'axios'

/**
 * 统一的请求实例。
 * 开发期 baseURL 走 Vite 代理（/api -> http://127.0.0.1:8080），
 * 生产期同域部署，同样用 /api 前缀。
 */
const http = axios.create({
  baseURL: '/api',
  timeout: 10000
})

http.interceptors.response.use(
  (response) => response.data,
  (error) => {
    console.error('[http] 请求失败:', error?.message)
    return Promise.reject(error)
  }
)

export default http
