plugins {
    id("dev.brahmkshatriya.echo.wasm") version "1.0.0"
}

echoExtensionRepo {
    packageId = "dev.brahmkshatriya.echo.extension.discord"
    version = "1.0.1"
    versionCode = 101
    minEchoVersion = "0.1.0"
    author("Shivam", "https://github.com/brahmkshatriya")
    repoUrl = "https://github.com/brahmkshatriya/echo-discord"
    license = "GPL-3.0"

    extension("discordrpc") {
        name = "Discord RPC"
        description = "Shows your currently playing Echo track as Discord Rich Presence via Discord's v10 Headless Sessions API."
        icon = "icon.png"
        tags("tracker", "discord", "rpc")

        permissions {
            http("*")
            webView("discord.com", "*.discord.com")
            credentials()
            extensions()
        }
    }
}
