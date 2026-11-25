import { api, ApiError, type EventSummary } from './api'

interface Props {
  events: EventSummary[]
  onChange: () => void
}

/** An organizer's own events in every status, with the allowed state transitions as buttons. */
export default function MyEvents({ events, onChange }: Props) {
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
            </span>
          </li>
        ))}
      </ul>
    </section>
  )
}
