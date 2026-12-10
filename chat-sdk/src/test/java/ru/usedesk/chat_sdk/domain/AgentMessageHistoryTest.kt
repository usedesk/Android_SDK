package ru.usedesk.chat_sdk.domain

import com.google.gson.Gson
import com.google.gson.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import ru.usedesk.chat_sdk.data.repository.api.loader.MessageResponseConverter
import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.AddMessage
import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.ChangeMessage.Change
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageAgentText
import java.util.Calendar

class AgentMessageHistoryTest {
    private val converter = object : MessageResponseConverter {
        override fun convertText(text: String) = text
        override fun convert(from: AddMessage.Message?): List<UsedeskMessage> {
            val message = requireNotNull(from)
            val text = message.text.orEmpty()
            return listOf(UsedeskMessageAgentText(requireNotNull(message.id), Calendar.getInstance().apply { timeInMillis = 0 },
                text, text, "", "", emptyList(), emptyList()))
        }
    }

    @Test
    fun `change accepts the same chat id shapes as add`() {
        val gson = Gson()
        for (chat in listOf("17", "\"17\"", """{"id":17}""")) {
            val json = """{"id":"parent","chat":$chat,"status":"edited","text":"after"}"""
            val change = gson.fromJson(json, Change::class.java)
            assertEquals("17", change.chat)
            assertEquals("after", change.text)
        }
    }

    @Test
    fun `a deletion survives reconnect and is scoped to the history instance`() {
        val raw = AddMessage.Message(null, "parent", AddMessage.TYPE_OPERATOR_TO_CLIENT, "body",
            null, null, JsonPrimitive("chat-a"), null)
        val history = AgentMessageHistory(converter)
        val rows = history.add(emptyList(), raw)
        assertEquals(listOf("parent"), rows.map { it.id })

        val deleted = history.change(rows, Change("parent", null, "deleted", null, null))
        assertEquals(emptyList<UsedeskMessage>(), deleted)
        history.connected()
        val replay = raw.copy(chat = JsonPrimitive("chat-b"))
        assertEquals(deleted, history.add(deleted, replay))
        assertEquals(listOf("parent"), AgentMessageHistory(converter).add(emptyList(), replay).map { it.id })
    }

    @Test
    fun `reconnect follows the server order when several comments share a timestamp`() {
        fun message(id: String) = AddMessage.Message(null, id, AddMessage.TYPE_OPERATOR_TO_CLIENT,
            id, "2026-12-09T12:00:00Z", null, JsonPrimitive("chat"), null)
        val a = message("300")
        val b = message("x")
        val c = message("01")
        val history = AgentMessageHistory(converter)
        history.connected()
        val previous = history.refreshNormalized(emptyList(), listOf(a, b, c), 2)
        history.connected()
        val latest = listOf(message("z"), message("A"))
        val current = history.refreshNormalized(previous, latest, 2)
        val middle = listOf(c, a)
        val oldest = listOf(b)
        val order = AgentMessageHistory.ServerOrder().apply {
            prepend(latest)
            prepend(middle)
            prepend(oldest)
        }

        val rows = history.reconcileOlder(current, history.olderOperators(latest), oldest + middle, emptyMap(), order)

        assertEquals(listOf("x", "01", "300", "z", "A"), rows.map { it.id })
    }
}
