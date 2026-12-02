import type { MyRegistration } from './api'

/** Events the signed-in user registered for, newest first. */
export default function MyRegistrations({ registrations }: { registrations: MyRegistration[] }) {
  if (registrations.length === 0) return null
  return (
    <section>
      <h2>My registrations</h2>
      <ul className="events">
        {registrations.map((r) => (
          <li key={r.id}>
            <strong>{r.title} {r.eventStatus === 'CANCELLED' && <span className="badge CANCELLED">CANCELLED</span>}</strong>
            <span>{r.city} · {new Date(r.startsAt).toLocaleString()}</span>
          </li>
        ))}
      </ul>
    </section>
  )
}
