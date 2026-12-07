---
owner: portfolio
status: canonical
last_reviewed: 2026-12-07
review_cycle_days: 90
source_of_truth: true
---

# Portfolio Optimizer Boundary

- Optimizer state paths, schema versions, request signatures, result payload shapes, and worker wire codecs are declared only in `hyperopen.portfolio.optimizer.contracts`. A new persisted field or schema version needs a migration and a contract test.
- `hyperopen.portfolio.optimizer.worker` stays worker-safe. It may depend only on optimizer domain and application code and on worker-safe infrastructure such as the solver and wire adapters.
- Optimizer application code plans work as effect descriptions. Browser, network, IndexedDB, websocket, worker-client, and exchange-submit effects belong to optimizer infrastructure or the `hyperopen.runtime.effect-adapters.portfolio-optimizer*` interpreters.
