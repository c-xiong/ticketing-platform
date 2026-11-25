// Thin fetch wrapper. Backend errors are RFC 9457 ProblemDetail JSON.

export interface EventSummary {
  id: number
  title: string
  city: string
  startsAt: string
  capacity: number
  status: string
}

export interface ProblemDetail {
  type?: string
  title?: string
  status?: number
  detail?: string
}

export class ApiError extends Error {
  readonly status: number
  readonly problem?: ProblemDetail

  constructor(status: number, problem?: ProblemDetail) {
    super(problem?.detail ?? problem?.title ?? `HTTP ${status}`)
    this.status = status
    this.problem = problem
  }
}

async function getJson<T>(path: string): Promise<T> {
  const res = await fetch(path, { headers: { Accept: 'application/json' } })
  if (!res.ok) {
    const isProblem = res.headers.get('content-type')?.includes('application/problem+json')
    throw new ApiError(res.status, isProblem ? await res.json() : undefined)
  }
  return res.json() as Promise<T>
}

export const api = {
  listEvents: () => getJson<EventSummary[]>('/api/events'),
  health: (service: 'user' | 'event') => getJson<{ status: string }>(`/health/${service}`),
}
