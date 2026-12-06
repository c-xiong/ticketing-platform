-- W3C traceparent of the request that wrote the message, so publishing it continues that trace.
ALTER TABLE outbox ADD COLUMN trace_parent text;
