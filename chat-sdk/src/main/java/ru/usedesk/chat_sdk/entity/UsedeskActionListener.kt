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
        val oldIds = hashSetOf<MessageId>()
        oldMessages.forEachIndexed { index, message ->
            val part = message.partKey()
            oldIndices.getOrPut(part) { ArrayDeque(1) }.addLast(index)
            oldIds.add(part.messageId)
        }

        val matched = BooleanArray(oldMessages.size)
        val newMessages = mutableListOf<UsedeskMessage>()
        val updatedMessages = mutableListOf<UsedeskMessage>()
        val newClientLocalIds = hashSetOf<String>()
        for (message in newModel.messages) {
            (message as? UsedeskMessageOwner.Client)?.localId?.let(newClientLocalIds::add)
            val part = message.partKey()
            val index = oldIndices[part]?.removeFirstOrNull()
            if (index != null) {
                matched[index] = true
                if (oldMessages[index] != message) {
                    updatedMessages.add(message)
                }
            } else if (part.messageId in oldIds) {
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

internal data class MessageId(
    val id: String,
    val operatorCommentId: String?
)

private data class MessagePartKey(
    val messageId: MessageId,
    val type: Class<out UsedeskMessage>,
    val imageUrl: String?
)

internal val UsedeskMessage.messageId: MessageId get() = MessageId(id, operatorCommentId)

private fun UsedeskMessage.partKey() = MessagePartKey(
    messageId,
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
