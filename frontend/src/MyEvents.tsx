import { useState } from 'react'
import { api, ApiError, type EventStats, type EventSummary } from './api'

interface Props {
  events: EventSummary[]
  onChange: () => void
}

/** An organizer's own events in every status, with the allowed state transitions as buttons. */
export default function MyEvents({ events, onChange }: Props) {
  const [stats, setStats] = useState<Record<number, EventStats>>({})

  async function loadStats(id: number) {
    try {
      const s = await api.eventStats(id)
      setStats((all) => ({ ...all, [id]: s }))
    } catch (err) {
      alert(err instanceof ApiError ? `${err.status}: ${err.message}` : String(err))
    }
  }

  async function run(action: () => Promise<unknown>) {
    try {
      await action()
      onChange()
    } catch (err) {
      alert(err instanceof ApiError ? `${err.status}: ${err.message}` : String(err))
    }
  }

  if (events.length === 0) return null
  return (
    <section>
      <h2>My events</h2>
      <ul className="events">
        {events.map((e) => (
          <li key={e.id}>
            <strong>{e.title} <span className={`badge ${e.status}`}>{e.status}</span></strong>
            <span>{e.city} · {new Date(e.startsAt).toLocaleString()} · v{e.version}</span>
            <span>
              {e.status === 'DRAFT' && <button onClick={() => run(() => api.publish(e.id))}>Publish</button>}
              {e.status !== 'CANCELLED' && <button onClick={() => run(() => api.cancel(e.id))}>Cancel</button>}
              {e.status === 'PUBLISHED' && <button onClick={() => loadStats(e.id)}>Stats</button>}
            </span>
            {stats[e.id] && (
              <span>
                today: {stats[e.id].viewsToday} views, ~{stats[e.id].uniqueVisitorsToday} visitors
                {' · '}last {stats[e.id].days} days: {stats[e.id].views} views, ~{stats[e.id].uniqueVisitors} visitors
              </span>
            )}
          </li>
        ))}
      </ul>
    </section>
  )
}
