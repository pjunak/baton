# Architecture Decision Records

Short, durable records of the **locked** decisions behind Baton — the *why*, so they aren't
re-litigated. Format: Context → Decision → Consequences. Newest concerns at the bottom.

For the full design these decisions live inside, see [ARCHITECTURE.md](ARCHITECTURE.md).

---

## ADR-0001 — Generic client, runtime server config (no baked-in address)

**Context.** `music` is self-hosted; anyone can run an instance. A client hardcoded to one server
would fork per deployment.

**Decision.** Bake in *no* connection details. The server base URL is entered at first launch and
stored on-device. The only compiled-in URL is the *update source* (the app's own repo), a
build-time field a fork can repoint.

**Consequences.** A setup wizard and on-device URL store are required (`ServerConfig` /
`NetworkStore`). One published APK serves every operator. "Sign out" forgets the URL and returns to
setup.

---

## ADR-0002 — HTTPS only, system-trusted certificates

**Context.** The app carries a session cookie and credentials over the network.

**Decision.** Connect only to `https://` servers with a valid system-trusted cert. No cleartext, no
self-signed trust in v1. The URL normalizer defaults the scheme to `https` and rejects non-HTTPS.

**Consequences.** `usesCleartextTraffic=false` (default), no custom network-security config.
LAN/self-signed users front their server with a reverse proxy or real cert. Trust-on-first-use for
private CAs is explicitly deferred to phase 2.

---

## ADR-0003 — Always authenticated; one shared client + cookie jar for REST *and* WebSocket

**Context.** The backend authenticates the `/api/ws` upgrade by reading the `music_session`
**cookie** (HttpOnly; no bearer tokens). There is no guest operator.

**Decision.** No guest mode. A single `OkHttpClient` with a persistent, encrypted `CookieJar` is
shared by Retrofit and the OkHttp `WebSocket`. Login sets the cookie once; the socket is then
authenticated automatically.

**Consequences.** Auth is "get it right once" plumbing. The session token is stored
Keystore-encrypted via `SecureStore`/`NetworkStore` (SharedPreferences, not DataStore — the cookie
jar needs synchronous reads); the password is never stored. Once the server confirms the session is
gone, login is re-prompted (URL remembered) and replaces the token.

---

## ADR-0004 — Server-as-reducer: render state, send Actions, never invent state

**Context.** The backend is itself a reducer — a canonical `PlayerState` mutated only by a typed
`Action` union, broadcast over the socket.

**Decision.** Mirror it 1:1. The app replaces its local `PlayerState` on every `state_changed` and
sends typed `Action`s for every mutation. The UI holds no authoritative playback state.

**Consequences.** `core-model` mirrors `music-protocol` (sealed `Action`, `type` discriminator).
ViewModels are thin projections + `send(Action)`. The *only* sanctioned local optimism is
dead-reckoning the seek position between server reports (snapped back on each report) — a UX
nicety, not a second source of truth.

---

## ADR-0005 — Distribute via GitHub Releases + in-app updater (not the Play Store, for now)

**Context.** A niche self-hosted tool; the operator already trusts the project. Play Store adds
review latency and account friction.

**Decision.** Publish signed APKs to GitHub Releases; the app self-updates via the Releases API.

**Consequences.** Needs `REQUEST_INSTALL_PACKAGES` + a one-time system "allow installs from Baton".
A single **upload key** is kept forever so a future Play App Signing migration stays clean.
Unauthenticated Releases API (public repo) is ample for launch-time checks.

**Amendment (tested commits).** Each successful main build publishes its signed APK;
version tags are no longer a release gate. The installer remains `FileProvider` +
`ACTION_VIEW`, including Android's confirmation. Availability compares the increasing
Android versionCode, independently of the display version. The source commit, asset
name and published digest must agree before the app offers/downloads that package.
The release job cannot replace an existing commit's bytes or move latest backwards.
The existing signing key is retained, and the first `v0.3.7-commit.<SHA>` release is
compatible with discovery by the old semver-only updater.

---

## ADR-0006 — Consume, don't author (web-app fallback)

**Context.** Authoring (creating soundboards/EQ/modes/cues, library metadata edits, uploads) is
rare-on-phone, complex, and already well served by the web SPA.

**Decision.** Baton *consumes* authored content (switch modes, fire cues/SFX, apply presets, play
library items) but does not create/edit it. A Settings "Open web app" button covers the rare
on-phone authoring need.

**Consequences.** Smaller surface, fewer destructive paths. The Library tab is read-only.

---

## ADR-0007 — Current toolchain with AGP built-in Kotlin

**Context.** The app targets a deliberately current stack (AGP 9.3 / Gradle 9.7 / Kotlin 2.4 /
Hilt 2.60).

**Decision.** Use AGP's built-in Kotlin support and modern DSL defaults. Android modules do not
apply the deprecated `org.jetbrains.kotlin.android` plugin; the pure JVM `core-model` module keeps
the standard Kotlin JVM plugin. Current Hilt and KSP versions work with this configuration.

**Consequences.** The temporary `android.newDsl=false`, `android.builtInKotlin=false`, unique-package,
and legacy R8 opt-outs are gone, avoiding an AGP 10 migration blocker. **Build with Run ▶ /
`assembleDebug`, never "Make Project"** — AGP 9 dropped the `androidTestClasses` anchor that Make
requests. Status: **accepted.**

---

## ADR-0008 — Add a batch track-metadata endpoint to the backend (fix at the source)

**Context.** `PlayerState.ambient.queue`/`history` are id lists. Rendering them one-`GET`-per-id is
an N+1.

**Decision.** Rather than work around it client-side, add `GET /api/library/tracks?ids=1,2,3 →
list[TrackOut]` to `music` (additive, guest-accessible like the single-track endpoint, shipped with
tests). Baton resolves a whole queue in one round trip.

**Consequences.** The endpoint is now part of the deployed sibling-server contract and benefits
the web app as well. Baton batch-resolves queue misses and preserves id order and duplicates;
failed metadata still degrades gracefully to `Track #<id>`.

---

## ADR-0009 — Lifecycle-aware controller connection; speaker playback is the exception

**Context.** Keeping the WebSocket, display clock, and screen active while Baton is a backgrounded
controller wastes battery. Disconnecting unconditionally would stop the foreground speaker role,
including screen-off Bluetooth playback.

**Decision.** Keep realtime sync connected while either the Activity is started or the local
speaker role is enabled. Give UI backgrounding a short grace period to absorb rotations and
overlays. Run the Console position ticker only while lifecycle-aware UI collectors exist. Keep
screen-on behavior opt-in and Console-scoped.

**Consequences.** A controller-only Baton disconnects shortly after backgrounding and reconciles
from a fresh snapshot on return. Speaker playback retains its foreground service, Media3 network
wake mode, and socket regardless of the active Android audio route, so wired and Bluetooth output
continue with the screen off.

---

## ADR-0010 — Render authored presets in a fixed native PCM stage

**Context.** Baton exposed the canonical preset toggles but its phone-speaker role discarded the
manifest effect rack and played dry audio. Android's platform equalizer is device-dependent and
cannot represent the server's complete ordered rack (filters, delay, distortion, tremolo, and
reverb), while recreating ExoPlayer on every toggle would interrupt playback.

**Decision.** Fetch full mode-scoped manifests, invalidate their cache with
`PlayerState.preset_revision`, and keep one custom Media3 PCM processor installed for ExoPlayer's
lifetime. Swap immutable rack configurations at audio-buffer boundaries. Apply effects only to
ambient music; bypass the rack for interrupt tracks and leave transient SFX dry, matching the web
engine's routing.

**Consequences.** Baton implements every effect type currently accepted by the server and remains
dry if manifests cannot be resolved. DSP behavior is deterministic and covered by JVM response,
timing, ordering, cache, and protocol tests. This does not implement crossfade: that requires two
simultaneous ambient players and remains independent of the preset effect rack.

---

## ADR-0011 — Speaker role survives transient disconnects and rejoins once

**Context.** Any WebSocket drop nulled `liveState`, which disabled the role, stopped the
foreground service, and disarmed reconnect once the ADR-0009 background grace elapsed. OneUI 9
(Android 17) parks Wi-Fi aggressively at screen-off, making such drops routine, and Android 17's
background audio hardening mutes a `mediaPlayback` service restarted from the background (no
while-in-use capability for apps targeting API 37). Net effect: pocketed playback went silent
while the server clock kept ticking, and because the server prunes a disconnected socket from
`active_output_device_ids`, even a successful reconnect returned without the role.

**Decision.** Treat the speaker role as local state that transport loss cannot change. While
disconnected, the service pauses in place but stays foreground for a bounded grace
(5 minutes, within Android's ~10-minute transient-failure allowance), holding its own partial
wake lock because ExoPlayer's `WAKE_MODE_NETWORK` locks lapse once paused (plus a best-effort
Wi-Fi lock; Android 14+ downgrades high-perf Wi-Fi locks, so the wake lock and the foreground
service do the real work). On the first snapshot of a new connection — detected by a
`SyncClient` connection epoch, since the transient disconnected null can be conflated away
under a busy collector — an enabled role re-requests membership once with
`set_active_outputs` computed from that fresh snapshot: a new mutation, not a replayed stale
one, so the ADR and agent rule against replaying stale mutations still hold. Confirmation
windows absorb racing broadcasts in both directions: an in-flight rejoin is not relinquished by
an unrelated broadcast, and a local stop is not undone by a broadcast that predates its
removal. Membership removed mid-connection, an unconfirmed rejoin, or grace expiry releases the
role normally. So does a first snapshot in which the active mode plays through one output
(`multiple_outputs` false) and another speaker is already on: the server would let the rejoin
replace it, so the phone yields rather than taking the room back. A reconnect-time catch-up seek (position epoch reset) realigns audio with the
server clock that kept ticking through the hold.

**Consequences.** A screen-off Wi-Fi blip now resumes audio at the canonical position instead of
going permanently silent; the original while-in-use foreground service instance is never
discarded, satisfying Android 17's hardening. The notification shows "Reconnecting…" during the
hold. Known trade-off: an operator who deliberately deactivates this phone's output while its
socket happens to be down will see it rejoin if it reconnects within the grace window —
accepted for a single-operator setup. OneUI may still freeze or kill the process despite the
foreground service; that remains unfixable client-side, bounded by the grace timeout.
