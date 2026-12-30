# Scaling to 5M records per tenant

**Flow.** The ingest API stores each file in object storage, publishes page-sized messages to Kafka and returns `202` with a run ID. Workers normalise, match and merge, then write to PostgreSQL. Reads stay on precomputed golden rows, on replicas if needed.

**Ordering.** Today a per-tenant lock serialises ingest. At this size, partition by hash of tenant, surname and birth year. Possible duplicates then reach the same worker, so different people merge in parallel. If a surname is corrected, the record is re-queued under its new key. Claims are first resolved to their member, then routed the same way.

**Backpressure.** Workers pull small batches and commit offsets only after the database commit. If PostgreSQL slows, they pull less and lag grows in Kafka, not in memory. Past a lag limit, the API returns `429` with `Retry-After`. Per-tenant quotas stop one plan starving another. Source pulls respect its 5 requests/second.

**Retries.** Delivery is at least once; existing unique keys and content hashes make repeats harmless. Transient errors retry with exponential backoff and jitter, up to five times.

**Dead letters.** Invalid records skip retries. Exhausted ones follow them to a dead-letter topic with a reason code and restricted payload. Alert on rate, fix, then replay. Rejected records carrying an opt-out are handled first.

**Storage.** Partition tables by tenant, load with `COPY`, and pool connections.

**What PostgreSQL gives up.** One primary limits write throughput, and sharding is manual. Replicas lag, so do-not-contact checks read the primary. Schema changes need planned migrations, and fuzzy search is weaker than in a search engine. In return, merges, consent and audit commit together, which matters more here.

**Watch.** Queue lag, dead-letter rate, review backlog, p95 latency.
