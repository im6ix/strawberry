package ai.strawberry.store

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** In-process bus telling the foreground UI when a background run saved a chat message. */
class ChatEvents {
    private val _changed = MutableSharedFlow<Long>(extraBufferCapacity = 32)
    val changed: SharedFlow<Long> = _changed.asSharedFlow()

    fun notifyChanged(chatId: Long) {
        _changed.tryEmit(chatId)
    }
}
