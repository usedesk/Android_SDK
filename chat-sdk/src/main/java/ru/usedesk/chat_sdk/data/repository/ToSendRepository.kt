package ru.usedesk.chat_sdk.data.repository

import android.net.Uri
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.consumeAsFlow
import ru.usedesk.chat_sdk.di.chat.ChatScope
import ru.usedesk.chat_sdk.entity.UsedeskFileInfo
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientText
import ru.usedesk.chat_sdk.entity.UsedeskMessageOwner
import javax.inject.Inject

@ChatScope
internal class ToSendRepository @Inject constructor() {
    private val queue = Channel<ToSend>(Channel.UNLIMITED)
    val toSendFlow = queue.consumeAsFlow()

    private val _toSendTextFlow = MutableSharedFlow<UsedeskMessageClientText>()
    val toSendTextFlow: SharedFlow<UsedeskMessageClientText> = _toSendTextFlow.asSharedFlow()

    private val _toSendFileFlow = MutableSharedFlow<UsedeskMessage.File>()
    val toSendFileFlow: SharedFlow<UsedeskMessage.File> = _toSendFileFlow.asSharedFlow()

    fun addToSend(toSend: ToSend) {
        queue.trySend(toSend)
    }

    suspend fun toSendText(text: UsedeskMessageClientText) {
        _toSendTextFlow.emit(text)
    }

    suspend fun toSendFile(text: UsedeskMessage.File) {
        _toSendFileFlow.emit(text)
    }
}

internal sealed interface ToSend {
    class Draft(val messages: Deferred<List<QueuedMessage>>) : ToSend

    class Text(
        val text: String,
        val localId: String?
    ) : ToSend

    class File(
        val file: UsedeskFileInfo,
        val localId: String?
    ) : ToSend
}

internal class QueuedMessage(val message: UsedeskMessageOwner.Client, val copy: Deferred<Uri?>? = null)
