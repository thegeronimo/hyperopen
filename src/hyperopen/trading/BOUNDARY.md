# Trading Boundary

- `hyperopen.trading.*` stays pure and deterministic: no browser, API, websocket, or storage effects. View models, tests, and runtime wiring all reuse it, and the domain-path lint does not cover this directory.
