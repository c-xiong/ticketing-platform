import { useEffect, useState } from 'react'
import { api, type EventSummary } from './api'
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
  const [events, setEvents] = useState<EventSummary[]>([])
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    api.listEvents().then(setEvents).catch((e: Error) => setError(e.message))
  }, [])

  return (
    <main>
      <header>
        <h1>Ticketing</h1>
        <ul className="health">
          <li data-status={userHealth}>user-service: {userHealth}</li>
          <li data-status={eventHealth}>event-service: {eventHealth}</li>
        </ul>
      </header>

      <section>
        <h2>Upcoming events</h2>
        {error && <p className="error">{error}</p>}
        {!error && events.length === 0 && <p>No published events.</p>}
        <ul className="events">
          {events.map((e) => (
            <li key={e.id}>
              <strong>{e.title}</strong>
              <span>{e.city} · {new Date(e.startsAt).toLocaleString()}</span>
              <span>Capacity {e.capacity}</span>
            </li>
          ))}
        </ul>
      </section>
    </main>
  )
}
