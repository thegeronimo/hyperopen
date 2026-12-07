# Websocket Boundary

- Other bounded contexts use `hyperopen.websocket.client`, `hyperopen.websocket.health`, or the diagnostics seams. They never reach into the runtime reducer, engine, or `runtime-effects` internals, and never touch sockets or timers directly.
