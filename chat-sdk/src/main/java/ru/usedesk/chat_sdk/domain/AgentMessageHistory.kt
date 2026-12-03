package ru.usedesk.chat_sdk.domain

import ru.usedesk.chat_sdk.data.repository.api.loader.MessageResponseConverter
import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.AddMessage
import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.ChangeMessage.Change
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageAgentText
import ru.usedesk.chat_sdk.entity.UsedeskMessageOwner
import java.util.WeakHashMap
import javax.inject.Inject

internal class AgentMessageHistory @Inject constructor(private val converter: MessageResponseConverter) {
    private data class Revision(val change: Change, val connection: Int)

    private val operators = mutableMapOf<String, AddMessage.Message>()
    private val changes = mutableMapOf<Pair<String?, String>, Revision>()
    private val missing = mutableSetOf<String>()
    private val addedSinceConnect = mutableSetOf<String>()
    private val fileOwners = WeakHashMap<UsedeskMessage.File, String>()
    private var connection = 0

    fun connected() {
        connection++
        addedSinceConnect.clear()
    }

    var oldestCommentId: String? = null
        private set

    private fun commentId(row: UsedeskMessage): String =
        if (row is UsedeskMessage.File) fileOwners[row] ?: row.id else row.id

    private fun AddMessage.Message.chatId(): String? {
        val value = chat ?: return null
        val id = if (value.isJsonObject) value.asJsonObject.get("id") else value
        return id?.takeIf { it.isJsonPrimitive }?.asString
    }

    private fun revision(raw: AddMessage.Message): Revision? {
        val id = raw.id ?: return null
        val chat = raw.chatId()
        return if (chat == null) changes.values.lastOrNull { it.change.id == id }
        else changes[chat to id] ?: changes[null to id]
    }

    private fun render(raw: AddMessage.Message, snapshot: Boolean = false): List<UsedeskMessage> {
        val id = raw.id ?: return emptyList()
        var source = raw
        if (raw.type == AddMessage.TYPE_OPERATOR_TO_CLIENT) {
            if (id in missing) return emptyList()
            val previous = operators.put(id, raw)
            val revision = revision(raw)
            val patch = revision?.change
            if (patch?.status == "deleted") return emptyList()

            val authoritative = when {
                raw.updatedAt != null && snapshot -> !older(raw.updatedAt, patch?.updatedAt)
                else -> snapshot && previous != null && revision?.connection != connection
            }
            if (patch != null && !authoritative) {
                source = raw.copy(text = patch.text)
            } else if (snapshot && (patch != null || raw.updatedAt != null)) {
                val chat = patch?.chat ?: raw.chatId()
                val baseline = Change(id, chat, "edited", raw.updatedAt ?: patch?.updatedAt, raw.text)
                changes[chat to id] = Revision(baseline, connection)
            }
        }
        return converter.convert(source).also { rows ->
            rows.filterIsInstance<UsedeskMessage.File>().forEach { fileOwners[it] = id }
        }
    }

    private fun older(candidate: String?, previous: String?): Boolean =
        candidate != null && previous != null && candidate.removeSuffix("Z") < previous.removeSuffix("Z")

    fun add(current: List<UsedeskMessage>, raw: AddMessage.Message): List<UsedeskMessage> {
        val id = raw.id ?: return current
        if (id in operators || id in missing) return current
        addedSinceConnect.add(id)
        if (oldestCommentId == null && current.isEmpty()) oldestCommentId = id
        return current + render(raw)
    }

    fun change(current: List<UsedeskMessage>, change: Change): List<UsedeskMessage> {
        val id = change.id?.takeIf { it.isNotBlank() } ?: return current
        if (change.status != "deleted" && (change.status != "edited" || change.text == null)) return current
        if (id in missing) return current
        val raw = operators[id]
        val chat = raw?.chatId()
        if (chat != null && change.chat != null && change.chat != chat) return current
        val key = (change.chat ?: chat) to id
        val previous = changes[key]?.change
        if (previous?.status == "deleted" || older(change.updatedAt, previous?.updatedAt ?: raw?.updatedAt)) return current
        changes[key] = Revision(change, connection)
        if (raw == null) return current

        return replace(current, id, render(raw))
    }

    private fun replace(current: List<UsedeskMessage>, id: String, replacement: List<UsedeskMessage>): List<UsedeskMessage> {
        val index = current.indexOfFirst { it is UsedeskMessageOwner.Agent && commentId(it) == id }
        val parts = preserveRating(replacement, current.getOrNull(index))
        if (index < 0) {
            val date = parts.firstOrNull()?.createdAt ?: return current
            val insertAt = current.indexOfFirst { it.createdAt > date }.takeIf { it >= 0 } ?: current.size
            return current.take(insertAt) + parts + current.drop(insertAt)
        }
        return current.take(index) + parts + current.drop(index + 1).filterNot {
            it is UsedeskMessageOwner.Agent && commentId(it) == id
        }
    }

    private fun preserveRating(parts: List<UsedeskMessage>, old: UsedeskMessage?): List<UsedeskMessage> {
        val rating = (old as? UsedeskMessageAgentText)?.rating ?: return parts
        if (rating.selectedId == null) return parts
        return parts.map { part ->
            if (part is UsedeskMessageAgentText && part.rating != null &&
                part.rating.selectedId == null && part.rating.options == rating.options
            ) part.copy(rating = part.rating.copy(selectedId = rating.selectedId)) else part
        }
    }

    fun prepend(current: List<UsedeskMessage>, comments: List<AddMessage.Message?>): List<UsedeskMessage> {
        val existing = current.mapTo(mutableSetOf(), ::commentId)
        val page = comments.filterNotNull().filter { it.id != null }
        oldestCommentId = page.firstOrNull()?.id ?: oldestCommentId
        return page.filter { existing.add(it.id!!) }.flatMap(::render) + current
    }

    fun olderOperators(latest: List<AddMessage.Message?>): Map<String, AddMessage.Message> {
        val latestIds = latest.mapTo(hashSetOf()) { it?.id }
        return operators.filter { (id, raw) -> id !in latestIds && revision(raw)?.change?.status != "deleted" }
    }

    fun reconcileOlder(
        current: List<UsedeskMessage>,
        targets: Map<String, AddMessage.Message>,
        received: Map<String, AddMessage.Message>
    ): List<UsedeskMessage> {
        val existing = current.groupBy(::commentId)
        val replaced = mutableSetOf<String>()
        val parts = mutableListOf<UsedeskMessage>()
        for ((id, raw) in received) {
            if (id !in targets && id in existing) continue
            replaced.add(id)
            parts += preserveRating(render(raw, snapshot = true), existing[id]?.firstOrNull())
        }
        for ((id, raw) in targets) {
            if (id !in received && revision(raw)?.connection != connection && id !in addedSinceConnect) {
                operators.remove(id)
                missing.add(id)
                replaced.add(id)
            }
        }
        val retained = current.filterNot { commentId(it) in replaced }
        val merged = mergeByTime(retained, parts)
        if (oldestCommentId in missing) oldestCommentId = merged.firstOrNull()?.let(::commentId)
        return merged
    }

    private fun mergeByTime(retained: List<UsedeskMessage>, rows: List<UsedeskMessage>): List<UsedeskMessage> {
        val (pending, remote) = retained.partition {
            it is UsedeskMessageOwner.Client && it.status != UsedeskMessageOwner.Client.Status.SUCCESSFULLY_SENT
        }
        return (remote + rows).sortedBy { it.createdAt.timeInMillis } + pending
    }

    fun refresh(
        current: List<UsedeskMessage>,
        comments: List<AddMessage.Message?>,
        pageSize: Int
    ): List<UsedeskMessage> {
        val page = comments.filterNotNull().filter { it.id != null }.distinctBy { it.id }
        if (comments.isNotEmpty() && page.isEmpty()) return current
        val ids = page.mapTo(hashSetOf()) { it.id }
        val oldText = current.filterIsInstance<UsedeskMessageAgentText>().associateBy { it.id }
        val rows = page.flatMap { preserveRating(render(it, snapshot = true), oldText[it.id]) }
        val clientIds = rows.filterIsInstance<UsedeskMessageOwner.Client>().mapTo(hashSetOf()) { it.localId }
        val complete = comments.isEmpty() || (pageSize > 0 && comments.size < pageSize)
        val overlap = current.indexOfFirst { commentId(it) in ids }
        val firstTime = rows.firstOrNull()?.createdAt
        val retained = current.filterIndexed { index, row ->
            val id = commentId(row)
            val covered = complete || (overlap >= 0 && index >= overlap) ||
                (firstTime != null && row.createdAt > firstTime)
            val operator = operators[id]
            val removed = row is UsedeskMessageOwner.Agent && operator != null && id !in ids && covered &&
                id !in addedSinceConnect && revision(operator)?.connection != connection
            if (removed) missing.add(id)
            id !in ids && !removed && !(row is UsedeskMessageOwner.Client && row.localId in clientIds)
        }
        operators.keys.removeAll(missing)
        val oldOutsidePage = retained.any { it !is UsedeskMessageOwner.Client || it.status == UsedeskMessageOwner.Client.Status.SUCCESSFULLY_SENT }
        if (complete || oldestCommentId == null || !oldOutsidePage || oldestCommentId in ids) {
            oldestCommentId = page.firstOrNull()?.id
        }
        return mergeByTime(retained, rows)
    }
}
