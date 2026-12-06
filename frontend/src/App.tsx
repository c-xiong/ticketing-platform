import { useCallback, useEffect, useState, type FormEvent } from 'react'
import { api, ApiError, money, refresh, type CurrentUser, type EventFilters, type EventSummary, type MyRegistration,
  type Notification, type Order, type Service, type TrendingEvent } from './api'
import AuthPanel from './AuthPanel'
import CreateEventForm from './CreateEventForm'
import MyEvents from './MyEvents'
import MyRegistrations from './MyRegistrations'
import './App.css'

type Health = 'UP' | 'DOWN' | '...'

/** What to show after clicking Register, by the backend's 409 code. */
const registerMessages: Record<string, string> = {
  SOLD_OUT: 'Sold out',
  ALREADY_REGISTERED: 'You are already registered',
  REGISTRATION_NOT_OPEN: 'Registration is closed',
  BUSY: 'Very busy right now, please try again',
}

function useHealth(service: Service): Health {
  const [status, setStatus] = useState<Health>('...')
  useEffect(() => {
    api.health(service)
      .then((h) => setStatus(h.status === 'UP' ? 'UP' : 'DOWN'))
      .catch(() => setStatus('DOWN'))
  }, [service])
  return status
}

export default function App() {
  const userHealth = useHealth('user')
  const eventHealth = useHealth('event')
  const ticketHealth = useHealth('ticket')
  const notificationHealth = useHealth('notification')
  const [orders, setOrders] = useState<Order[]>([])
  const [notifications, setNotifications] = useState<Notification[]>([])
  const [user, setUser] = useState<CurrentUser | null>(null)
  const [events, setEvents] = useState<EventSummary[]>([])
  const [nextCursor, setNextCursor] = useState<string | null>(null)
  const [filters, setFilters] = useState<EventFilters>({})
  const [mine, setMine] = useState<EventSummary[]>([])
  const [registrations, setRegistrations] = useState<MyRegistration[]>([])
  const [registerStatus, setRegisterStatus] = useState<Record<number, string>>({})   // eventId -> message
  const [error, setError] = useState<string | null>(null)
  const [trending, setTrending] = useState<TrendingEvent[]>([])
  const [opened, setOpened] = useState<EventSummary | null>(null)

  const loadUser = useCallback(() => {
    api.me().then(setUser).catch(() => setUser(null))
  }, [])

  /** First page for the current filters; "Load more" appends the next pages via the cursor. */
  const loadEvents = useCallback((f: EventFilters) => {
    api.listEvents(f)
      .then((page) => { setError(null); setEvents(page.items); setNextCursor(page.nextCursor) })
      .catch((e: Error) => setError(e.message))
  }, [])

  const loadMore = () => {
    api.listEvents(filters, nextCursor)
      .then((page) => { setEvents((prev) => [...prev, ...page.items]); setNextCursor(page.nextCursor) })
      .catch((e: Error) => setError(e.message))
  }

  const loadMine = useCallback(() => {
    api.myEvents().then(setMine).catch(() => setMine([]))
  }, [])

  const loadTrending = useCallback(() => {
    api.trending().then(setTrending).catch(() => setTrending([]))
  }, [])

  /** Opening an event reads its page, which is what counts as a view. */
  async function openEvent(id: number) {
    try {
      const e = await api.event(id)
      setOpened(e)
      loadTrending()   // the server reuses a ranking for 30 s, so a new view may not show at once
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err))
    }
  }

  // On page load the in-memory access token is gone; the refresh cookie restores the session.
  useEffect(() => {
    refresh().then((ok) => { if (ok) loadUser() })
    loadEvents({})
    loadTrending()
  }, [loadUser, loadEvents, loadTrending])

  /** Registrations (event-service), orders (ticket-service) and notifications: each is eventually
   *  consistent with the others, so they are simply reloaded together. */
  const loadRegistrations = useCallback(() => {
    api.myRegistrations().then(setRegistrations).catch(() => setRegistrations([]))
    api.myOrders().then(setOrders).catch(() => setOrders([]))
    api.myNotifications().then(setNotifications).catch(() => setNotifications([]))
  }, [])

  async function pay(orderId: number) {
    try {
      const result = await api.pay(orderId)
      setError(result.outcome === 'CONFIRMED' ? null : `Payment: ${result.outcome}`)
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err))
    }
    // The registration turns CONFIRMED once event-service has read TicketConfirmed from Kafka.
    loadRegistrations()
    setTimeout(loadRegistrations, 1500)
  }

  // MyEvents is only rendered for organizers, so there is nothing to clear when someone else logs in.
  useEffect(() => {
    if (user?.role === 'ORGANIZER') loadMine()
  }, [user, loadMine])

  // Like MyEvents: only rendered while signed in, so a logout needs no clearing here.
  useEffect(() => {
    if (user) loadRegistrations()
  }, [user, loadRegistrations])

  /** Login or logout: the per-event messages belonged to the previous user. */
  const onAuthChange = () => { setRegisterStatus({}); loadUser() }

  async function registerFor(eventId: number) {
    try {
      const result = await api.registerFor(eventId)
      if (result?.status === 'PENDING') {
        // Seat held in Redis; a consumer writes the registration in the background.
        setRegisterStatus((s) => ({ ...s, [eventId]: 'Seat reserved ✓ (confirming…)' }))
        setTimeout(loadRegistrations, 1500)
      } else if (result?.status === 'PENDING_PAYMENT') {
        // Paid event: the seat is held; ticket-service opens the order from a Kafka message.
        setRegisterStatus((s) => ({ ...s, [eventId]: 'Seat held ✓ — pay under My registrations' }))
        loadRegistrations()
        setTimeout(loadRegistrations, 1500)
      } else {
        setRegisterStatus((s) => ({ ...s, [eventId]: 'Registered ✓' }))
        loadRegistrations()
      }
    } catch (err) {
      const code = err instanceof ApiError ? err.problem?.code : undefined
      const status = err instanceof ApiError ? err.status : undefined
      const message = (code && registerMessages[code])
        ?? (status === 429 ? 'Too many attempts — wait a few seconds and try again' : undefined)   // gateway rate limit
        ?? (status === 503 ? 'Registration is temporarily unavailable, please try again shortly' : undefined)
        ?? (err instanceof Error ? err.message : String(err))
      setRegisterStatus((s) => ({ ...s, [eventId]: message }))
    }
  }

  function applyFilters(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    const form = new FormData(e.currentTarget)
    const f = { city: String(form.get('city') ?? ''), tag: String(form.get('tag') ?? '') }
    setFilters(f)
    loadEvents(f)
  }

  const afterChange = () => { loadMine(); loadEvents(filters) }

  return (
    <main>
      <header>
        <h1>Ticketing</h1>
        <ul className="health">
          <li data-status={userHealth}>user-service: {userHealth}</li>
          <li data-status={eventHealth}>event-service: {eventHealth}</li>
          <li data-status={ticketHealth}>ticket-service: {ticketHealth}</li>
          <li data-status={notificationHealth}>notification-service: {notificationHealth}</li>
        </ul>
      </header>

      <AuthPanel user={user} onChange={onAuthChange} />

      {user && <CreateEventForm onCreated={afterChange} />}
      {user?.role === 'ORGANIZER' && <MyEvents events={mine} onChange={afterChange} />}
      {user && <MyRegistrations registrations={registrations} orders={orders} onPay={pay} />}
      {user && notifications.length > 0 && (
        <section>
          <h2>Notifications</h2>
          <ul className="events">
            {notifications.map((n) => (
              <li key={n.id}><strong>{n.subject}</strong><span>{n.body}</span></li>
            ))}
          </ul>
        </section>
      )}

      {trending.length > 0 && (
        <section>
          <h2>Trending (last 24 h)</h2>
          <ol className="events">
            {trending.map((t) => (
              <li key={t.event.id}>
                <strong>{t.event.title}</strong>
                <span>{t.event.city} · {t.views} views</span>
              </li>
            ))}
          </ol>
        </section>
      )}

      {opened && (
        <section>
          <h2>{opened.title}</h2>
          <p>{opened.description || 'No description.'}</p>
          <p>{opened.city} · {new Date(opened.startsAt).toLocaleString()} · capacity {opened.capacity}
            {' · '}{opened.priceCents > 0 ? money(opened.priceCents) : 'free'}</p>
          <button onClick={() => setOpened(null)}>Close</button>
        </section>
      )}

      <section>
        <h2>Upcoming events</h2>
        <form className="filters" onSubmit={applyFilters}>
          <input name="city" placeholder="city (exact)" />
          <input name="tag" placeholder="tag" />
          <button type="submit">Search</button>
        </form>
        {error && <p className="error">{error}</p>}
        {!error && events.length === 0 && <p>No published events.</p>}
        <ul className="events">
          {events.map((e) => (
            <li key={e.id}>
              <strong>{e.title}</strong>
              <span>{e.city} · {new Date(e.startsAt).toLocaleString()} · capacity {e.capacity}
                {' · '}{e.priceCents > 0 ? money(e.priceCents) : 'free'}</span>
              {e.tags.length > 0 && <span className="tags">{e.tags.map((t) => `#${t}`).join(' ')}</span>}
              <span><button onClick={() => openEvent(e.id)}>Details</button></span>
              {user && (
                <span>
                  <button onClick={() => registerFor(e.id)}>Register</button>
                  {registerStatus[e.id] && <span className="register-status"> {registerStatus[e.id]}</span>}
                </span>
              )}
            </li>
          ))}
        </ul>
        {nextCursor && <button onClick={loadMore}>Load more</button>}
      </section>
    </main>
  )
}
