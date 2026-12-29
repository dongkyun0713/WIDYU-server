import axios from 'axios'
import client from './client'

/** 파일을 받아 브라우저의 내려받기로 넘기고 파일 이름을 돌려준다. 이름은 서버가 정한 것을 쓴다. */
export async function downloadFile(url: string, params: Record<string, string>): Promise<string> {
  const { data, headers } = await client.get<Blob>(url, { params, responseType: 'blob' })
  const disposition = String(headers['content-disposition'] ?? '')
  const fileName = /filename="([^"]+)"/.exec(disposition)?.[1] ?? 'download'

  const objectUrl = URL.createObjectURL(data)
  const link = document.createElement('a')
  link.href = objectUrl
  link.download = fileName
  link.click()
  // 바로 해제하면 브라우저가 파일을 읽기 전에 주소가 사라질 수 있다.
  setTimeout(() => URL.revokeObjectURL(objectUrl), 60_000)
  return fileName
}

/** 파일로 요청하면 오류 본문도 Blob으로 온다. 서버가 준 문구를 꺼낸다. */
export async function downloadErrorMessage(error: unknown): Promise<string> {
  if (axios.isAxiosError(error) && error.response?.data instanceof Blob) {
    try {
      const { message } = JSON.parse(await error.response.data.text())
      if (message) return message
    } catch {
      // JSON이 아닌 응답(프록시 오류 화면 등)은 아래 기본 문구를 쓴다.
    }
  }
  return '내려받지 못했습니다. 잠시 후 다시 시도해주세요.'
}
