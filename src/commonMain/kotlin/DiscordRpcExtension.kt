package dev.brahmkshatriya.echo.extension.discord

import dev.brahmkshatriya.echo.Extension
import dev.brahmkshatriya.echo.dsl.ExtensionDefinition
import dev.brahmkshatriya.echo.dsl.SettingProperty
import dev.brahmkshatriya.echo.dsl.extension
import dev.brahmkshatriya.echo.models.ChoiceOption
import dev.brahmkshatriya.echo.models.EchoUiActionResponse
import dev.brahmkshatriya.echo.models.TrackPlaybackDetails
import dev.brahmkshatriya.echo.models.TrackerScope
import dev.brahmkshatriya.echo.models.UiButtonStyle
import dev.brahmkshatriya.echo.models.WebProfile
import kotlin.time.Clock
import kotlinx.serialization.json.Json

private class DiscordAppearanceSettings(
    val activityType: SettingProperty<String>,
    val activityName: SettingProperty<String>,
    val statusDisplay: SettingProperty<String>,
    val showEchoIcon: SettingProperty<Boolean>,
    val selectedButtons: SettingProperty<Set<String>>,
    val button1Label: SettingProperty<String>,
    val button1Url: SettingProperty<String>,
    val button2Label: SettingProperty<String>,
    val button2Url: SettingProperty<String>,
)

private class DiscordBehaviorSettings(
    val pauseBehavior: SettingProperty<String>,
    val useMusicUrl: SettingProperty<Boolean>,
    val disabledExtensions: SettingProperty<Set<String>>,
)

@Extension("discordrpc")
val discordrpc: ExtensionDefinition = createDiscordRpcExtension()

internal fun createDiscordRpcExtension(
    nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
): ExtensionDefinition = extension {
    val authManager = DiscordAuthManager(
        http = http,
        accounts = accounts,
        log = log,
        nowMs = nowMs,
    )
    val imageUploader = ImageUploader(http = http, log = log, nowMs = nowMs)
    val activityBuilder = DiscordActivityBuilder(
        platformKind = info.platform,
        extensions = extensions,
        imageUploader = imageUploader,
    )
    val rpcClient = DiscordRpcClient(
        http = http,
        auth = authManager,
        log = log,
        nowMs = nowMs,
    )

    var latestDetails: TrackPlaybackDetails? = null
    var latestIsPlaying = false
    var dirty = false
    var lastSyncedAtMs = 0L

    val appearance = settings.category("looks", "Appearance") {
        val typeSetting by choice(
            key = "activity_type",
            title = "Activity Type",
            options = ActivityType.entries.map { ChoiceOption(it.key, it.label) },
            default = ActivityType.Listening.key,
            summary = "How the Discord activity header is displayed.",
        )
        val nameSetting by choice(
            key = "activity_name",
            title = "Activity Name",
            options = listOf(
                ChoiceOption("echo", DiscordActivityBuilder.APP_NAME),
                ChoiceOption("extension", "Extension Name"),
                ChoiceOption("context", "Album / Playlist Name"),
                ChoiceOption("artist", "Artist Name"),
            ),
            default = "echo",
            summary = "Title shown in \"Listening to [...]\".",
        )
        val statusSetting by choice(
            key = "status_display_type",
            title = "Status Display Type",
            options = listOf(
                ChoiceOption("activity", "Show Activity Name"),
                ChoiceOption("artist", "Show Artist Name"),
                ChoiceOption("track", "Show Track Name"),
            ),
            default = "artist",
            summary = "Controls what Discord highlights in compact member lists.",
        )
        val echoIconSetting by switch(
            key = "show_echo_icon",
            title = "Show Echo Icon",
            default = true,
            summary = "Show small Echo play/pause badge on the artwork.",
        )
        val buttonOptions = listOf(
            ChoiceOption("play", "Play on Echo"),
            ChoiceOption("artist", "Song Artist"),
            ChoiceOption("album", "Album"),
            ChoiceOption("custom_1", "Custom Button 1"),
            ChoiceOption("custom_2", "Custom Button 2"),
            ChoiceOption("try_echo", "Try Echo"),
        )
        val defaultButtons = setOf("play", "try_echo")
        lateinit var buttonsSetting: SettingProperty<Set<String>>
        lateinit var button1Label: SettingProperty<String>
        lateinit var button1Url: SettingProperty<String>
        lateinit var button2Label: SettingProperty<String>
        lateinit var button2Url: SettingProperty<String>
        page(
            key = "rpc_buttons",
            title = "RPC Buttons",
            summary = "Buttons attached to your Discord status (Discord displays at most 2).",
        ) {
            custom(
                key = "rpc_buttons_config",
                title = "Active Buttons",
                summary = "Toggle which buttons appear on Discord.",
            ) {
                val selected by state(
                    key = "selected_buttons",
                    default = defaultButtons,
                    encode = { Json.encodeToString(it) },
                    decode = { raw ->
                        try {
                            Json.decodeFromString<Set<String>>(raw)
                        } catch (_: Throwable) {
                            defaultButtons
                        }
                    },
                )
                val label1 by state(key = "custom_button_1_label", default = "")
                val url1 by state(key = "custom_button_1_url", default = "")
                val label2 by state(key = "custom_button_2_label", default = "")
                val url2 by state(key = "custom_button_2_url", default = "")
                buttonsSetting = selected
                button1Label = label1
                button1Url = url1
                button2Label = label2
                button2Url = url2

                render {
                    val active = selected.value
                    val showCustom1 = "custom_1" in active
                    val showCustom2 = "custom_2" in active
                    column(spacingDp = 8) {
                        for (option in buttonOptions) {
                            card {
                                column(spacingDp = 8) {
                                    switchRow(
                                        title = option.label,
                                        subtitle = when (option.value) {
                                            "play" -> "Opens the track on Echo or the music provider."
                                            "artist" -> "Links to the track's primary artist."
                                            "album" -> "Links to the track's album."
                                            "custom_1", "custom_2" -> "Custom label and link."
                                            "try_echo" -> "Links to Echo on GitHub."
                                            else -> null
                                        },
                                        checked = option.value in active,
                                        actionId = "toggle_${option.value}",
                                    )
                                    if (option.value == "custom_1" && showCustom1) {
                                        divider()
                                        textField(
                                            key = "custom_button_1_label",
                                            label = "Label",
                                            value = label1.value,
                                            hint = "e.g. Last.fm (max 32 chars)",
                                        )
                                        textField(
                                            key = "custom_button_1_url",
                                            label = "URL",
                                            value = url1.value,
                                            hint = "https://example.com",
                                        )
                                    }
                                    if (option.value == "custom_2" && showCustom2) {
                                        divider()
                                        textField(
                                            key = "custom_button_2_label",
                                            label = "Label",
                                            value = label2.value,
                                            hint = "e.g. GitHub (max 32 chars)",
                                        )
                                        textField(
                                            key = "custom_button_2_url",
                                            label = "URL",
                                            value = url2.value,
                                            hint = "https://example.com",
                                        )
                                    }
                                }
                            }
                        }
                        if (showCustom1 || showCustom2) {
                            button(
                                label = "Save",
                                actionId = "save_custom_buttons",
                                style = UiButtonStyle.Tonal,
                                fillWidth = true,
                            )
                        }
                    }
                }

                onAction { actionId, _, values ->
                    values["custom_button_1_label"]?.let { if (it != label1.value) label1.set(it) }
                    values["custom_button_1_url"]?.let { if (it != url1.value) url1.set(it) }
                    values["custom_button_2_label"]?.let { if (it != label2.value) label2.set(it) }
                    values["custom_button_2_url"]?.let { if (it != url2.value) url2.set(it) }
                    if (actionId.startsWith("toggle_")) {
                        val buttonKey = actionId.removePrefix("toggle_")
                        val next = selected.value.toMutableSet()
                        if (!next.add(buttonKey)) {
                            next.remove(buttonKey)
                        }
                        selected.set(next)
                    }
                    EchoUiActionResponse(refresh = true)
                }
            }
        }
        DiscordAppearanceSettings(
            activityType = typeSetting,
            activityName = nameSetting,
            statusDisplay = statusSetting,
            showEchoIcon = echoIconSetting,
            selectedButtons = buttonsSetting,
            button1Label = button1Label,
            button1Url = button1Url,
            button2Label = button2Label,
            button2Url = button2Url,
        )
    }

    val behavior = settings.category("behavior", "Behavior") {
        val pauseSetting by choice(
            key = "pause_behavior",
            title = "When Paused",
            options = listOf(
                ChoiceOption("show_paused", "Show paused badge"),
                ChoiceOption("clear", "Clear presence immediately"),
            ),
            default = "show_paused",
            summary = "Choose whether to keep a paused badge or clear Discord Rich Presence on pause.",
        )
        val musicUrlSetting by switch(
            key = "use_music_url",
            title = "Use Music URL instead of Echo Link",
            default = false,
            summary = "Prefer the track's external provider URL over echo.brahmkshatriya.dev links when available.",
        )
        val disabledSetting by extensionPicker(
            key = "disabled_extensions",
            title = "Disable for Extensions",
            contentOnly = true,
            summary = "Choose music extensions to hide from Discord Rich Presence.",
        )

        action(
            key = "clear_presence",
            title = "Clear Discord Presence",
            summary = "Remove the active Echo status from Discord immediately.",
        ) {
            val activeAccount = authManager.currentAccount
            if (activeAccount == null) {
                this@extension.messages.show("Not signed in to Discord")
                return@action
            }
            if (!authManager.isSignedIn) {
                authManager.handleSessionExpired(activeAccount.id, forceReauth = true)
                return@action
            }
            val cleared = rpcClient.clearSession()
            if (cleared) {
                dirty = false
                lastSyncedAtMs = 0L
                this@extension.messages.show("Discord Rich Presence cleared")
            } else {
                dirty = true
                if (authManager.isSignedIn) {
                    this@extension.messages.show("Failed to clear Discord Rich Presence")
                }
            }
        }

        DiscordBehaviorSettings(
            pauseBehavior = pauseSetting,
            useMusicUrl = musicUrlSetting,
            disabledExtensions = disabledSetting,
        )
    }

    fun currentPreferences(): DiscordRpcPreferences = DiscordRpcPreferences(
        activityType = ActivityType.fromKey(appearance.activityType.value),
        activityNameMode = appearance.activityName.value,
        statusDisplayType = appearance.statusDisplay.value,
        showEchoIcon = appearance.showEchoIcon.value,
        selectedButtons = appearance.selectedButtons.value,
        useMusicUrl = behavior.useMusicUrl.value,
        pauseBehavior = behavior.pauseBehavior.value,
        disabledExtensions = behavior.disabledExtensions.value,
        customButton1 = CustomButtonConfig(
            label = appearance.button1Label.value,
            url = appearance.button1Url.value,
        ),
        customButton2 = CustomButtonConfig(
            label = appearance.button2Label.value,
            url = appearance.button2Url.value,
        ),
    )

    suspend fun clearActivePresence() {
        if (rpcClient.activityToken == null) {
            dirty = false
            return
        }
        val cleared = rpcClient.clearSession()
        dirty = !cleared
        if (cleared) {
            lastSyncedAtMs = 0L
        }
    }

    suspend fun syncPresence(details: TrackPlaybackDetails?, isPlaying: Boolean) {
        if (!authManager.isSignedIn) {
            authManager.requestReauthIfNeeded()
            return
        }
        if (details == null) {
            clearActivePresence()
            return
        }
        val prefs = currentPreferences()
        if (activityBuilder.isExtensionDisabled(details.extensionId, prefs)) {
            clearActivePresence()
            return
        }
        if (!isPlaying && prefs.pauseBehavior == "clear") {
            clearActivePresence()
            return
        }
        val now = nowMs()
        val activity = activityBuilder.build(
            details = details,
            isPlaying = isPlaying,
            nowMs = now,
            prefs = prefs,
        )
        val ok = rpcClient.publishActivity(activity)
        if (ok) {
            dirty = false
            lastSyncedAtMs = now
        } else {
            dirty = true
        }
    }

    settings.onChange { _, _ ->
        val current = latestDetails
        if (current != null && authManager.isSignedIn) {
            syncPresence(current, latestIsPlaying)
        }
    }

    auth {
        webLogin(
            id = "discord_login",
            label = "Sign in with Discord",
            initialUrl = DiscordAuthManager.DISCORD_LOGIN_URL,
        ) {
            profile = WebProfile.Ephemeral
            userScripts = listOf(DiscordAuthManager.TOKEN_CAPTURE_USER_SCRIPT)
            awaitPostMessage = true
            evaluateJsOnStop = DiscordAuthManager.TOKEN_READ_STOP_SCRIPT
            onComplete { webResult ->
                authManager.completeWebLogin(webResult) {
                    rpcClient.clearSession()
                    rpcClient.resetLocalSession(clearRateLimit = true)
                    dirty = false
                    lastSyncedAtMs = 0L
                }
            }
        }

        onAccountChanged { account, secrets ->
            val previousId = authManager.currentAccount?.id
            if (previousId != account?.id) {
                rpcClient.clearSession()
                rpcClient.resetLocalSession(clearRateLimit = account != null && previousId != null)
                dirty = false
                lastSyncedAtMs = 0L
            }
            authManager.onAccountChanged(account, secrets)
            if (account != null && latestDetails != null) {
                syncPresence(latestDetails, isPlaying = latestIsPlaying)
            }
        }
    }

    tracker {
        scope = TrackerScope.AllExtensions

        onTrackChanged { details ->
            if (details == null) {
                latestDetails = null
                latestIsPlaying = false
                syncPresence(null, isPlaying = false)
                return@onTrackChanged
            }
            val sameTrack = latestDetails?.extensionId == details.extensionId &&
                    latestDetails?.track?.id == details.track.id
            latestDetails = details
            if (!latestIsPlaying && sameTrack && !dirty) return@onTrackChanged
            syncPresence(details, isPlaying = latestIsPlaying)
        }

        onPlayingChanged { details, isPlaying ->
            if (details == null) {
                latestDetails = null
                latestIsPlaying = false
                syncPresence(null, isPlaying = false)
                return@onPlayingChanged
            }
            val samePausedState = !isPlaying &&
                    !latestIsPlaying &&
                    !dirty &&
                    latestDetails?.extensionId == details.extensionId &&
                    latestDetails?.track?.id == details.track.id
            latestDetails = details
            latestIsPlaying = isPlaying
            if (samePausedState) return@onPlayingChanged
            syncPresence(details, isPlaying = isPlaying)
        }

        onSeek { details ->
            latestDetails = details
            if (latestIsPlaying) {
                syncPresence(details, isPlaying = true)
            }
        }

        onProgress(intervalMs = DiscordRpcClient.PROGRESS_POLL_INTERVAL_MS) { details ->
            latestDetails = details
            if (!latestIsPlaying) return@onProgress
            val shouldRetryDirty = dirty && rpcClient.canAttemptSyncNow()
            val keepaliveDue = !dirty &&
                    (lastSyncedAtMs == 0L || nowMs() - lastSyncedAtMs >= DiscordRpcClient.KEEPALIVE_INTERVAL_MS)
            if (shouldRetryDirty || keepaliveDue) {
                syncPresence(details, isPlaying = true)
            }
        }
    }

    onStop {
        rpcClient.clearSession()
    }
}
