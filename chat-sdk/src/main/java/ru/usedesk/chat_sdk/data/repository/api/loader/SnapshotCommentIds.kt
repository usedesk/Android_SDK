package ru.usedesk.chat_sdk.data.repository.api.loader

import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.AddMessage
import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.AddMessage.Message

internal data class SnapshotOwner(val id: String, val confirmed: Boolean)

internal fun List<Message?>.withSnapshotCommentIds(knownOwner: (Message) -> SnapshotOwner? = { null }): List<Message?> {
    var result: MutableList<Message?>? = null
    var body: Message? = null
    for (index in indices.reversed()) {
        val row = this[index]
        if (row?.type != AddMessage.TYPE_OPERATOR_TO_CLIENT) {
            body = null
            continue
        }
        val file = row.file
        if (file == null) {
            body = row
            continue
        }
        if (row.id == null || row.id != file.fileId || !row.text.isNullOrEmpty() || row.explicitCommentId != null) {
            body = null
            continue
        }
        if (body != null && !row.belongsToSameReplyAs(body)) body = null
        val known = knownOwner(row)
        val parent = known?.takeIf { it.confirmed }?.id ?: body?.commentId ?: known?.id ?: row.id
        if (result == null) result = toMutableList()
        result[index] = row.copy(id = parent).also { it.inferredOwner = known?.confirmed != true }
    }
    return result ?: this
}

private fun Message.belongsToSameReplyAs(body: Message): Boolean {
    if (createdAt == null || createdAt != body.createdAt || chatId == null || chatId != body.chatId) return false
    val author = authorId
    return if (author != null || body.authorId != null) author != null && author == body.authorId
        else !name.isNullOrBlank() && name == body.name
}
