import { useState, type FormEvent } from 'react'
import { api, ApiError } from './api'

/** Shown to everyone who is logged in, so a USER can see the backend answer 403. */
export default function CreateEventForm({ onCreated }: { onCreated: () => void }) {
  const [title, setTitle] = useState('My Event')
  const [city, setCity] = useState('Zurich')
  const [startsAt, setStartsAt] = useState(() => new Date(Date.now() + 7 * 864e5).toISOString().slice(0, 16))
  const [capacity, setCapacity] = useState(50)
  const [result, setResult] = useState<string | null>(null)

  async function submit(e: FormEvent) {
    e.preventDefault()
    try {
      const created = await api.createEvent({ title, city, startsAt: new Date(startsAt).toISOString(), capacity })
      setResult(`Created event #${created.id} (${created.status})`)
      onCreated()
    } catch (err) {
      setResult(err instanceof ApiError ? `${err.status}: ${err.message}` : String(err))
    }
  }

  return (
    <form className="create" onSubmit={submit}>
      <h2>Create event</h2>
      <input value={title} onChange={(e) => setTitle(e.target.value)} placeholder="title" />
      <input value={city} onChange={(e) => setCity(e.target.value)} placeholder="city" />
      <input type="datetime-local" value={startsAt} onChange={(e) => setStartsAt(e.target.value)} />
      <input type="number" value={capacity} onChange={(e) => setCapacity(Number(e.target.value))} min={1} />
      <button type="submit">Create</button>
      {result && <p className={result.startsWith('Created') ? 'ok' : 'error'}>{result}</p>}
    </form>
  )
}
