import { useMutation } from '@tanstack/react-query'
import { downloadErrorMessage, downloadFile } from '../../api/download'

interface DownloadItem {
  title: string
  description: string
  path: (memberId: string) => string
  memberLabel?: string
  period?: boolean
  params?: Record<string, string>
}

const ITEMS: DownloadItem[] = [
  {
    title: 'ver3 판정 기록',
    description: '새 심박 판정 서버(ver3)가 남긴 기록 전체입니다. 모든 회원의 처음부터 지금까지가 담깁니다. (zip)',
    path: () => '/admin/stage0-records',
  },
  {
    title: '센서 원값',
    description: '한 회원의 심박, 움직임, 위치, 기기 상태 기록입니다. 한 번에 최대 90분입니다. (zip)',
    path: (memberId) => `/admin/members/${memberId}/sensor-exports`,
    memberLabel: '회원 ID',
    period: true,
    // 서버 기본값은 앞뒤 10분을 덧붙인다. 화면에 적은 구간만 받도록 0으로 보낸다.
    params: { padMinutes: '0' },
  },
  {
    title: '알림 기록',
    description: '서버가 심박이나 넘어짐 이상을 감지해 보낸 알림과 어르신 응답입니다. 최대 31일입니다. (CSV)',
    path: () => '/admin/alert-records',
    period: true,
  },
  {
    title: '보호자 대응 기록',
    description: '같은 기간의 알림에 보호자가 확인, 메시지, 전화로 대응한 기록입니다. 최대 31일입니다. (CSV)',
    path: () => '/admin/alert-records/guardian-responses',
    period: true,
  },
  {
    title: '위치 열람 기록',
    description: '어르신의 위치를 누가 언제 봤는지입니다. 보호자 이름이 들어 있으니 본인 확인 뒤 전달하세요. 최대 1년입니다. (CSV)',
    path: (memberId) => `/admin/members/${memberId}/location-access-exports`,
    memberLabel: '어르신 회원 ID',
    period: true,
  },
]

const INPUT_STYLE =
  'mt-1 block border border-gray-300 rounded-md px-3 py-2 text-sm focus:outline-none focus:ring-2 focus:ring-indigo-500'

function DownloadCard({ item }: { item: DownloadItem }) {
  const { mutate, data: fileName, error, isPending } = useMutation({
    mutationFn: async (form: FormData) => {
      const params: Record<string, string> = { ...item.params }
      if (item.period) {
        params.from = String(form.get('from'))
        params.to = String(form.get('to'))
      }
      try {
        return await downloadFile(item.path(String(form.get('memberId'))), params)
      } catch (e) {
        throw new Error(await downloadErrorMessage(e), { cause: e })
      }
    },
  })

  const handleSubmit = (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault()
    mutate(new FormData(e.currentTarget))
  }

  return (
    <form onSubmit={handleSubmit} className="bg-white border border-gray-200 rounded-xl shadow-sm p-5">
      <h2 className="font-semibold text-gray-800">{item.title}</h2>
      <p className="text-sm text-gray-500 mt-1">{item.description}</p>

      <div className="flex flex-wrap items-end gap-3 mt-4">
        {item.memberLabel && (
          <label className="text-xs text-gray-500">
            {item.memberLabel}
            <input name="memberId" type="number" min={1} required className={`${INPUT_STYLE} w-32`} />
          </label>
        )}
        {item.period && (
          <>
            <label className="text-xs text-gray-500">
              시작 (한국 시간)
              <input name="from" type="datetime-local" required className={INPUT_STYLE} />
            </label>
            <label className="text-xs text-gray-500">
              끝 (한국 시간)
              <input name="to" type="datetime-local" required className={INPUT_STYLE} />
            </label>
          </>
        )}
        <button
          type="submit"
          disabled={isPending}
          className="bg-indigo-600 text-white px-4 py-2 rounded-md text-sm font-medium hover:bg-indigo-700 disabled:opacity-40 disabled:cursor-not-allowed transition-colors"
        >
          {isPending ? '준비 중...' : '내려받기'}
        </button>
      </div>

      <div aria-live="polite" className="text-xs">
        {fileName && <p className="mt-3 text-green-700">{fileName} 파일을 내려받았습니다.</p>}
        {error && <p className="mt-3 text-red-500">{error.message}</p>}
      </div>
    </form>
  )
}

export default function DownloadsPage() {
  return (
    <div className="max-w-3xl">
      <h1 className="text-2xl font-bold text-gray-800">자료 내려받기</h1>
      <p className="text-sm text-gray-500 mt-1 mb-6">
        회원 번호와 건강, 위치 자료가 들어 있어 개인정보로 다뤄야 합니다. 누가 받았는지 관리자 접속기록에 남습니다.
      </p>
      <div className="space-y-4">
        {ITEMS.map((item) => (
          <DownloadCard key={item.title} item={item} />
        ))}
      </div>
    </div>
  )
}
