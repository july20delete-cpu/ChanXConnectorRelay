# ChanXConnectorRelay

Relay for **ChanXConnector** (`com.chan.connector`) — the viewer that reproduces
the minimap ESP of a paired ChanXternal (`com.chan.xternal`) overlay.

ChanXternal generates a 6-character pairing code and POSTs its minimap frame at
30 Hz to this relay. ChanXConnector enters that code + this relay's public URL
and long-polls the newest frame back, drawing it in its own overlay.

## Wire protocol

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/pair?c=CODE` | create/locate room → `{"ok":true,"code","hasFrame","seq"}` |
| `PUT` / `POST` | `/frame?c=CODE` | publisher stores the newest frame JSON → `{"ok":true,"seq"}` |
| `GET` | `/frame?c=CODE&seq=N&wait=MS` | long-poll (≤25 s) → `{"seq":M,"frame":{...}\|null}` |
| `GET` | `/health` | `{"ok":true,"rooms":N,"github":bool,"uptimeMs":N}` |

Frame JSON:

```json
{"v":1,"t":1734567890123,"w":2400,"h":1080,"pos":105,"size":340,"icon":140,
 "p":[{"x":612.5,"y":488.0,"id":7,"hp":3120.0,"hpm":5200.0,"lv":12,"bot":false}]}
```

`w/h` are ChanXternal's screen size, `pos/size/icon` mirror its MiniPos/MiniSize/
IconSize setters (defaults 105/340/140), `x/y` are `RadarPos`, `id` is
`GetRealHeroID(HeroID)`, `hp/hpm` are `Health/HealthMax`.

## Hosting (GitHub Actions + trycloudflare)

`.github/workflows/relay.yml` compiles the relay on a JDK 17 runner, starts it on
:8080, exposes it through a free `cloudflared` quick tunnel (`*.trycloudflare.com`,
no account, no inbound ports), and publishes that URL to release `cx-relay`, asset
`url.txt`. The job self-restarts every ~5 h (GitHub's 6 h job cap).

```bash
# fetch the current public URL
gh release download cx-relay -p url.txt -R july20delete-cpu/ChanXConnectorRelay -O - 
```

## Persistence

Rooms are in-memory. When `GITHUB_TOKEN` is set the newest frame of each room is
also sampled to GitHub Releases (tag `cx-<CODE>`) at most once per 5 s per code
(≈720 writes/hr), staying under the 5000/hr API limit while the 30 Hz live path
stays purely in-memory. A GitHub failure never stalls the live path.

## Build / run locally

```bash
javac -d build src/relay/RelayServer.java src/relay/GhFrameStore.java
java -cp build relay.RelayServer 8080
```

Env: `PORT`, `GITHUB_TOKEN` (optional), `GH_REPO` (optional),
`GH_TAG_PREFIX` (default `cx-`).
