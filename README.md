# Phone Controller

Control the home server phone (Smartron srt.phone, 192.168.1.251) from another Android phone:
status, services, parental controls for the whole house, and handy controls (speak, volume,
charging, camera, devices on Wi-Fi, terminal).

Two parts:

| Part | Runs on | What it is |
|---|---|---|
| `agent/phonectl.py` | the server phone, in Termux | small HTTP API on port **8091**, token-protected, root via `su` |
| `app/` | your everyday phone | Kotlin + Compose app that talks to the agent |

Both update themselves from the latest GitHub release `build-N`, so the screenless server phone
never needs a hand:

- **Agent:** every 6 hours it downloads `phonectl.py` from the latest release; if it differs, it checks
  the file compiles, swaps it in (keeping `phonectl.py.bak`) and restarts itself. Settings in
  `config.json` / `parental.json` are untouched.
- **App:** checks on start and every 6 hours (WorkManager) and installs with PackageInstaller.
  On Android 12+ that's silent after the first self-update; Android asks once to confirm the first time.

## Build

Never built locally: every push runs `.github/workflows/build.yml` (agent tests, app unit tests,
signed release APK). Pushes to `main` publish release `build-<run number>` with
`phone-controller.apk`, `phonectl.py`, `install.sh` and `config.example.json`.
The signing key in `signing/` is fixed so updates install over each other.

## Install the agent (server phone)

```sh
# from the laptop
scp -P 8022 agent/phonectl.py agent/install.sh agent/config.example.json u0_a170@192.168.1.251:~/phonectl-src/
ssh -p 8022 u0_a170@192.168.1.251 'sh ~/phonectl-src/install.sh'
```

The installer prints an **access token**; type it into the app's Settings tab. It also adds a
Termux:Boot script so the agent starts with the phone. Re-running keeps the existing config.

### Wire parental controls into the DNS blocker

The agent writes the block file `~/phonectl/out/parental.hosts` (hosts format) and keeps it current
with each schedule, then runs `dns.reload_cmd`. Point the phone's existing DNS ad blocker at that
file in `~/phonectl/config.json`:

```json
"dns": {"format": "hosts", "output": "out/parental.hosts", "reload_cmd": "<command that reloads the blocker>", "reload_root": true}
```

Use `"format": "dnsmasq"` if the blocker is dnsmasq and you include the file with `conf-file=`
(that form also blocks subdomains).

### Services and actions

`services` (shown on Home with start/stop/restart) and `actions` (buttons on Controls) are plain
shell commands in `config.json`, so new controls need no app update. `{param}` placeholders are
shell-quoted. Services marked `"protected": true` (SSH) can't be stopped from the app.

## Parental controls

Categories (adult, gambling, social, YouTube, games, streaming) can be on always or only at set
times; Bedtime blocks extra categories overnight; SafeSearch and YouTube restricted mode; custom
block and allow lists. Block lists come from [StevenBlack/hosts](https://github.com/StevenBlack/hosts)
and refresh weekly. Rules apply to every device that uses the phone as DNS, so the router must hand
out 192.168.1.251 as its DNS, and devices using their own DNS (Private DNS / DoH) can get around it.

## Security

The agent is plain HTTP on the home Wi-Fi with a bearer token. Don't expose port 8091 to the
internet. The terminal and actions run commands as root, so keep the token private.
