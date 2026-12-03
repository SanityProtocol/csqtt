package com.csqtt.client

internal enum class ConnectionStartBlocker(val message: String) {
    Link("нужна корректная ссылка CSQTT"),
    Server("не указан корректный адрес сервера"),
    Port("указан некорректный порт сервера"),
    Password("не указан пароль подключения"),
    StoredSecret("не удалось прочитать сохранённый пароль подключения; введите его заново"),
    Hashes("нет действующих VK хешей"),
    /** VK lets only a signed-in account into its calls (card p3-vk-account-entry): the phone holds none, or none is selected. */
    Account("нет аккаунта VK"),
}

internal object ConnectionStartPolicy {
    fun blocker(
        linkMode: Boolean,
        linkValid: Boolean,
        peerValid: Boolean,
        peerPortValid: Boolean,
        connectionPasswordSet: Boolean,
        connectionPasswordReadable: Boolean = true,
        hashesReady: Boolean,
    ): ConnectionStartBlocker? {
        if (!hashesReady) return ConnectionStartBlocker.Hashes
        if (linkMode) return if (linkValid) null else ConnectionStartBlocker.Link
        if (!peerValid) return ConnectionStartBlocker.Server
        if (!peerPortValid) return ConnectionStartBlocker.Port
        return null
    }
}
