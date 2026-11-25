import { useCallback, useEffect, useState, type FormEvent } from 'react'
import { api, refresh, type CurrentUser, type EventFilters, type EventSummary } from './api'
import AuthPanel from './AuthPanel'
import CreateEventForm from './CreateEventForm'
import MyEvents from './MyEvents'
import './App.css'

type Health = 'UP' | 'DOWN' | '...'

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

  // MyEvents is only rendered for organizers, so there is nothing to clear when someone else logs in.
  useEffect(() => {
    if (user?.role === 'ORGANIZER') loadMine()
  }, [user, loadMine])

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

      <AuthPanel user={user} onChange={loadUser} />

      {user && <CreateEventForm onCreated={afterChange} />}
      {user?.role === 'ORGANIZER' && <MyEvents events={mine} onChange={afterChange} />}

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
            </li>
          ))}
        </ul>
        {nextCursor && <button onClick={loadMore}>Load more</button>}
      </section>
    </main>
  )
}
