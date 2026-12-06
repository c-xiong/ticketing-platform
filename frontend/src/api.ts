// HTTP client. Backend errors are RFC 9457 ProblemDetail JSON.
//
// Token handling:
//  - The access token lives only in this module's memory (not localStorage), so injected
//    scripts cannot read it from storage. It is lost on page reload, which is fine:
//  - the refresh token sits in an HttpOnly cookie (invisible to JavaScript) that the browser
//    sends to /api/auth/* automatically; refresh() trades it for a new access token.

export interface EventSummary {
  id: number
  ownerId: number
  title: string
  description: string
  city: string
  startsAt: string
  capacity: number
  tags: string[]
  status: 'DRAFT' | 'PUBLISHED' | 'CANCELLED'
  version: number
  /** In cents (CHF); 0 = free */
  priceCents: number
}

/** "CHF 25.00" from 2500. */
export function money(cents: number, currency = 'CHF'): string {
  return `${currency} ${(cents / 100).toFixed(2)}`
}

/** An order for a paid event (ticket-service). */
export interface Order {
  id: number
  registrationId: number
  eventId: number
  eventTitle: string
  amountCents: number
  currency: string
  status: 'PENDING_PAYMENT' | 'CONFIRMED' | 'CANCELLED'
  cancelReason: string | null
  expiresAt: string
}

export interface Notification {
  id: number
  kind: string
  subject: string
  body: string
  createdAt: string
}

/** One page of keyset pagination: pass nextCursor back to get the following page. */
export interface TrendingEvent {
  event: EventSummary
  views: number           // views in the last 24 hours
}

/** Unique visitors are HyperLogLog estimates. */
export interface EventStats {
  eventId: number
  viewsToday: number
  uniqueVisitorsToday: number
  views: number
  uniqueVisitors: number
  days: number
}

export interface EventPage {
  items: EventSummary[]
  nextCursor: string | null
}

export interface EventFilters {
  city?: string
  tag?: string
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
  /** Machine-readable reason on some 409s: SOLD_OUT, ALREADY_REGISTERED, REGISTRATION_NOT_OPEN, BUSY */
  code?: string
}

export interface MyRegistration {
  id: number
  eventId: number
  title: string
  city: string
  startsAt: string
  eventStatus: 'DRAFT' | 'PUBLISHED' | 'CANCELLED'
  registeredAt: string
  /** PENDING_PAYMENT: seat held until the order is paid */
  status: 'PENDING_PAYMENT' | 'CONFIRMED'
  priceCents: number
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
  listEvents(filters: EventFilters, cursor?: string | null): Promise<EventPage> {
    const q = new URLSearchParams({ size: '10' })
    if (filters.city) q.set('city', filters.city)
    if (filters.tag) q.set('tag', filters.tag)
    if (cursor) q.set('cursor', cursor)
    return send(`/api/events?${q}`).then((r) => parse<EventPage>(r))
  },
  health: (service: Service) => send(`/health/${service}`).then((r) => parse<{ status: string }>(r)),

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

  createEvent: (event: { title: string; city: string; startsAt: string; capacity: number; tags: string[];
                         priceCents: number }) =>
    authed<EventSummary>('/api/events', { method: 'POST', body: JSON.stringify(event) }),

  myEvents: () => authed<EventSummary[]>('/api/events/mine'),
  // Reading an event page is what the trending ranking and the visitor counts are made of.
  event: (id: number) => authed<EventSummary>(`/api/events/${id}`),
  trending: (size = 5) => send(`/api/events/trending?size=${size}`).then((r) => parse<TrendingEvent[]>(r)),
  eventStats: (id: number) => authed<EventStats>(`/api/events/${id}/stats`),
  publish: (id: number) => authed<EventSummary>(`/api/events/${id}/publish`, { method: 'POST' }),
  cancel: (id: number) => authed<EventSummary>(`/api/events/${id}/cancel`, { method: 'POST' }),

  // 201: a Registration. 202 (asynchronous strategies): { status: 'PENDING' }, the row follows shortly.
  registerFor: (eventId: number) =>
    authed<{ status?: string }>(`/api/events/${eventId}/registrations`, { method: 'POST' }),
  myRegistrations: () => authed<MyRegistration[]>('/api/registrations/mine'),

  myOrders: () => authed<Order[]>('/api/orders/mine'),
  // Development stand-in for a checkout page: ticket-service plays the payment provider.
  pay: (orderId: number) => authed<{ outcome: string }>(`/api/orders/${orderId}/pay`, { method: 'POST' }),
  myNotifications: () => authed<Notification[]>('/api/notifications/mine'),
}

export type Service = 'user' | 'event' | 'ticket' | 'notification'
