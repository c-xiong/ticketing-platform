import { useState, type FormEvent } from 'react'
import { api, ApiError, type CurrentUser } from './api'

interface Props {
  user: CurrentUser | null
  onChange: () => void
}

/** Login / register form when logged out; who-am-I and logout when logged in. */
export default function AuthPanel({ user, onChange }: Props) {
  const [mode, setMode] = useState<'login' | 'register'>('login')
  const [email, setEmail] = useState('alice@example.com')
  const [password, setPassword] = useState('password123')
  const [message, setMessage] = useState<string | null>(null)

  async function submit(e: FormEvent) {
    e.preventDefault()
    setMessage(null)
    try {
      if (mode === 'register') {
        await api.register(email, password)
      }
      await api.login(email, password)
      onChange()
    } catch (err) {
      setMessage(err instanceof ApiError ? `${err.status}: ${err.message}` : String(err))
    }
  }

  if (user) {
    return (
      <div className="auth">
        <span>{user.email} · <strong>{user.role}</strong></span>
        <button onClick={async () => { await api.logout(); onChange() }}>Log out</button>
      </div>
    )
  }

  return (
    <form className="auth" onSubmit={submit}>
      <input type="email" value={email} onChange={(e) => setEmail(e.target.value)} placeholder="email" required />
      <input type="password" value={password} onChange={(e) => setPassword(e.target.value)} placeholder="password" required />
      <button type="submit">{mode === 'login' ? 'Log in' : 'Register'}</button>
      <button type="button" className="link" onClick={() => setMode(mode === 'login' ? 'register' : 'login')}>
        {mode === 'login' ? 'Create account' : 'Have an account? Log in'}
      </button>
      {message && <p className="error">{message}</p>}
      <p className="hint">Demo: alice@example.com (USER), olivia@example.com (ORGANIZER), password123</p>
    </form>
  )
}
