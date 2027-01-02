# Echo Discord RPC Extension

Echo Kotlin/Wasm tracker extension that pushes your currently playing track to Discord Rich Presence using Discord's v10 OAuth2 PKCE + Headless Sessions API.

## Highlights

- **Seamless Discord Login + Automatic PreMiD v10 OAuth2 PKCE** (`identify activities.write`): sign in once at `discord.com/login`, and the extension automatically authorizes PreMiD via Discord API v10 with proper browser headers and saves credentials securely in Echo's credential vault.
- **Automatic Token Refresh & Silent Re-Authorization**: rotates OAuth2 `refresh_token` first, and automatically re-authorizes via the saved token if the refresh token expires or is revoked.
- **Headless Sessions Keepalive & Seek Sync**: refreshes sessions before Discord's 20-minute TTL expires and resyncs progress timestamps when scrubbing.
- **Full Artwork Support**: direct public cover URLs, plus automatic 256px JPEG re-encoding and `tmpfiles.org` upload for header-protected URLs and embedded local album art (`ImageSource.Bytes`), with `catbox.moe` status badges.
- **Rich Presence Customization**: configurable activity type (`Listening`, `Watching`, `Playing`, `Competing`), activity name, status display type, clickable track/artist/album URLs, RPC buttons, pause behavior, and per-extension ignore list.

## Build & Test

```bash
./gradlew wasmWasiWasmtimeTest echoCheck echoPackage
```

Packaged output: `build/echo/discordrpc-<version>.ewasm`
