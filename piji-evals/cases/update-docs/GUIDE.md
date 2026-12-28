# relay guide

relay is a small message queue. A server keeps the messages, and the `relay` command talks to it.

## Install

Download the binary for your system and put it on your path. Then create the data directory:

```sh
export RELAY_HOME=/var/lib/relay
mkdir -p "$RELAY_HOME"
```

The server writes only below this directory. Put it on a disk that survives restarts.

## Start the server

```sh
relay serve
```

The server listens on port 7400 on all interfaces. Use `--port` to pick another one:

```sh
relay serve --port 9000
```

To see whether it is running, ask for its health:

```sh
curl http://localhost:7400/health
```

The answer is `ok`. Load balancers can use the same address.

## Send messages

Create a topic, then put a message into it:

```sh
relay topic create orders
relay push orders "order 1001 was paid"
```

Read the message from standard input with `-`:

```sh
generate-report | relay push reports -
```

A message may be up to 256 KB. Put larger data somewhere else and send its address.

## Receive messages

```sh
relay pull orders --count 10 --wait 30s
```

`relay pull` prints one message per line and confirms them once they are printed. With `--keep` it does not confirm
them, so the next reader gets them again.

If no message arrives in time, the command exits with code 4, and the script can try again:

```sh
until relay pull orders --wait 30s; do
    echo "nothing yet"
done
```

## Configuration

The server reads `relay.toml` in the data directory:

```toml
[server]
threads = 4

[topics.orders]
readers = 3
```

Change it while the server is running with `relay push-config`:

```sh
relay push-config relay.toml
```

## Settings

| Setting | Default | Meaning |
|---|---|---|
| `server.port` | 7400 | the port to listen on |
| `server.threads` | 4 | how many requests are handled at once |
| `topics.*.readers` | 1 | how many readers may share a topic |
| `backup.keep` | 3 days | how long backups are kept |

These environment variables replace settings:

| Variable | Meaning |
|---|---|
| `RELAY_HOME` | the data directory |
| `RELAY_THREADS` | replaces `server.threads` |

## Limits

| Limit | Value |
|---|---|
| Topics | 1000 |
| Message size | 256 KB |
| Message retention | 3 days |
| Readers per topic | 64 |

The server deletes a message after 3 days, even if nobody has read it.

## Backups

```sh
relay backup /mnt/backups
```

Backups are kept for 3 days. Older ones are deleted when a new one is made.

## Exit codes

| Code | Meaning |
|---|---|
| 0 | success |
| 1 | the server refused the request |
| 2 | wrong usage |
| 3 | the server cannot be reached |
| 4 | timeout |

## Problems

**The server cannot be reached.** Check that the firewall lets port 7400 through and that `/health` answers.

**`relay push` fails with "too large".** The message is over the size limit; see [Limits](#limits).

**The disk is full.** Delete topics you no longer need, or move `RELAY_HOME` to a larger disk.
