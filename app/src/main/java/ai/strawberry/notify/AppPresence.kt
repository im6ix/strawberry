package ai.strawberry.notify

/** Foreground screen state used to suppress notifications for the chat already on screen. */
class AppPresence {
    @Volatile private var foreground = false
    @Volatile private var activeChat: Long? = null

    fun setForeground(value: Boolean) {
        foreground = value
    }

    fun isForeground(): Boolean = foreground

    fun setActiveChat(chatId: Long?) {
        activeChat = chatId
    }

    fun shouldNotify(chatId: Long): Boolean = !(foreground && activeChat == chatId)
}
