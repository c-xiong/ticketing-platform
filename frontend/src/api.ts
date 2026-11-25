// HTTP client. Backend errors are RFC 9457 ProblemDetail JSON.
//
// Token handling:
//  - The access token lives only in this module's memory (not localStorage), so injected
//    scripts cannot read it from storage. It is lost on page reload, which is fine:
//  - the refresh token sits in an HttpOnly cookie (invisible to JavaScript) that the browser
//    sends to /api/auth/* automatically; refresh() trades it for a new access token.

export interface EventSummary {
  id: number
  title: string
  city: string
  startsAt: string
  capacity: number
  status: string
}

export interface CurrentUser {
  id: number
  email: string
  role: 'USER' | 'ORGANIZER'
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

let accessToken: string | null = null
let refreshInFlight: Promise<boolean> | null = null

async function send(path: string, init: RequestInit = {}, withAuth = false): Promise<Response> {
  const headers = new Headers(init.headers)
  headers.set('Accept', 'application/json')
  if (init.body) headers.set('Content-Type', 'application/json')
  if (withAuth && accessToken) headers.set('Authorization', `Bearer ${accessToken}`)
  return fetch(path, { ...init, headers, credentials: 'same-origin' })
}

async function parse<T>(res: Response): Promise<T> {
  if (!res.ok) {
    const isProblem = res.headers.get('content-type')?.includes('application/problem+json')
    throw new ApiError(res.status, isProblem ? await res.json() : undefined)
  }
  return (res.status === 204 ? undefined : await res.json()) as T
}

/**
 * Calls a protected endpoint. On 401 (access token expired) it refreshes once and retries.
 * Concurrent 401s share one refresh: refresh tokens rotate, so two parallel refreshes with the
 * same cookie would look like token reuse and end the session.
 */
async function authed<T>(path: string, init: RequestInit = {}): Promise<T> {
  let res = await send(path, init, true)
  if (res.status === 401 && (await refresh())) {
    res = await send(path, init, true)
  }
  return parse<T>(res)
}

/** Uses the refresh cookie to get a new access token. Returns false when there is no valid session. */
export function refresh(): Promise<boolean> {
  refreshInFlight ??= send('/api/auth/refresh', { method: 'POST' })
    .then(async (res) => {
      accessToken = res.ok ? (await res.json()).accessToken : null
      return res.ok
    })
    .finally(() => { refreshInFlight = null })
  return refreshInFlight
}

export const api = {
  listEvents: () => send('/api/events').then((r) => parse<EventSummary[]>(r)),
  health: (service: 'user' | 'event') => send(`/health/${service}`).then((r) => parse<{ status: string }>(r)),

  async register(email: string, password: string): Promise<void> {
    await parse(await send('/api/auth/register', { method: 'POST', body: JSON.stringify({ email, password }) }))
  },

  async login(email: string, password: string): Promise<void> {
    const body = await parse<{ accessToken: string }>(
      await send('/api/auth/login', { method: 'POST', body: JSON.stringify({ email, password }) }))
    accessToken = body.accessToken
  },

  async logout(): Promise<void> {
    await send('/api/auth/logout', { method: 'POST' })
    accessToken = null
  },

  me: () => authed<CurrentUser>('/api/users/me'),

  createEvent: (event: { title: string; city: string; startsAt: string; capacity: number }) =>
    authed<EventSummary>('/api/events', { method: 'POST', body: JSON.stringify(event) }),
}
