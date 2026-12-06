import { money, type MyRegistration, type Order } from './api'

/**
 * Events the signed-in user registered for, newest first. A paid one stays PENDING_PAYMENT
 * until its order is paid; the order (ticket-service) is matched by registration id.
 */
export default function MyRegistrations({ registrations, orders, onPay }: {
  registrations: MyRegistration[]
  orders: Order[]
  onPay: (orderId: number) => void
}) {
  if (registrations.length === 0) return null
  const orderFor = (registrationId: number) => orders.find((o) => o.registrationId === registrationId)
  return (
    <section>
      <h2>My registrations</h2>
      <ul className="events">
        {registrations.map((r) => {
          const order = orderFor(r.id)
          return (
            <li key={r.id}>
              <strong>{r.title} {r.eventStatus === 'CANCELLED' && <span className="badge CANCELLED">CANCELLED</span>}</strong>
              <span>{r.city} · {new Date(r.startsAt).toLocaleString()}</span>
              {r.status === 'PENDING_PAYMENT' && (
                <span>
                  {order
                    ? <>Pay {money(order.amountCents, order.currency)} by {new Date(order.expiresAt).toLocaleTimeString()}{' '}
                        <button onClick={() => onPay(order.id)}>Pay (simulated)</button></>
                    : <>Seat held · opening your order…</>}
                </span>
              )}
              {r.status === 'CONFIRMED' && r.priceCents > 0 && <span>Paid ✓</span>}
            </li>
          )
        })}
      </ul>
    </section>
  )
}
