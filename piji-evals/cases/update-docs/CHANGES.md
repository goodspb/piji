# Changes in relay 2.0

- The server listens on port 7450 by default. It was 7400.
- Messages may be up to 1 MB. The limit was 256 KB.
- Messages are kept for 7 days. It was 3 days. Backups are not affected.
- `relay push` is now called `relay send`. Its options are the same, and `relay push-config` keeps its name.
- The environment variable `RELAY_HOME` is now called `RELAY_DIR`.
- The health check moved from `/health` to `/healthz`.
- A timeout exits with code 75 instead of 4.
