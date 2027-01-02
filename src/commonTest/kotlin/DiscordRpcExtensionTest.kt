package dev.brahmkshatriya.echo.extension.discord

import dev.brahmkshatriya.echo.dsl.extension
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.AuthMethodSpec
import dev.brahmkshatriya.echo.models.Capability
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.EchoException
import dev.brahmkshatriya.echo.models.EncodedImage
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.ImageEncodeOptions
import dev.brahmkshatriya.echo.models.ImageFormat
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.PlatformKind
import dev.brahmkshatriya.echo.models.PlaybackContext
import dev.brahmkshatriya.echo.models.SettingSchemaItem
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.TrackPlaybackDetails
import dev.brahmkshatriya.echo.models.TrackerScope
import dev.brahmkshatriya.echo.models.WebViewResult
import dev.brahmkshatriya.echo.models.album
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toImageSource
import dev.brahmkshatriya.echo.models.track
import dev.brahmkshatriya.echo.testing.EchoTestConfig
import dev.brahmkshatriya.echo.testing.EchoTestHttpRequest
import dev.brahmkshatriya.echo.testing.EchoTestHttpResponse
import dev.brahmkshatriya.echo.testing.bytesResponse
import dev.brahmkshatriya.echo.testing.jsonResponse
import dev.brahmkshatriya.echo.testing.test
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class DiscordRpcExtensionTest {
    private val json = Json { ignoreUnknownKeys = true }

    private val dummySibling = extension {
        home {
            feed {
                page { _, _ -> emptyList<FeedItem>().toFeedPage() }
            }
        }
        actions {
            share { item ->
                when (item) {
                    is Track -> "https://soundcloud.com/nova/${item.id}"
                    is Album -> "https://soundcloud.com/nova/sets/${item.id}"
                    is Artist -> "https://soundcloud.com/${item.id}"
                    else -> "https://soundcloud.com/${item.id}"
                }
            }
        }
    }

    private val unshareableSibling = extension {
        home {
            feed {
                page { _, _ -> emptyList<FeedItem>().toFeedPage() }
            }
        }
    }

    private fun EchoTestConfig.configureDiscord(
        platformKind: PlatformKind = PlatformKind.Linux,
        httpHandler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse,
    ) {
        id = "discordrpc"
        packageId = "dev.brahmkshatriya.echo.extension.discord"
        name = "Discord RPC"
        version = "1.0.0"
        platform = platformKind
        permissions {
            http("*")
            webView("discord.com", "*.discord.com")
            extensions()
        }
        siblingExtension(id = "soundcloud", definition = dummySibling, name = "SoundCloud")
        siblingExtension(id = "local_only", definition = unshareableSibling, name = "Local Only")
        http(httpHandler)
    }

    private fun sampleDetails(
        extensionId: String = "soundcloud",
        trackId: String = "midnight",
        trackTitle: String = "Midnight",
        cover: ImageSource? = "https://cdn.example.com/cover.jpg".toImageSource(),
        albumCover: ImageSource? = null,
        positionMs: Long = 15_000L,
        durationMs: Long? = 210_000L,
        trackDurationMs: Long? = durationMs,
        trackType: Track.Type = Track.Type.Song,
    ): TrackPlaybackDetails {
        val sampleAlbum = album("night-drive", "Night Drive") {
            this.cover = albumCover
        }
        val sampleTrack = track(trackId, trackTitle) {
            type = trackType
            artist("nova", "Nova")
            album = sampleAlbum
            this.cover = cover
            this.durationMs = trackDurationMs
        }
        return TrackPlaybackDetails(
            extensionId = extensionId,
            track = sampleTrack,
            context = PlaybackContext.Media(sampleAlbum),
            positionMs = positionMs,
            durationMs = durationMs,
        )
    }

    @Test
    fun pkceSha256MatchesNistAndRfc7636VectorsAndDecodesUtf8Queries() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PkceUtils.sha256Hex("abc".encodeToByteArray()),
        )
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            PkceUtils.deriveS256Challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )
        assertEquals("", PkceUtils.base64Standard(ByteArray(0)))
        assertEquals("", PkceUtils.base64UrlNoPad(ByteArray(0)))
        assertEquals("YWJj", PkceUtils.base64Standard("abc".encodeToByteArray()))
        assertEquals("é ", PkceUtils.decodeQueryComponent("é+"))
        assertEquals("🎵 ok", PkceUtils.decodeQueryComponent("🎵%20ok"))
        assertEquals("🎵 %ZZ%2", PkceUtils.decodeQueryComponent("%F0%9F%8E%B5%20%ZZ%2"))

        val parsed = PkceUtils.parseQueryParameters(
            "https://login.premid.app/?code=abc%20123&state=xyz_99&emoji=🎵+é#ignored",
        )
        assertEquals("abc 123", parsed["code"])
        assertEquals("xyz_99", parsed["state"])
        assertEquals("🎵 é", parsed["emoji"])
    }

    @Test
    fun webLoginCapturesTokenAndAutoAuthorizesPreMidViaV10() = runTest(timeout = 30.seconds) {
        val sampleUserToken = "test-discord-user-token-a-0123456789abcdef0123456789abcdef"
        var capturedChallenge: String? = null
        var exchangedVerifier: String? = null

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            handleAutoPreMidLoginRequest(
                req = req,
                expectedAuthToken = sampleUserToken,
                onChallenge = { capturedChallenge = it },
                onVerifier = { exchangedVerifier = it },
            )
        }
        discordrpc.test(start = true, configure = { configureDiscord(httpHandler = handler) }) {
            assertTrue(Capability.Auth in extension.capabilities)
            assertTrue(Capability.Tracker in extension.capabilities)
            assertFalse(Capability.TrackerMark in extension.capabilities)
            assertEquals(TrackerScope.AllExtensions, extension.trackerScope)
            assertEquals(DiscordRpcClient.PROGRESS_POLL_INTERVAL_MS, extension.trackerProgressIntervalMs)

            val webLogin = assertIs<AuthMethodSpec.WebLogin>(extension.authMethods.single())
            assertEquals(DiscordAuthManager.DISCORD_LOGIN_URL, webLogin.task.url)
            assertTrue(webLogin.task.awaitPostMessage)
            assertTrue(webLogin.task.userScripts.isNotEmpty())
            assertNotNull(webLogin.task.evaluateJsOnStop)

            val script = webLogin.task.userScripts.single()
            assertTrue(script.contains("isOnLoginPage"))
            assertTrue(script.contains("setRequestHeader"))
            assertTrue(script.indexOf("postMessage(token)") < script.indexOf("window.__echoDiscordTokenSent = true"))

            val authResult = extension.completeWebLogin(
                webLogin.id,
                WebViewResult(
                    finalUrl = "https://discord.com/channels/@me",
                    jsResult = "\"\\\"$sampleUserToken\\\"\"",
                    messages = listOf(sampleUserToken),
                ),
            )
            applyAuthResult(authResult)
            val account = authResult.accounts.single()
            assertEquals("42", account.id)
            assertEquals("echo_listener", account.name)
            assertEquals("@echo_listener", account.subtitle)
            val avatar = assertIs<ImageSource.Url>(account.avatar)
            assertEquals("https://cdn.discordapp.com/avatars/42/a_sparkle.gif?size=256", avatar.url)

            assertEquals(assertNotNull(capturedChallenge), PkceUtils.deriveS256Challenge(assertNotNull(exchangedVerifier)))
            assertEquals(sampleUserToken, accounts.getSecret(DiscordAuthManager.SECRET_AUTH_TOKEN, "42"))
            assertEquals("acc-1", accounts.getSecret(DiscordAuthManager.SECRET_ACCESS_TOKEN, "42"))
            assertEquals("ref-1", accounts.getSecret(DiscordAuthManager.SECRET_REFRESH_TOKEN, "42"))
            assertNotNull(accounts.getSecret(DiscordAuthManager.SECRET_EXPIRES_AT_MS, "42"))

            assertFailsWith<EchoException> {
                extension.completeWebLogin(
                    webLogin.id,
                    WebViewResult(finalUrl = "https://discord.com/login", jsResult = "null"),
                )
            }
            val badTokenResult = WebViewResult(
                finalUrl = "https://discord.com/channels/@me",
                messages = listOf("bad token with space\n" + "x".repeat(50)),
            )
            assertFailsWith<EchoException> {
                extension.completeWebLogin(webLogin.id, badTokenResult)
            }
        }
    }

    private fun handleAutoPreMidLoginRequest(
        req: EchoTestHttpRequest,
        expectedAuthToken: String,
        onChallenge: (String?) -> Unit,
        onVerifier: (String?) -> Unit,
    ): EchoTestHttpResponse = when {
        req.url.startsWith("${DiscordAuthManager.OAUTH_AUTHORIZE_API_URL}?") && req.method == "POST" -> {
            assertEquals(expectedAuthToken, req.header("Authorization"))
            assertEquals(DiscordAuthManager.DISCORD_ORIGIN, req.header("Origin"))
            assertTrue(req.header("Referer")?.startsWith("${DiscordAuthManager.OAUTH_AUTHORIZE_WEB_URL}?") == true)
            assertEquals(DiscordAuthManager.WEB_USER_AGENT, req.header("User-Agent"))
            assertEquals(DiscordAuthManager.WEB_SUPER_PROPERTIES, req.header("X-Super-Properties"))
            assertEquals("en-US", req.header("X-Discord-Locale"))
            val body = json.decodeFromString<JsonObject>(req.bodyAsText())
            assertEquals("true", body["authorize"]?.jsonPrimitive?.content)

            val params = PkceUtils.parseQueryParameters(req.url)
            assertEquals(DiscordAuthManager.OAUTH_CLIENT_ID, params["client_id"])
            assertEquals("S256", params["code_challenge_method"])
            assertEquals("identify activities.write", params["scope"])
            val state = assertNotNull(params["state"])
            onChallenge(params["code_challenge"])
            jsonResponse("""{"location":"https://login.premid.app/?code=code-xyz&state=$state"}""")
        }
        req.url == DiscordAuthManager.OAUTH_TOKEN_URL && req.method == "POST" -> {
            assertEquals(DiscordAuthManager.USER_AGENT, req.header("User-Agent"))
            val form = PkceUtils.parseQueryParameters("?${req.bodyAsText()}")
            assertEquals("authorization_code", form["grant_type"])
            assertEquals(DiscordAuthManager.OAUTH_CLIENT_ID, form["client_id"])
            assertEquals(DiscordAuthManager.REDIRECT_URI, form["redirect_uri"])
            assertEquals("code-xyz", form["code"])
            onVerifier(form["code_verifier"])
            jsonResponse(
                """{"access_token":"acc-1","token_type":"Bearer","expires_in":604800,"refresh_token":"ref-1","scope":"identify activities.write"}""",
            )
        }
        req.url == DiscordAuthManager.USERS_ME_URL && req.method == "GET" -> {
            assertEquals("Bearer acc-1", req.header("Authorization"))
            jsonResponse("""{"id":"42","username":"echo_listener","global_name":null,"avatar":"a_sparkle"}""")
        }
        else -> jsonResponse("""{"error":"unexpected"}""", statusCode = 404)
    }

    @Test
    fun incognitoRoundTripPreservesStoredTokensAndRestoresPresence() = runTest(timeout = 30.seconds) {
        val postedAuthHeaders = mutableListOf<String>()
        val deletedEntries = mutableListOf<Pair<String, String>>()
        var counter = 0

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            when (req.url) {
                DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
                    postedAuthHeaders += req.header("Authorization").orEmpty()
                    counter++
                    jsonResponse("""{"token":"hs-incog-$counter"}""")
                }
                DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> {
                    val tok = json.decodeFromString<JsonObject>(req.bodyAsText())["token"]!!.jsonPrimitive.content
                    deletedEntries += req.header("Authorization").orEmpty() to tok
                    jsonResponse("""{}""", 204)
                }
                else -> jsonResponse("""{}""", 404)
            }
        }

        val savedAuth = "test-discord-user-token-a-0123456789abcdef0123456789abcdef"
        val account = Account(id = "11", name = "IncogUser")

        discordrpc.test(
            start = true,
            configure = {
                account(
                    account = account,
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_AUTH_TOKEN to savedAuth,
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "acc-11",
                        DiscordAuthManager.SECRET_REFRESH_TOKEN to "ref-11",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                )
                configureDiscord(httpHandler = handler)
            },
        ) {
            extension.playingChanged(sampleDetails(), isPlaying = true)
            assertEquals(listOf("Bearer acc-11"), postedAuthHeaders)

            // Enter Incognito: deletes active session and clears active in-memory tokens, keeping stored secrets intact.
            accounts.select(null)
            assertEquals(listOf("Bearer acc-11" to "hs-incog-1"), deletedEntries)
            assertEquals(savedAuth, accounts.getSecret(DiscordAuthManager.SECRET_AUTH_TOKEN, "11"))
            assertEquals("acc-11", accounts.getSecret(DiscordAuthManager.SECRET_ACCESS_TOKEN, "11"))
            assertEquals("ref-11", accounts.getSecret(DiscordAuthManager.SECRET_REFRESH_TOKEN, "11"))
            assertEquals("9999999999999", accounts.getSecret(DiscordAuthManager.SECRET_EXPIRES_AT_MS, "11"))

            // Playback updates during Incognito must not publish to Discord.
            extension.playingChanged(sampleDetails(trackId = "tr-2", trackTitle = "Private"), isPlaying = true)
            assertEquals(1, postedAuthHeaders.size)

            // Exit Incognito: reloads stored secrets and restores Discord presence immediately.
            accounts.select(account.id)
            assertEquals(listOf("Bearer acc-11", "Bearer acc-11"), postedAuthHeaders)
        }
    }

    @Test
    fun switchingAccountViaCompleteWebLoginClearsPreviousSessionWithPreviousToken() = runTest(timeout = 30.seconds) {
        val tokenB = "test-discord-user-token-b-fedcba9876543210fedcba9876543210"
        val eventsLog = mutableListOf<String>()
        var sessionCounter = 0

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            handleAccountSwitchRequest(
                req = req,
                expectedTokenB = tokenB,
                eventsLog = eventsLog,
                nextSessionToken = {
                    sessionCounter++
                    "hs-sw-$sessionCounter"
                },
            )
        }

        discordrpc.test(
            start = true,
            configure = {
                account(
                    account = Account(id = "100", name = "UserA"),
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "acc-A",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                )
                configureDiscord(httpHandler = handler)
            },
        ) {
            extension.playingChanged(sampleDetails(), isPlaying = true)
            assertEquals(listOf("POST:Bearer acc-A:null"), eventsLog)

            val webLogin = assertIs<AuthMethodSpec.WebLogin>(extension.authMethods.single())
            val authResult = extension.completeWebLogin(
                webLogin.id,
                WebViewResult(finalUrl = "https://discord.com/channels/@me", messages = listOf(tokenB)),
            )
            val accountB = authResult.accounts.single()
            assertEquals("200", accountB.id)

            // Account A's headless session must already be deleted using Account A's bearer header.
            assertEquals(
                listOf("POST:Bearer acc-A:null", "DELETE:Bearer acc-A:hs-sw-1"),
                eventsLog,
            )

            // Host subsequently applies AuthResult (persists B + invokes onAccountChanged); no duplicate delete and publishes under B.
            applyAuthResult(authResult)
            assertEquals(
                listOf("POST:Bearer acc-A:null", "DELETE:Bearer acc-A:hs-sw-1", "POST:Bearer acc-B:null"),
                eventsLog,
            )
            assertEquals("acc-A", accounts.getSecret(DiscordAuthManager.SECRET_ACCESS_TOKEN, "100"))
            assertEquals("acc-B", accounts.getSecret(DiscordAuthManager.SECRET_ACCESS_TOKEN, "200"))
        }
    }

    private fun handleAccountSwitchRequest(
        req: EchoTestHttpRequest,
        expectedTokenB: String,
        eventsLog: MutableList<String>,
        nextSessionToken: () -> String,
    ): EchoTestHttpResponse = when {
        req.url == DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
            val body = json.decodeFromString<JsonObject>(req.bodyAsText())
            val tok = body["token"]?.jsonPrimitive?.content ?: "null"
            eventsLog += "POST:${req.header("Authorization")}:$tok"
            jsonResponse("""{"token":"${nextSessionToken()}"}""")
        }
        req.url == DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> {
            val body = json.decodeFromString<JsonObject>(req.bodyAsText())
            val tok = body["token"]!!.jsonPrimitive.content
            eventsLog += "DELETE:${req.header("Authorization")}:$tok"
            jsonResponse("""{}""", 204)
        }
        req.url.startsWith("${DiscordAuthManager.OAUTH_AUTHORIZE_API_URL}?") -> {
            assertEquals(expectedTokenB, req.header("Authorization"))
            val state = assertNotNull(PkceUtils.parseQueryParameters(req.url)["state"])
            jsonResponse("""{"location":"https://login.premid.app/?code=code-b&state=$state"}""")
        }
        req.url == DiscordAuthManager.OAUTH_TOKEN_URL -> {
            jsonResponse("""{"access_token":"acc-B","expires_in":604800,"refresh_token":"ref-B"}""")
        }
        req.url == DiscordAuthManager.USERS_ME_URL -> {
            assertEquals("Bearer acc-B", req.header("Authorization"))
            jsonResponse("""{"id":"200","username":"user_b","global_name":"User B"}""")
        }
        else -> jsonResponse("""{}""", 404)
    }

    @Test
    fun publishesRichPresenceAndUpdatesOnPauseAndCleansUpOnStop() = runTest(timeout = 30.seconds) {
        val postedPayloads = mutableListOf<JsonObject>()
        val deletedTokens = mutableListOf<String>()
        var sessionCounter = 0

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            when (req.url) {
                DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
                    assertEquals("Bearer acc-live", req.header("Authorization"))
                    postedPayloads += json.decodeFromString<JsonObject>(req.bodyAsText())
                    sessionCounter++
                    jsonResponse("""{"token":"hs-tok-$sessionCounter"}""")
                }
                DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> {
                    assertEquals("Bearer acc-live", req.header("Authorization"))
                    val body = json.decodeFromString<JsonObject>(req.bodyAsText())
                    deletedTokens += body["token"]!!.jsonPrimitive.content
                    jsonResponse("""{}""", statusCode = 204)
                }
                else -> jsonResponse("""{}""", statusCode = 404)
            }
        }

        discordrpc.test(
            start = true,
            configure = {
                account(
                    account = Account(id = "7", name = "Listener"),
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "acc-live",
                        DiscordAuthManager.SECRET_REFRESH_TOKEN to "ref-live",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                )
                setting("activity_name", "extension")
                setting("use_music_url", true)
                configureDiscord(platformKind = PlatformKind.Android, httpHandler = handler)
            },
        ) {
            val details = sampleDetails()
            extension.playingChanged(details, isPlaying = true)

            assertEquals(1, postedPayloads.size)
            val firstActivity = postedPayloads[0]["activities"]!!.jsonArray.single().jsonObject
            assertEquals("SoundCloud", firstActivity["name"]!!.jsonPrimitive.content)
            assertEquals("android", firstActivity["platform"]!!.jsonPrimitive.content)
            assertEquals(2, firstActivity["type"]!!.jsonPrimitive.int)
            assertEquals("Midnight", firstActivity["details"]!!.jsonPrimitive.content)
            assertEquals("https://soundcloud.com/nova/midnight", firstActivity["details_url"]!!.jsonPrimitive.content)
            assertEquals("Nova", firstActivity["state"]!!.jsonPrimitive.content)
            assertEquals("https://soundcloud.com/nova", firstActivity["state_url"]!!.jsonPrimitive.content)

            val assets = firstActivity["assets"]!!.jsonObject
            assertEquals("https://cdn.example.com/cover.jpg", assets["large_image"]!!.jsonPrimitive.content)
            assertEquals("Night Drive", assets["large_text"]!!.jsonPrimitive.content)
            assertEquals("https://soundcloud.com/nova/sets/night-drive", assets["large_url"]!!.jsonPrimitive.content)
            assertEquals(ImageUploader.PLAY_MUSIC_IMG, assets["small_image"]!!.jsonPrimitive.content)
            assertNotNull(firstActivity["timestamps"])

            val buttons = firstActivity["buttons"]!!.jsonArray
            assertEquals(2, buttons.size)
            assertEquals("Listen", buttons[0].jsonObject["label"]!!.jsonPrimitive.content)
            assertEquals("Try Echo", buttons[1].jsonObject["label"]!!.jsonPrimitive.content)

            extension.playingChanged(details, isPlaying = false)
            assertEquals(2, postedPayloads.size)
            assertEquals("hs-tok-1", postedPayloads[1]["token"]!!.jsonPrimitive.content)
            val pausedActivity = postedPayloads[1]["activities"]!!.jsonArray.single().jsonObject
            assertEquals(ImageUploader.PAUSE_IMG, pausedActivity["assets"]!!.jsonObject["small_image"]!!.jsonPrimitive.content)
            assertNull(pausedActivity["timestamps"])

            setSetting("pause_behavior", "clear")
            assertEquals(listOf("hs-tok-2"), deletedTokens)

            extension.playingChanged(sampleDetails(trackType = Track.Type.VideoSong), isPlaying = true)
            assertEquals(3, postedPayloads.size)
            assertNull(postedPayloads[2]["token"])
            val videoActivity = postedPayloads[2]["activities"]!!.jsonArray.single().jsonObject
            assertEquals(ImageUploader.PLAY_VIDEO_IMG, videoActivity["assets"]!!.jsonObject["small_image"]!!.jsonPrimitive.content)
            assertEquals(ImageUploader.PLAY_VIDEO_IMG, ImageUploader.smallStatusIcon(Track.Type.Video, isPlaying = true))
            assertEquals(ImageUploader.PLAY_VIDEO_IMG, ImageUploader.smallStatusIcon(Track.Type.HorizontalVideo, isPlaying = true))
            assertEquals(ImageUploader.PLAY_MUSIC_IMG, ImageUploader.smallStatusIcon(Track.Type.Podcast, isPlaying = true))
            assertEquals(ImageUploader.PAUSE_IMG, ImageUploader.smallStatusIcon(Track.Type.VideoSong, isPlaying = false))

            setSetting("pause_behavior", "show_paused")
            val postsBeforePause = postedPayloads.size
            extension.playingChanged(details, isPlaying = false)
            assertEquals(postsBeforePause + 1, postedPayloads.size)
            val pausedToken = "hs-tok-$sessionCounter"
            extension.trackChanged(null)
            extension.playingChanged(null, isPlaying = false)
            assertEquals(listOf("hs-tok-2", pausedToken), deletedTokens)

            val postsAfterClear = postedPayloads.size
            setSetting("activity_name", "echo")
            assertEquals(postsAfterClear, postedPayloads.size)

            extension.playingChanged(details, isPlaying = true)
            assertEquals(postsAfterClear + 1, postedPayloads.size)
            val playingToken = "hs-tok-$sessionCounter"
            extension.trackChanged(null)
            extension.playingChanged(null, isPlaying = false)
            assertEquals(listOf("hs-tok-2", pausedToken, playingToken), deletedTokens)
        }
        assertEquals(3, deletedTokens.size)
    }

    @Test
    fun onTrackChangedWhilePausedUpdatesUnderShowPausedAndClearsOnDisabledExtension() = runTest(timeout = 30.seconds) {
        val postedTitles = mutableListOf<String>()
        val deletedTokens = mutableListOf<String>()
        var sessionCounter = 0

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            when (req.url) {
                DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
                    val body = json.decodeFromString<JsonObject>(req.bodyAsText())
                    val act = body["activities"]!!.jsonArray.single().jsonObject
                    postedTitles += act["details"]!!.jsonPrimitive.content
                    sessionCounter++
                    jsonResponse("""{"token":"hs-paused-$sessionCounter"}""")
                }
                DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> {
                    val body = json.decodeFromString<JsonObject>(req.bodyAsText())
                    deletedTokens += body["token"]!!.jsonPrimitive.content
                    jsonResponse("""{}""", 204)
                }
                else -> jsonResponse("""{}""", 404)
            }
        }

        discordrpc.test(
            start = true,
            configure = {
                account(
                    account = Account(id = "15", name = "PauseUser"),
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "acc-15",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                )
                setting("pause_behavior", "show_paused")
                setting("disabled_extensions", setOf("offline"))
                configureDiscord(httpHandler = handler)
            },
        ) {
            val first = sampleDetails(trackId = "t1", trackTitle = "First Track")
            val second = sampleDetails(trackId = "t2", trackTitle = "Second Track")
            val hidden = sampleDetails(extensionId = "offline", trackId = "t3", trackTitle = "Hidden Track")

            extension.playingChanged(first, isPlaying = true)
            extension.playingChanged(first, isPlaying = false)
            assertEquals(listOf("First Track", "First Track"), postedTitles)

            // Redundant paused updates for the same track must not re-POST.
            extension.trackChanged(first)
            extension.playingChanged(first, isPlaying = false)
            assertEquals(2, postedTitles.size)

            // Switching to a new track while paused under show_paused must update Discord presence.
            extension.trackChanged(second)
            assertEquals(listOf("First Track", "First Track", "Second Track"), postedTitles)

            // Switching to a disabled extension while paused must clear Discord presence immediately.
            extension.trackChanged(hidden)
            assertEquals(listOf("hs-paused-3"), deletedTokens)

            // Under pause_behavior = "clear" with no active session, track changes while paused make 0 HTTP calls.
            setSetting("pause_behavior", "clear")
            extension.trackChanged(first)
            assertEquals(3, postedTitles.size)
            assertEquals(1, deletedTokens.size)
        }
    }

    @Test
    fun uploadsBytesAndHeaderProtectedCoversViaTmpFilesWithCachingAndMimeSanitization() = runTest(timeout = 30.seconds) {
        var uploadCount = 0
        val uploadBodies = mutableListOf<String>()
        val largeImages = mutableListOf<String>()

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            when (req.url) {
                ImageUploader.TMPFILES_UPLOAD_URL -> {
                    uploadCount++
                    val rawBody = req.bodyAsText()
                    uploadBodies += rawBody
                    assertTrue(req.contentType?.startsWith("multipart/form-data") == true)
                    assertTrue(rawBody.contains("name=\"file\""))
                    jsonResponse("""{"status":"success","data":{"url":"http://tmpfiles.org/99$uploadCount/cover.png"}}""")
                }
                "https://tmpfiles.org/991/cover.png" -> EchoTestHttpResponse(
                    statusCode = 200,
                    body = """<img id="img_preview" src="https://tmpfiles.org/dl/1798046166.sig/991/cover.png"/>""".encodeToByteArray(),
                    headers = mapOf("Content-Type" to listOf("text/html")),
                )
                "https://private.cdn.example/art.jpg" -> {
                    assertEquals("Bearer secret-art", req.header("Authorization"))
                    bytesResponse(byteArrayOf(1, 2, 3, 4), contentType = "image/jpeg; charset=utf-8")
                }
                DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
                    val body = json.decodeFromString<JsonObject>(req.bodyAsText())
                    val act = body["activities"]!!.jsonArray.single().jsonObject
                    largeImages += act["assets"]!!.jsonObject["large_image"]!!.jsonPrimitive.content
                    jsonResponse("""{"token":"hs-img"}""")
                }
                DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> jsonResponse("""{}""", 204)
                else -> jsonResponse("""{}""", 404)
            }
        }

        discordrpc.test(
            start = true,
            configure = {
                account(
                    account = Account(id = "8", name = "LocalUser"),
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "acc-img",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                )
                configureDiscord(httpHandler = handler)
            },
        ) {
            val bytesCover = ImageSource.Bytes(
                byteArrayOf(9, 8, 7, 6),
                mimeType = "image/png; param=1\r\nX-Injected: bad",
            )
            extension.playingChanged(sampleDetails(cover = bytesCover), isPlaying = true)
            extension.playingChanged(sampleDetails(cover = bytesCover), isPlaying = false)
            assertEquals(1, uploadCount)
            assertTrue(uploadBodies[0].contains("Content-Type: image/png\r\n\r\n"))
            assertFalse(uploadBodies[0].contains("X-Injected"))
            assertEquals("https://tmpfiles.org/dl/1798046166.sig/991/cover.png", largeImages[0])
            assertEquals("https://tmpfiles.org/dl/1798046166.sig/991/cover.png", largeImages[1])

            val protectedCover = ImageSource.Url(
                url = "https://private.cdn.example/art.jpg",
                headers = mapOf("Authorization" to "Bearer secret-art"),
            )
            extension.playingChanged(sampleDetails(cover = protectedCover), isPlaying = true)
            assertEquals(2, uploadCount)
            assertTrue(uploadBodies[1].contains("Content-Type: image/jpeg\r\n\r\n"))
            assertEquals("https://tmpfiles.org/dl/992/cover.png", largeImages[2])

            extension.playingChanged(sampleDetails(cover = null), isPlaying = true)
            assertEquals(ImageUploader.EMPTY_IMG, largeImages[3])
        }
    }

    @Test
    fun refreshesTokenFallsBackToSavedAuthTokenAndEmitsReauthWhenRevoked() = runTest(timeout = 30.seconds) {
        val savedUserToken = "test-discord-user-token-a-0123456789abcdef0123456789abcdef"
        var sessionAttempts = 0
        var refreshShouldFail = false
        var authTokenShouldFail = false

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            handleRefreshFlowRequest(
                req = req,
                savedUserToken = savedUserToken,
                refreshShouldFail = refreshShouldFail,
                authTokenShouldFail = authTokenShouldFail,
            ) { sessionAttempts++ }
        }

        val refreshAccount = Account(id = "9", name = "RefreshUser")
        discordrpc.test(
            start = true,
            configure = {
                account(
                    account = refreshAccount,
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_AUTH_TOKEN to savedUserToken,
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "stale-acc",
                        DiscordAuthManager.SECRET_REFRESH_TOKEN to "old-ref",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                )
                configureDiscord(httpHandler = handler)
            },
        ) {
            extension.playingChanged(sampleDetails(), isPlaying = true)
            assertEquals(2, sessionAttempts)
            assertEquals("fresh-acc", accounts.getSecret(DiscordAuthManager.SECRET_ACCESS_TOKEN, "9"))
            assertEquals("rotated-ref", accounts.getSecret(DiscordAuthManager.SECRET_REFRESH_TOKEN, "9"))

            refreshShouldFail = true
            accounts.putSecrets(
                mapOf(
                    DiscordAuthManager.SECRET_ACCESS_TOKEN to "bad-acc",
                    DiscordAuthManager.SECRET_EXPIRES_AT_MS to "1",
                ),
                accountId = "9",
            )
            extension.notifyAccountChanged(refreshAccount, accounts.getSecrets("9"))
            extension.playingChanged(sampleDetails(), isPlaying = true)
            assertEquals("reauth-acc", accounts.getSecret(DiscordAuthManager.SECRET_ACCESS_TOKEN, "9"))
            assertEquals("reauth-ref", accounts.getSecret(DiscordAuthManager.SECRET_REFRESH_TOKEN, "9"))
            assertEquals(savedUserToken, accounts.getSecret(DiscordAuthManager.SECRET_AUTH_TOKEN, "9"))
            assertTrue(accounts.snapshotReauthRequests().isEmpty())

            authTokenShouldFail = true
            accounts.putSecrets(
                mapOf(
                    DiscordAuthManager.SECRET_ACCESS_TOKEN to "bad-acc-2",
                    DiscordAuthManager.SECRET_EXPIRES_AT_MS to "1",
                ),
                accountId = "9",
            )
            extension.notifyAccountChanged(refreshAccount, accounts.getSecrets("9"))
            extension.playingChanged(sampleDetails(), isPlaying = true)

            val reauthRequest = accounts.snapshotReauthRequests().single()
            assertEquals("9", reauthRequest.first)
            assertNotNull(reauthRequest.second)
            assertNull(accounts.getSecret(DiscordAuthManager.SECRET_AUTH_TOKEN, "9"))
            assertNull(accounts.getSecret(DiscordAuthManager.SECRET_ACCESS_TOKEN, "9"))
            assertNull(accounts.getSecret(DiscordAuthManager.SECRET_REFRESH_TOKEN, "9"))
        }
    }

    private fun handleRefreshFlowRequest(
        req: EchoTestHttpRequest,
        savedUserToken: String,
        refreshShouldFail: Boolean,
        authTokenShouldFail: Boolean,
        onSessionAttempt: () -> Unit,
    ): EchoTestHttpResponse = when {
        req.url == DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
            onSessionAttempt()
            val auth = req.header("Authorization")
            if (auth == "Bearer fresh-acc" || auth == "Bearer reauth-acc") {
                jsonResponse("""{"token":"hs-refreshed"}""")
            } else {
                jsonResponse("""{"message":"401: Unauthorized"}""", statusCode = 401)
            }
        }
        req.url.startsWith("${DiscordAuthManager.OAUTH_AUTHORIZE_API_URL}?") -> {
            assertEquals(savedUserToken, req.header("Authorization"))
            if (authTokenShouldFail) {
                jsonResponse("""{"message":"401: Unauthorized","code":0}""", statusCode = 401)
            } else {
                val state = assertNotNull(PkceUtils.parseQueryParameters(req.url)["state"])
                jsonResponse("""{"location":"https://login.premid.app/?code=reauth-code&state=$state"}""")
            }
        }
        req.url == DiscordAuthManager.OAUTH_TOKEN_URL -> {
            val form = PkceUtils.parseQueryParameters("?${req.bodyAsText()}")
            when (form["grant_type"]) {
                "refresh_token" -> if (refreshShouldFail) {
                    jsonResponse("""{"error":"invalid_grant"}""", statusCode = 400)
                } else {
                    assertEquals("old-ref", form["refresh_token"])
                    jsonResponse(
                        """{"access_token":"fresh-acc","expires_in":3600,"refresh_token":"rotated-ref"}""",
                    )
                }
                "authorization_code" -> {
                    assertEquals("reauth-code", form["code"])
                    jsonResponse(
                        """{"access_token":"reauth-acc","expires_in":604800,"refresh_token":"reauth-ref"}""",
                    )
                }
                else -> jsonResponse("""{"error":"unsupported_grant_type"}""", statusCode = 400)
            }
        }
        req.url == DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> jsonResponse("""{}""", 204)
        else -> jsonResponse("""{}""", 404)
    }

    @Test
    fun clearsDeadRefreshTokenOnTransientReauthFailureAndAvoidsDoubleRefresh() = runTest(timeout = 30.seconds) {
        val savedUserToken = "test-discord-user-token-a-0123456789abcdef0123456789abcdef"
        var refreshGrantCalls = 0
        var sessionPosts = 0
        var authorizeStatus = 503

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            handleDeadRefreshScenario(
                req = req,
                authorizeStatus = authorizeStatus,
                onRefreshGrant = { refreshGrantCalls++ },
                onSessionPost = { sessionPosts++ },
            )
        }

        discordrpc.test(
            start = true,
            configure = {
                account(
                    account = Account(id = "12", name = "DeadRefreshUser"),
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_AUTH_TOKEN to savedUserToken,
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "expired-acc",
                        DiscordAuthManager.SECRET_REFRESH_TOKEN to "dead-ref",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "1",
                    ),
                )
                configureDiscord(httpHandler = handler)
            },
        ) {
            extension.playingChanged(sampleDetails(), isPlaying = true)

            // Refresh token rejected -> cleared immediately even though authorize returned 503;
            // known-expired access token is not posted to headless-sessions (no double refresh).
            assertEquals(1, refreshGrantCalls)
            assertEquals(0, sessionPosts)
            assertNull(accounts.getSecret(DiscordAuthManager.SECRET_REFRESH_TOKEN, "12"))
            assertEquals(savedUserToken, accounts.getSecret(DiscordAuthManager.SECRET_AUTH_TOKEN, "12"))
            assertTrue(accounts.snapshotReauthRequests().isEmpty())

            // Recovery skips dead refresh_token completely and re-authorizes cleanly.
            authorizeStatus = 200
            extension.playingChanged(sampleDetails(), isPlaying = true)
            assertEquals(1, refreshGrantCalls)
            assertEquals(1, sessionPosts)
            assertEquals("recovered-acc", accounts.getSecret(DiscordAuthManager.SECRET_ACCESS_TOKEN, "12"))
            assertEquals("recovered-ref", accounts.getSecret(DiscordAuthManager.SECRET_REFRESH_TOKEN, "12"))
        }
    }

    private fun handleDeadRefreshScenario(
        req: EchoTestHttpRequest,
        authorizeStatus: Int,
        onRefreshGrant: () -> Unit,
        onSessionPost: () -> Unit,
    ): EchoTestHttpResponse = when {
        req.url == DiscordAuthManager.OAUTH_TOKEN_URL -> {
            val form = PkceUtils.parseQueryParameters("?${req.bodyAsText()}")
            if (form["grant_type"] == "refresh_token") {
                onRefreshGrant()
                jsonResponse("""{"error":"invalid_grant"}""", 400)
            } else {
                jsonResponse("""{"access_token":"recovered-acc","expires_in":3600,"refresh_token":"recovered-ref"}""")
            }
        }
        req.url.startsWith("${DiscordAuthManager.OAUTH_AUTHORIZE_API_URL}?") -> {
            if (authorizeStatus != 200) {
                jsonResponse("""{"message":"unavailable"}""", authorizeStatus)
            } else {
                val state = assertNotNull(PkceUtils.parseQueryParameters(req.url)["state"])
                jsonResponse("""{"location":"https://login.premid.app/?code=rec-code&state=$state"}""")
            }
        }
        req.url == DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
            onSessionPost()
            assertEquals("Bearer recovered-acc", req.header("Authorization"))
            jsonResponse("""{"token":"hs-rec"}""")
        }
        req.url == DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> jsonResponse("""{}""", 204)
        else -> jsonResponse("""{}""", 404)
    }

    @Test
    fun authManagerRejectsMissingOrMismatchedStateAndMaps429And503Errors() = runTest(timeout = 30.seconds) {
        val sampleUserToken = "test-discord-user-token-a-0123456789abcdef0123456789abcdef"
        var mode = "missing_state"

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            handleAuthErrorModeRequest(req, mode)
        }

        discordrpc.test(start = true, configure = { configureDiscord(httpHandler = handler) }) {
            val webLogin = assertIs<AuthMethodSpec.WebLogin>(extension.authMethods.single())
            val loginResult = WebViewResult(
                finalUrl = "https://discord.com/channels/@me",
                messages = listOf(sampleUserToken),
            )

            mode = "missing_state"
            val missingStateErr = assertFailsWith<EchoException> {
                extension.completeWebLogin(webLogin.id, loginResult)
            }
            assertEquals(EchoError.LoginRequired, missingStateErr.error)

            mode = "wrong_state"
            val wrongStateErr = assertFailsWith<EchoException> {
                extension.completeWebLogin(webLogin.id, loginResult)
            }
            assertEquals(EchoError.LoginRequired, wrongStateErr.error)

            mode = "authorize_429"
            val authRateErr = assertFailsWith<EchoException> {
                extension.completeWebLogin(webLogin.id, loginResult)
            }
            assertEquals(EchoError.RateLimited(retryAfterMs = 12_000L), authRateErr.error)

            mode = "authorize_503"
            val auth503Err = assertFailsWith<EchoException> {
                extension.completeWebLogin(webLogin.id, loginResult)
            }
            val authNet = assertIs<EchoError.Network>(auth503Err.error)
            assertEquals(503, authNet.statusCode)

            mode = "token_429"
            val tokenRateErr = assertFailsWith<EchoException> {
                extension.completeWebLogin(webLogin.id, loginResult)
            }
            assertEquals(EchoError.RateLimited(retryAfterMs = 7_000L), tokenRateErr.error)

            mode = "token_503"
            val token503Err = assertFailsWith<EchoException> {
                extension.completeWebLogin(webLogin.id, loginResult)
            }
            assertEquals(503, assertIs<EchoError.Network>(token503Err.error).statusCode)

            mode = "me_429"
            val meRateErr = assertFailsWith<EchoException> {
                extension.completeWebLogin(webLogin.id, loginResult)
            }
            assertEquals(EchoError.RateLimited(retryAfterMs = 9_000L), meRateErr.error)

            mode = "me_503"
            val me503Err = assertFailsWith<EchoException> {
                extension.completeWebLogin(webLogin.id, loginResult)
            }
            assertEquals(503, assertIs<EchoError.Network>(me503Err.error).statusCode)
        }
    }

    private fun handleAuthErrorModeRequest(req: EchoTestHttpRequest, mode: String): EchoTestHttpResponse {
        val state = PkceUtils.parseQueryParameters(req.url)["state"].orEmpty()
        return when {
            req.url.startsWith("${DiscordAuthManager.OAUTH_AUTHORIZE_API_URL}?") -> when (mode) {
                "missing_state" -> jsonResponse("""{"location":"https://login.premid.app/?code=abc"}""")
                "wrong_state" -> jsonResponse("""{"location":"https://login.premid.app/?code=abc&state=tampered"}""")
                "authorize_429" -> jsonResponse(
                    """{"retry_after":12.0}""",
                    statusCode = 429,
                    headers = mapOf("Retry-After" to listOf("12")),
                )
                "authorize_503" -> jsonResponse("""{"message":"down"}""", statusCode = 503)
                else -> jsonResponse("""{"location":"https://login.premid.app/?code=ok-code&state=$state"}""")
            }
            req.url == DiscordAuthManager.OAUTH_TOKEN_URL -> when (mode) {
                "token_429" -> jsonResponse("""{"retry_after":7.0}""", statusCode = 429)
                "token_503" -> jsonResponse("""{"error":"unavailable"}""", statusCode = 503)
                else -> jsonResponse("""{"access_token":"tok-ok","expires_in":3600}""")
            }
            req.url == DiscordAuthManager.USERS_ME_URL -> when (mode) {
                "me_429" -> jsonResponse(
                    """{}""",
                    statusCode = 429,
                    headers = mapOf("Retry-After" to listOf("9")),
                )
                "me_503" -> jsonResponse("""{}""", statusCode = 503)
                else -> jsonResponse("""{"id":"1","username":"u"}""")
            }
            else -> jsonResponse("""{}""", 404)
        }
    }

    @Test
    fun respectsDisabledExtensionsSeekKeepaliveAndDirtyRetryOnProgress() = runTest(timeout = 30.seconds) {
        var fakeNowMs = 1_000_000L
        var sessionPosts = 0
        var sessionDeletes = 0
        var return429 = false
        var retryAfterHeader = "30"
        var retryAfterBody = """{"retry_after":30.0}"""

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            handleRateLimitAndKeepaliveRequest(
                req = req,
                return429 = return429,
                retryAfterHeader = retryAfterHeader,
                retryAfterBody = retryAfterBody,
                onPost = { sessionPosts++ },
                onDelete = { sessionDeletes++ },
            )
        }

        createDiscordRpcExtension(nowMs = { fakeNowMs }).test(
            start = true,
            configure = {
                account(
                    account = Account(id = "10", name = "FilterUser"),
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "acc-10",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                )
                setting("disabled_extensions", setOf("offline", "podcast"))
                configureDiscord(httpHandler = handler)
            },
        ) {
            val behavior = extension.settingsSchema
                .filterIsInstance<SettingSchemaItem.Category>()
                .first { it.key == "behavior" }
            val disabledPicker = assertIs<SettingSchemaItem.ExtensionPicker>(
                behavior.items.first { it.key == "disabled_extensions" },
            )
            assertTrue(disabledPicker.contentOnly)
            assertTrue(disabledPicker.excludeSelf)

            extension.playingChanged(sampleDetails(extensionId = "offline"), isPlaying = true)
            assertEquals(0, sessionPosts)

            extension.playingChanged(sampleDetails(extensionId = "soundcloud", positionMs = 5_000L), isPlaying = true)
            assertEquals(1, sessionPosts)

            setSetting("disabled_extensions", """["offline","soundcloud"]""")
            assertEquals(1, sessionDeletes)

            setSetting("disabled_extensions", """["offline"]""")
            assertEquals(2, sessionPosts)

            extension.seeked(sampleDetails(extensionId = "soundcloud", positionMs = 45_000L))
            assertEquals(3, sessionPosts)

            // Healthy onProgress before KEEPALIVE_INTERVAL_MS does not spam Discord.
            fakeNowMs += 15_000L
            extension.trackerProgress(sampleDetails(extensionId = "soundcloud", positionMs = 60_000L))
            assertEquals(3, sessionPosts)

            // Once KEEPALIVE_INTERVAL_MS elapses, onProgress sends a keepalive POST.
            fakeNowMs += DiscordRpcClient.KEEPALIVE_INTERVAL_MS
            extension.trackerProgress(sampleDetails(extensionId = "soundcloud", positionMs = 75_000L))
            assertEquals(4, sessionPosts)

            // 429 marks dirty and sets a 30s cooldown; subsequent calls during cooldown are skipped.
            return429 = true
            extension.playingChanged(sampleDetails(extensionId = "soundcloud", positionMs = 90_000L), isPlaying = true)
            assertEquals(5, sessionPosts)
            extension.playingChanged(sampleDetails(extensionId = "soundcloud", positionMs = 95_000L), isPlaying = true)
            assertEquals(5, sessionPosts)

            // Still inside 30s cooldown: onProgress skips.
            fakeNowMs += 15_000L
            extension.trackerProgress(sampleDetails(extensionId = "soundcloud", positionMs = 110_000L))
            assertEquals(5, sessionPosts)

            // Cooldown expires after 30s (far less than 15 min): onProgress retries immediately because dirty == true.
            return429 = false
            fakeNowMs += 16_000L
            extension.trackerProgress(sampleDetails(extensionId = "soundcloud", positionMs = 126_000L))
            assertEquals(6, sessionPosts)

            // Once synced cleanly, next 15s tick stays quiet.
            fakeNowMs += 15_000L
            extension.trackerProgress(sampleDetails(extensionId = "soundcloud", positionMs = 141_000L))
            assertEquals(6, sessionPosts)

            // NaN Retry-After falls back safely to default 5s cooldown instead of 0ms or NaN.
            return429 = true
            retryAfterHeader = "NaN"
            retryAfterBody = """{}"""
            extension.playingChanged(sampleDetails(extensionId = "soundcloud", positionMs = 150_000L), isPlaying = true)
            assertEquals(7, sessionPosts)

            return429 = false
            fakeNowMs += 2_000L
            extension.trackerProgress(sampleDetails(extensionId = "soundcloud", positionMs = 152_000L))
            assertEquals(7, sessionPosts)

            fakeNowMs += 4_000L
            extension.trackerProgress(sampleDetails(extensionId = "soundcloud", positionMs = 156_000L))
            assertEquals(8, sessionPosts)
        }
    }

    private fun handleRateLimitAndKeepaliveRequest(
        req: EchoTestHttpRequest,
        return429: Boolean,
        retryAfterHeader: String,
        retryAfterBody: String,
        onPost: () -> Unit,
        onDelete: () -> Unit,
    ): EchoTestHttpResponse = when (req.url) {
        DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
            onPost()
            if (return429) {
                jsonResponse(
                    retryAfterBody,
                    statusCode = 429,
                    headers = mapOf("Retry-After" to listOf(retryAfterHeader)),
                )
            } else {
                jsonResponse("""{"token":"hs-10"}""")
            }
        }
        DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> {
            onDelete()
            jsonResponse("""{}""", 204)
        }
        else -> jsonResponse("""{}""", 404)
    }

    @Test
    fun clearSessionPreservesTokenOn503Records429On401RetryAndReportsClearActionFeedback() = runTest(timeout = 30.seconds) {
        var fakeNowMs = 5_000_000L
        var deleteAttempt = 0
        val deletedTokens = mutableListOf<String>()
        var postCount = 0

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            handleClearSessionRetryRequest(
                req = req,
                nextDeleteAttempt = { ++deleteAttempt },
                onDeletedToken = { deletedTokens += it },
                onPost = { postCount++ },
            )
        }

        createDiscordRpcExtension(nowMs = { fakeNowMs }).test(
            start = true,
            configure = {
                account(
                    account = Account(id = "20", name = "ClearUser"),
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "acc-20",
                        DiscordAuthManager.SECRET_REFRESH_TOKEN to "ref-20",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                    active = false,
                )
                configureDiscord(httpHandler = handler)
            },
        ) {
            // While signed out, clear_presence reports not signed in.
            extension.invokeSettingAction("clear_presence")
            assertEquals("Not signed in to Discord", messages.last().text)

            accounts.select("20")
            extension.playingChanged(sampleDetails(), isPlaying = true)
            assertEquals(1, postCount)

            // Attempt 1: 503 failure keeps activityToken intact and reports failure.
            extension.invokeSettingAction("clear_presence")
            assertEquals("Failed to clear Discord Rich Presence", messages.last().text)
            assertEquals(listOf("hs-clear-1"), deletedTokens)

            // Attempt 2: 401 -> refresh -> Attempt 3: 429 records rate-limit cooldown and keeps activityToken.
            extension.invokeSettingAction("clear_presence")
            assertEquals("Failed to clear Discord Rich Presence", messages.last().text)
            assertEquals(listOf("hs-clear-1", "hs-clear-1", "hs-clear-1"), deletedTokens)

            // Rate limit recorded from 401-retry path blocks immediate publishActivity.
            extension.playingChanged(sampleDetails(positionMs = 20_000L), isPlaying = true)
            assertEquals(1, postCount)

            // Attempt 4: 204 succeeds with preserved token and reports cleared.
            fakeNowMs += 25_000L
            extension.invokeSettingAction("clear_presence")
            assertEquals("Discord Rich Presence cleared", messages.last().text)
            assertEquals(4, deletedTokens.size)
            assertTrue(deletedTokens.all { it == "hs-clear-1" })
        }
    }

    private fun handleClearSessionRetryRequest(
        req: EchoTestHttpRequest,
        nextDeleteAttempt: () -> Int,
        onDeletedToken: (String) -> Unit,
        onPost: () -> Unit,
    ): EchoTestHttpResponse = when (req.url) {
        DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
            onPost()
            jsonResponse("""{"token":"hs-clear-1"}""")
        }
        DiscordAuthManager.OAUTH_TOKEN_URL -> {
            jsonResponse("""{"access_token":"acc-20-fresh","expires_in":3600,"refresh_token":"ref-20-fresh"}""")
        }
        DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> {
            val tok = json.decodeFromString<JsonObject>(req.bodyAsText())["token"]!!.jsonPrimitive.content
            onDeletedToken(tok)
            when (nextDeleteAttempt()) {
                1 -> jsonResponse("""{"message":"unavailable"}""", 503)
                2 -> jsonResponse("""{"message":"unauthorized"}""", 401)
                3 -> jsonResponse("""{"retry_after":20.0}""", 429, headers = mapOf("Retry-After" to listOf("20")))
                else -> jsonResponse("""{}""", 204)
            }
        }
        else -> jsonResponse("""{}""", 404)
    }

    @Test
    fun isPublicHttpUrlAndMimeSanitizationRejectPrivateAddressesAndHeaderInjection() {
        val privateUrls = listOf(
            "https://[::1]/cover.png",
            "http://[::]/cover.png",
            "http://[fc00::1]/cover.png",
            "http://[fd12:3456::1]:8080/cover.png",
            "http://[fe80::1]/cover.png",
            "http://[::ffff:127.0.0.1]/cover.png",
            "http://[::ffff:192.168.1.5]/cover.png",
            "http://172.16.0.1/cover.png",
            "http://172.31.255.254:8080/cover.png",
            "http://192.168.1.1/cover.png",
            "http://10.0.0.5/cover.png",
            "http://127.0.0.2/cover.png",
            "http://169.254.169.254/latest",
            "http://100.64.0.1/cover.png",
            "http://0.0.0.0/cover.png",
            "http://nas.local/cover.png",
            "http://app.localhost/cover.png",
            "http://localhost?x=1",
            "http://user:pass@localhost:8080/cover.png",
            "http://intranet/cover.png",
        )
        for (url in privateUrls) {
            assertFalse(ImageUploader.isPublicHttpUrl(url), "Expected non-public: $url")
        }

        val publicUrls = listOf(
            "https://cdn.example.com/cover.jpg",
            "http://172.32.0.1/cover.png",
            "https://1.1.1.1/cover.png",
            "https://[2606:4700::1111]/cover.png",
        )
        for (url in publicUrls) {
            assertTrue(ImageUploader.isPublicHttpUrl(url), "Expected public: $url")
        }

        assertEquals("image/jpeg", ImageUploader.sanitizeMimeType("image/jpeg; charset=utf-8"))
        assertEquals("image/png", ImageUploader.sanitizeMimeType("image/png\r\nX-Evil: 1"))
        assertEquals("image/png", ImageUploader.sanitizeMimeType("text/plain"))
        assertEquals("image/png", ImageUploader.sanitizeMimeType(null))
    }

    @Test
    fun activityBuilderHandlesDurationFallbackPositionClampBlankFirstArtistAndCoverFallback() = runTest(timeout = 30.seconds) {
        val fakeNowMs = 1_000_000L
        val postedPayloads = mutableListOf<JsonObject>()

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            when (req.url) {
                DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
                    postedPayloads += json.decodeFromString<JsonObject>(req.bodyAsText())
                    jsonResponse("""{"token":"hs-edge"}""")
                }
                DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> jsonResponse("""{}""", 204)
                else -> jsonResponse("""{}""", 404)
            }
        }

        createDiscordRpcExtension(nowMs = { fakeNowMs }).test(
            start = true,
            configure = {
                account(
                    account = Account(id = "30", name = "EdgeUser"),
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "acc-30",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                )
                setting("activity_name", "artist")
                setting("use_music_url", true)
                setting("selected_buttons", setOf("artist", "try_echo"))
                configureDiscord(httpHandler = handler)
            },
        ) {
            val albumWithCover = album("al-edge", "Fallback Album") {
                cover = "https://cdn.example.com/album-fallback.jpg".toImageSource()
            }
            val edgeTrack = track("tr-edge", "Edge Song") {
                artist("ar-blank", "   ")
                artist("ar-real", "Real Artist")
                album = albumWithCover
                cover = ImageSource.Uri("content://local/unresolvable")
                durationMs = 180_000L
            }
            val edgeDetails = TrackPlaybackDetails(
                extensionId = "soundcloud",
                track = edgeTrack,
                context = PlaybackContext.Media(albumWithCover),
                positionMs = 250_000L,
                durationMs = 0L,
            )

            extension.playingChanged(edgeDetails, isPlaying = true)
            assertEquals(1, postedPayloads.size)

            val activity = postedPayloads[0]["activities"]!!.jsonArray.single().jsonObject
            assertEquals("Real Artist", activity["name"]!!.jsonPrimitive.content)
            assertEquals("Real Artist", activity["state"]!!.jsonPrimitive.content)
            assertEquals("https://soundcloud.com/ar-real", activity["state_url"]!!.jsonPrimitive.content)

            val assets = activity["assets"]!!.jsonObject
            assertEquals("https://cdn.example.com/album-fallback.jpg", assets["large_image"]!!.jsonPrimitive.content)

            val timestamps = activity["timestamps"]!!.jsonObject
            val start = timestamps["start"]!!.jsonPrimitive.long
            val end = timestamps["end"]!!.jsonPrimitive.long
            assertEquals(820_000L, start)
            assertEquals(1_000_000L, end)
            assertTrue(end >= fakeNowMs)

            val buttons = activity["buttons"]!!.jsonArray
            assertEquals("Real Artist", buttons[0].jsonObject["label"]!!.jsonPrimitive.content)
            assertEquals("https://soundcloud.com/ar-real", buttons[0].jsonObject["url"]!!.jsonPrimitive.content)
        }
    }

    private fun countingShareSibling(onShare: () -> Unit) = extension {
        home {
            feed {
                page { _, _ -> emptyList<FeedItem>().toFeedPage() }
            }
        }
        actions {
            share { item ->
                onShare()
                when (item) {
                    is Track -> "https://music.youtube.com/watch?v=${item.id}"
                    is Album -> "https://music.youtube.com/browse/${item.id}"
                    is Artist -> "https://music.youtube.com/channel/${item.id}"
                    else -> "https://music.youtube.com/"
                }
            }
        }
    }

    @Test
    fun useMusicUrlFallsBackToEchoShareLinkWhenExtensionHasNoShareCapabilityAndCachesResolvedUrls() = runTest(timeout = 30.seconds) {
        var shareCallCount = 0
        val countingSibling = countingShareSibling { shareCallCount++ }
        val postedPayloads = mutableListOf<JsonObject>()
        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            when (req.url) {
                DiscordRpcClient.HEADLESS_SESSIONS_URL -> {
                    postedPayloads += json.parseToJsonElement(req.bodyAsText()).jsonObject
                    jsonResponse("""{"token":"hs-share-${postedPayloads.size}"}""")
                }
                else -> jsonResponse("""{}""", 404)
            }
        }

        discordrpc.test(
            start = true,
            configure = {
                account(
                    account = Account(id = "31", name = "ShareUser"),
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "acc-31",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                )
                setting("use_music_url", true)
                configureDiscord(httpHandler = handler)
                siblingExtension(id = "ytm", definition = countingSibling, name = "YouTube Music")
            },
        ) {
            val ytmDetails = sampleDetails(extensionId = "ytm", trackId = "dQw4w9WgXcQ")
            extension.playingChanged(ytmDetails, isPlaying = true)
            extension.playingChanged(ytmDetails, isPlaying = false)

            assertEquals(3, shareCallCount)
            val ytmActivity = postedPayloads[0]["activities"]!!.jsonArray.single().jsonObject
            assertEquals(
                "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
                ytmActivity["details_url"]!!.jsonPrimitive.content,
            )
            assertEquals(
                "https://music.youtube.com/channel/nova",
                ytmActivity["state_url"]!!.jsonPrimitive.content,
            )
            assertEquals(
                "https://music.youtube.com/browse/night-drive",
                ytmActivity["assets"]!!.jsonObject["large_url"]!!.jsonPrimitive.content,
            )
            assertEquals(
                "Listen",
                ytmActivity["buttons"]!!.jsonArray[0].jsonObject["label"]!!.jsonPrimitive.content,
            )

            val fallbackDetails = sampleDetails(extensionId = "local_only", trackId = "file-1")
            extension.playingChanged(fallbackDetails, isPlaying = true)
            val fallbackActivity = postedPayloads[2]["activities"]!!.jsonArray.single().jsonObject
            assertEquals(
                "https://echo.brahmkshatriya.dev/share/local_only/track/file-1",
                fallbackActivity["details_url"]!!.jsonPrimitive.content,
            )
            assertEquals(
                "Play on Echo",
                fallbackActivity["buttons"]!!.jsonArray[0].jsonObject["label"]!!.jsonPrimitive.content,
            )
        }
    }

    @Test
    fun textAndUrlSanitizersStripControlCharsPreserveSurrogatePairsAndRejectHostlessUrls() {
        assertEquals("HiThere", sanitizeDiscordText("Hi\r\n\u0000There\u007F"))
        assertNull(sanitizeDiscordText("\r\n\u0000\u007F"))

        val truncatedBeforeEmoji = sanitizeDiscordText("abc🎵xy", maxLength = 5)
        assertEquals("abc…", truncatedBeforeEmoji)
        assertTrue(truncatedBeforeEmoji!!.none { it.isHighSurrogate() || it.isLowSurrogate() })

        val keptWholeEmoji = sanitizeDiscordText("abc🎵xy", maxLength = 6)
        assertEquals("abc🎵…", keptWholeEmoji)

        assertNull(sanitizeDiscordUrl("https://"))
        assertNull(sanitizeDiscordUrl("https:///foo"))
        assertNull(sanitizeDiscordUrl("https://?q=1"))
        assertNull(sanitizeDiscordUrl("https://:8080/foo"))
        assertNull(sanitizeDiscordUrl("https://user@/foo"))
        assertNull(sanitizeDiscordUrl("https://example.com\n/foo"))
        assertNull(sanitizeDiscordUrl("https://example.com/\u007F"))
        assertNull(sanitizeDiscordUrl("ftp://example.com/a"))
        assertEquals("https://example.com/ok", sanitizeDiscordUrl("https://example.com/ok"))
    }

    @Test
    fun reencodesCoversTo256pxJpegBeforeTmpFilesUploadAndFallsBackOnError() = runTest(timeout = 30.seconds) {
        val observedOptions = mutableListOf<ImageEncodeOptions>()
        val uploadedBodies = mutableListOf<String>()
        var failReencode = false
        var uploadCounter = 0

        val handler: suspend (EchoTestHttpRequest) -> EchoTestHttpResponse = { req ->
            when (req.url) {
                ImageUploader.TMPFILES_UPLOAD_URL -> {
                    uploadCounter++
                    uploadedBodies += req.bodyAsText()
                    jsonResponse("""{"status":"success","data":{"url":"https://tmpfiles.org/50$uploadCounter/cover.jpg"}}""")
                }
                "https://protected.example/art.png" -> {
                    bytesResponse("RAW-PNG-BYTES".encodeToByteArray(), contentType = "image/png")
                }
                DiscordRpcClient.HEADLESS_SESSIONS_URL -> jsonResponse("""{"token":"hs-reencode"}""")
                DiscordRpcClient.HEADLESS_SESSIONS_DELETE_URL -> jsonResponse("""{}""", 204)
                else -> jsonResponse("""{}""", 404)
            }
        }

        discordrpc.test(
            start = true,
            configure = {
                account(
                    account = Account(id = "44", name = "ReencodeUser"),
                    secrets = mapOf(
                        DiscordAuthManager.SECRET_ACCESS_TOKEN to "acc-44",
                        DiscordAuthManager.SECRET_EXPIRES_AT_MS to "9999999999999",
                    ),
                )
                imageProcessor { _, options ->
                    observedOptions += options
                    if (failReencode) {
                        throw EchoError.Custom("invalid-image", "corrupt cover").asException()
                    }
                    EncodedImage(
                        bytes = "SMALL-JPEG".encodeToByteArray(),
                        mimeType = ImageFormat.Jpeg.mimeType,
                        width = 256,
                        height = 256,
                    )
                }
                configureDiscord(httpHandler = handler)
            },
        ) {
            val localPng = ImageSource.Bytes("HUGE-PNG-DATA".encodeToByteArray(), mimeType = "image/png")
            extension.playingChanged(sampleDetails(cover = localPng), isPlaying = true)
            // Repeat update hits the uploader cache without re-encoding or re-uploading.
            extension.playingChanged(sampleDetails(cover = localPng), isPlaying = false)

            assertEquals(1, observedOptions.size)
            assertEquals(ImageFormat.Jpeg, observedOptions[0].format)
            assertEquals(ImageUploader.COVER_MAX_HEIGHT_PX, observedOptions[0].maxHeight)
            assertNull(observedOptions[0].maxWidth)
            assertEquals(ImageUploader.COVER_JPEG_QUALITY, observedOptions[0].quality)
            assertEquals(1, uploadedBodies.size)
            assertTrue(uploadedBodies[0].contains("filename=\"cover.jpg\""))
            assertTrue(uploadedBodies[0].contains("Content-Type: image/jpeg\r\n\r\n"))
            assertTrue(uploadedBodies[0].contains("SMALL-JPEG"))

            // Header-protected URL cover also gets downloaded, resized to 256px JPEG, and uploaded.
            val protectedCover = ImageSource.Url(
                url = "https://protected.example/art.png",
                headers = mapOf("Authorization" to "Bearer secret"),
            )
            extension.playingChanged(sampleDetails(cover = protectedCover), isPlaying = true)
            assertEquals(2, observedOptions.size)
            assertEquals(2, uploadedBodies.size)
            assertTrue(uploadedBodies[1].contains("filename=\"cover.jpg\""))
            assertTrue(uploadedBodies[1].contains("SMALL-JPEG"))

            // Public HTTP URL cover bypasses both download and re-encoding.
            extension.playingChanged(
                sampleDetails(cover = "https://cdn.example.com/public.png".toImageSource()),
                isPlaying = true,
            )
            assertEquals(2, observedOptions.size)
            assertEquals(2, uploadedBodies.size)

            // If host re-encoding fails, fall back cleanly to uploading original bytes.
            failReencode = true
            val fallbackCover = ImageSource.Bytes("FALLBACK-PNG".encodeToByteArray(), mimeType = "image/png")
            extension.playingChanged(sampleDetails(cover = fallbackCover), isPlaying = true)
            assertEquals(3, observedOptions.size)
            assertEquals(3, uploadedBodies.size)
            assertTrue(uploadedBodies[2].contains("filename=\"cover.png\""))
            assertTrue(uploadedBodies[2].contains("Content-Type: image/png\r\n\r\n"))
            assertTrue(uploadedBodies[2].contains("FALLBACK-PNG"))
        }
    }
}
