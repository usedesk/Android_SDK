
package ru.usedesk.chat_gui.showfile

import ru.usedesk.chat_sdk.UsedeskChatSdk
import ru.usedesk.chat_sdk.domain.UsedeskChat
import ru.usedesk.chat_sdk.entity.UsedeskActionListener
import ru.usedesk.chat_sdk.entity.UsedeskFile
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageOwner
import ru.usedesk.common_gui.UsedeskViewModel
import ru.usedesk.common_sdk.entity.UsedeskEvent

internal class ShowFileViewModel : UsedeskViewModel<ShowFileViewModel.Model>(Model()),
    UsedeskActionListener {

    private val chat = UsedeskChatSdk.getInstance()

    fun setFile(file: UsedeskFile) {
        if (modelFlow.value.file != null || modelFlow.value.close != null) return
        setModel { copy(file = file) }
        chat?.addActionListener(this)
    }

    override fun onModel(
        model: UsedeskChat.Model,
        newMessages: List<UsedeskMessage>,
        updatedMessages: List<UsedeskMessage>,
        removedMessages: List<UsedeskMessage>
    ) {
        val state = modelFlow.value
        val opened = state.source
        if (opened == null) {
            val files = model.messages.asSequence().filterIsInstance<UsedeskMessage.File>()
            val source = files.firstOrNull { it.file === state.file }
                ?: files.singleOrNull { it.file == state.file }
            if (source is UsedeskMessageOwner.Agent) {
                setModel { copy(source = source) }
            } else {
                chat?.removeActionListener(this)
            }
            return
        }
        if (state.close != null || removedMessages.isEmpty()) return

        fun matches(message: UsedeskMessage) = message is UsedeskMessage.File &&
            message is UsedeskMessageOwner.Agent && message.id == opened.id &&
            message.file.content == opened.file.content

        if (removedMessages.any { it === opened } ||
            removedMessages.any(::matches) && model.messages.none(::matches)
        ) {
            setModel { copy(file = null, close = UsedeskEvent(Unit)) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        if (chat == null || modelFlow.value.source == null) return
        chat.removeActionListener(this)
        if (chat === UsedeskChatSdk.getInstance()) UsedeskChatSdk.release(false)
    }

    fun onLoaded(success: Boolean) {
        setModel { copy(error = !success) }
    }

    fun onImageClick() {
        setModel { copy(panelShow = !panelShow) }
    }

    fun onRetryPreview() {
        setModel { copy(error = false) }
    }

    data class Model(
        val file: UsedeskFile? = null,
        val source: UsedeskMessage.File? = null,
        val error: Boolean = false,
        val panelShow: Boolean = true,
        val close: UsedeskEvent<Unit>? = null
    )
}