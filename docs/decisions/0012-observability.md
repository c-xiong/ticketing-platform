# ADR 0012: Metrics, traces and logs

- **Status:** Accepted
- **Date:** 2026-12-06

## Context

A purchase now crosses six processes and two asynchronous hops: the gateway, event-service, the
outbox table, Kafka, ticket-service, and back through Kafka to event-service and
notification-service. When a buyer says "I paid and got no ticket", each service's own log shows
only its own part, and nothing ties the parts together. We also had no view of how the system
behaves as a whole: request rates, latency, errors, cache effectiveness, consumers falling behind.

The three signals answer different questions:

| Signal | Answers | Tool here |
|---|---|---|
| **Metrics:** numbers over time, cheap, aggregated | Is something wrong, and since when? (rates, p99, error share, lag) | Micrometer → Prometheus → Grafana |
| **Traces:** one request's path, with timings | Where in the chain is it slow or failing? | Micrometer Observation → OpenTelemetry → Jaeger |
| **Logs:** what exactly happened, in words | Why did this request fail? | JSON on stdout, with traceId and spanId |

## Decisions

### Metrics: Prometheus scrapes every service

Each service exposes `/actuator/prometheus`, and Prometheus pulls it every 5 s (pull: a service
doesn't need to know where monitoring lives, and a target that stops answering shows up as `up == 0`).
Every metric carries an `application` tag. HTTP server timings are recorded as **histograms**, not
precomputed percentiles: percentiles from separate instances can't be averaged, buckets can be
summed and the p99 computed across instances.

The provisioned Grafana dashboard "Ticketing overview" shows:

- requests per second and p99 latency per service;
- the share of 5xx answers;
- 429s and 503 fallbacks answered by the gateway itself;
- the event-detail cache hit rate (`cache.gets`, hit / (hit + miss));
- Kafka consumer lag (`records-lag-max`, from the Kafka client's own metrics);
- the **outbox backlog** (`outbox.backlog`, rows not yet published: a new gauge);
- open circuit breakers.

### Traces: OpenTelemetry through Micrometer, W3C traceparent everywhere

Spring Boot's OpenTelemetry starter bridges Micrometer's Observation API (which Spring MVC,
WebFlux, the gateway, Spring Kafka and Lettuce already use) to the OpenTelemetry SDK. Spans go over
OTLP/HTTP to Jaeger. The context travels as the W3C `traceparent` header:

- **HTTP:** the gateway continues an incoming trace or starts one, and forwards the header to the
  service.
- **Kafka:** with `observation-enabled` on the template and the listeners, the producer puts
  `traceparent` into the record's headers and the consumer continues the trace from it.
- **The outbox:** the one hop no library covers. The row is written in the request's transaction
  but published later by the relay thread, maybe on another instance, so the request's context is
  gone. The outbox therefore stores the `traceparent` of the span that wrote the row (a new
  `trace_parent` column), and the relay publishes the row inside a span whose parent is that
  context. A test sends a webhook with a known trace id and checks it on both the outbox row and
  the Kafka record the relay published.

Result: `scripts/trace-demo.sh` shows a paid registration as one trace. The flow is gateway →
event-service → (outbox, about 0.3 s later) Kafka → ticket-service. The payment is another trace,
from the webhook to both consumers.

Sampling is 100 % here, for the demo. In production it would be a fraction
(`TRACING_SAMPLING_PROBABILITY`), parent-based, so a trace is either kept whole or dropped whole.

### Logs: JSON, with the trace

In Compose, every service logs in the Logstash JSON format (`LOGGING_STRUCTURED_FORMAT_CONSOLE`),
and every line written during a traced request has `traceId` and `spanId` fields. From a trace in
Jaeger, a search for its id finds the log lines of every service. Run from the IDE, the services
keep the readable text format, and the ids are still in each line.

## Alternatives considered

- **The OpenTelemetry Java agent** instruments more libraries without code (JDBC, for one), but
  it is a separate artifact attached at start-up, and it duplicates what Micrometer Observation
  already does in Spring. Boot's starter keeps one instrumentation API and the usual configuration.
- **Zipkin instead of Jaeger:** both would do. Jaeger 2 takes OTLP natively and has a richer UI.
- **Pushing metrics over OTLP** as well (to an OpenTelemetry Collector): one protocol for
  everything, but one more component to run. Prometheus scraping is the established default,
  so OTLP metric export is switched off.
- **A span link instead of a parent for the outbox publish.** A link says "caused by" without
  making the request's trace longer, and suits batch processing. Here each row has exactly one
  origin, and one end-to-end trace is what you want to see when following a purchase.

## Consequences

- Each service exports spans in batches (every 5 s), and every request creates a few spans. The
  overhead was not measured.
- The registration path through the Redis stream (the `redis-stream` and `kafka` strategies) does
  not carry the trace across the stream yet: the stream entry would need a `traceparent` field
  from the Lua script, restored by the stream consumer, as the outbox does.
- No database spans: JDBC calls appear as time inside the service's span, not as their own spans.
- Jaeger keeps traces in memory: they are gone when its container restarts. No alerting rules are
  defined. These would be the next steps for a real deployment.
