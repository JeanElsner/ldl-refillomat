# ldl-refillomat

An Android app that keeps the data budget of a **Lidl Connect
"Unlimited on Demand"** tariff topped up. These tariffs are "unlimited"
in the sense that you can re-book a free 1 GB refill as often as you
like — but you have to do it *manually* in the app or customer portal
every time. ldl-refillomat does the clicking for you:

- 📊 Shows your remaining plan volume, refill volume and prepaid balance
- 🔄 Books the free 1 GB refill automatically when the remaining data
  drops below a configurable threshold (default 0.2 GB)
- 🧠 Adaptive polling: checks rarely when idle and speeds up as data
  burns down, with randomized intervals and a live countdown
- 📡 Optional **traffic-aware mode**: when the Lidl Connect SIM is in
  the phone running the app, it reads the device's own mobile byte
  counters (hotspot traffic included) to estimate the remaining budget
  between checks and reacts to sudden heavy usage within minutes —
  without extra API requests
- 🔔 Notifications for booked refills and errors, plus an in-app
  activity log
- 🔐 Stores your password encrypted via the Android Keystore
- 🌐 Talks directly to the Lidl Connect GraphQL API — no headless
  browser, no scraping

It also works around a current Lidl backend bug where the refill request
returns an error even though the refill succeeds — the app verifies the
outcome by re-checking the volume instead of trusting the error.

## Installation

Requires Android 8.0+. Download the APK from the
[latest release](https://github.com/JeanElsner/ldl-refillomat/releases)
and sideload it (you may need to allow installs from your browser or
file manager).

On first start, log in with your Lidl Connect phone number and password
(the same credentials as for
[kundenkonto.lidl-connect.de](https://kundenkonto.lidl-connect.de)).

> **Tip:** on phones with aggressive battery management (Xiaomi/HyperOS
> in particular), set the app's battery usage to **"No restrictions"**,
> otherwise the system may delay or kill the background checks.

## How it works

The app polls the account on an adaptive interval. From the drop in the
remaining budget between checks it keeps a moving estimate of your
consumption rate and predicts how long until the budget reaches the
refill threshold:

```
interval = clamp((active_left − threshold) / rate / safety_factor,
                 min_interval, max_interval)
```

So it checks about every `max_interval` minutes when idle and tightens
toward `min_interval` under load, aiming for `safety_factor` looks
before a refill is due. Every interval is randomized so the cadence is
not machine-regular, and a sudden large drop forces a fast re-check.

With **Watch local traffic** enabled, an additional lightweight sampler
reads the phone's mobile-interface byte counters (two numbers, no
network traffic) every 1–6 minutes depending on activity. Each API
check anchors the true remaining volume; between anchors the counters
dead-reckon the current budget and trigger an early check when it would
cross the threshold before the next sample. Refill decisions are always
made on fresh API data — the local estimate only *times* the checks.
Only enable this when the Lidl Connect SIM is in the phone running the
app.

All parameters (threshold, intervals, jitter, safety factor, refill
option id, …) are editable in the app's settings screen; activity is
visible in the log screen.

## Building

```bash
./gradlew assembleDebug          # build
./gradlew installDebug           # build + install on a connected device
./gradlew testDebugUnitTest      # run the unit tests
```

Tagged releases (`v*`) are built and signed by CI and published as
ready-to-install APKs on the
[releases page](https://github.com/JeanElsner/ldl-refillomat/releases).

## Disclaimer

This project is not affiliated with or endorsed by Lidl or Vodafone. It
uses an unofficial API that may change without notice. Automating the
customer portal may violate Lidl Connect's terms of service — the
default polling volume is deliberately comparable to checking the
website by hand, but use at your own risk.

## License

[MIT](LICENSE)
