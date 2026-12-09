package ru.usedesk.chat_sdk.data.repository.api.loader

import com.google.gson.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.AddMessage
import ru.usedesk.chat_sdk.domain.AgentMessageHistory
import ru.usedesk.chat_sdk.entity.UsedeskMessage

class SnapshotCommentIdsTest {
    @Test
    fun `a later complete snapshot links a previously isolated file to its comment`() {
        val history = AgentMessageHistory(object : MessageResponseConverter {
            override fun convertText(text: String) = text
            override fun convert(from: AddMessage.Message?) = emptyList<UsedeskMessage>()
        })
        val file = AddMessage.Message(
            payload = null, id = "17", type = AddMessage.TYPE_OPERATOR_TO_CLIENT, text = "",
            createdAt = "2026-12-09T12:00:00Z", name = "Agent", chat = JsonPrimitive("chat"),
            file = AddMessage.Message.File("a.pdf", "application/pdf", "https://example.test/a.pdf", "2 KB", "17", "uuid")
        )
        val caption = file.copy(id = "comment", text = "caption", file = null)
        history.connected()
        history.refreshNormalized(emptyList(), history.normalizeSnapshot(listOf(file)), 20)

        history.connected()
        val nextSnapshot = history.normalizeSnapshot(listOf(file, caption))
        assertEquals(caption.id, nextSnapshot.first()?.commentId)
    }
}
