import { useCallback, useEffect, useState, type FormEvent } from 'react'
import { api, ApiError, refresh, type CurrentUser, type EventFilters, type EventSummary, type MyRegistration } from './api'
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

function useHealth(service: 'user' | 'event'): Health {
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
  const [user, setUser] = useState<CurrentUser | null>(null)
  const [events, setEvents] = useState<EventSummary[]>([])
  const [nextCursor, setNextCursor] = useState<string | null>(null)
  const [filters, setFilters] = useState<EventFilters>({})
  const [mine, setMine] = useState<EventSummary[]>([])
  const [registrations, setRegistrations] = useState<MyRegistration[]>([])
  const [registerStatus, setRegisterStatus] = useState<Record<number, string>>({})   // eventId -> message
  const [error, setError] = useState<string | null>(null)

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

  // On page load the in-memory access token is gone; the refresh cookie restores the session.
  useEffect(() => {
    refresh().then((ok) => { if (ok) loadUser() })
    loadEvents({})
  }, [loadUser, loadEvents])

  const loadRegistrations = useCallback(() => {
    api.myRegistrations().then(setRegistrations).catch(() => setRegistrations([]))
  }, [])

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
      } else {
        setRegisterStatus((s) => ({ ...s, [eventId]: 'Registered ✓' }))
        loadRegistrations()
      }
    } catch (err) {
      const code = err instanceof ApiError ? err.problem?.code : undefined
      const message = (code && registerMessages[code]) ?? (err instanceof Error ? err.message : String(err))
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
        </ul>
      </header>

      <AuthPanel user={user} onChange={onAuthChange} />

      {user && <CreateEventForm onCreated={afterChange} />}
      {user?.role === 'ORGANIZER' && <MyEvents events={mine} onChange={afterChange} />}
      {user && <MyRegistrations registrations={registrations} />}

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
              <span>{e.city} · {new Date(e.startsAt).toLocaleString()} · capacity {e.capacity}</span>
              {e.tags.length > 0 && <span className="tags">{e.tags.map((t) => `#${t}`).join(' ')}</span>}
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
