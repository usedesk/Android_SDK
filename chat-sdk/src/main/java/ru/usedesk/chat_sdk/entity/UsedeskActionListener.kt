package ru.usedesk.chat_sdk.entity

import androidx.annotation.WorkerThread
import ru.usedesk.chat_sdk.domain.UsedeskChat

interface UsedeskActionListener {
    @WorkerThread
    fun onModel(
        model: UsedeskChat.Model,
        newMessages: List<UsedeskMessage>,
        updatedMessages: List<UsedeskMessage>,
        removedMessages: List<UsedeskMessage>
    ) = Unit

    @WorkerThread
    fun onException(usedeskException: Exception) = Unit

    @WorkerThread
    fun onModelUpdated(
        oldModel: UsedeskChat.Model?,
        newModel: UsedeskChat.Model
    ) {
        if (oldModel?.inited != true || oldModel.messages == newModel.messages) {
            onModel(newModel, emptyList(), emptyList(), emptyList())
            return
        }

        val oldMessages = oldModel.messages
        val oldIndices = mutableMapOf<MessagePartKey, ArrayDeque<Int>>()
        val oldIds = hashSetOf<String>()
        oldMessages.forEachIndexed { index, message ->
            oldIndices.getOrPut(message.partKey()) { ArrayDeque(1) }.addLast(index)
            oldIds.add(message.id)
        }

        val matched = BooleanArray(oldMessages.size)
        val newMessages = mutableListOf<UsedeskMessage>()
        val updatedMessages = mutableListOf<UsedeskMessage>()
        val newClientLocalIds = hashSetOf<String>()
        for (message in newModel.messages) {
            (message as? UsedeskMessageOwner.Client)?.localId?.let(newClientLocalIds::add)
            val index = oldIndices[message.partKey()]?.removeFirstOrNull()
            if (index != null) {
                matched[index] = true
                if (oldMessages[index] != message) {
                    updatedMessages.add(message)
                }
            } else if (message.id in oldIds) {
                updatedMessages.add(message)
            } else {
                newMessages.add(message)
            }
        }

        val removedMessages = oldMessages.filterIndexed { index, message ->
            !matched[index] && (message as? UsedeskMessageOwner.Client)?.localId !in newClientLocalIds
        }
        onModel(newModel, newMessages, updatedMessages, removedMessages)
    }
}

private data class MessagePartKey(
    val id: String,
    val type: Class<out UsedeskMessage>,
    val imageUrl: String?
)

private fun UsedeskMessage.partKey() = MessagePartKey(
    id,
    javaClass,
    (this as? UsedeskMessageAgentImage)?.file?.content
)

@Deprecated(
    message = "Use ru.usedesk.chat_sdk.entity.UsedeskActionListener",
    replaceWith = ReplaceWith(
        "UsedeskActionListener",
        "ru.usedesk.chat_sdk.entity.UsedeskActionListener"
    )
)
typealias IUsedeskActionListener = UsedeskActionListener
