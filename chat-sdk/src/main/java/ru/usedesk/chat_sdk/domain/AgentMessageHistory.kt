package ru.usedesk.chat_sdk.domain

import ru.usedesk.chat_sdk.data.repository.api.loader.MessageResponseConverter
import ru.usedesk.chat_sdk.data.repository.api.loader.SnapshotOwner
import ru.usedesk.chat_sdk.data.repository.api.loader.withSnapshotCommentIds
import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.AddMessage
import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.ChangeMessage.Change
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageAgentText
import ru.usedesk.chat_sdk.entity.UsedeskMessageOwner
import ru.usedesk.chat_sdk.entity.operatorCommentId
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject

internal class AgentMessageHistory @Inject constructor(private val converter: MessageResponseConverter) {
    private data class Revision(val text: String, val updatedAt: String?, val connection: Int, val sequence: Long)
    private data class AttachmentKey(val id: String?, val url: String? = null, val name: String? = null)
    private data class PageKey(val type: String?, val id: String)

    private data class FileAlias(val id: String, val legacy: Boolean)

    private fun AddMessage.Message.File.aliases(): List<FileAlias> =
        listOfNotNull(id?.takeIf(String::isNotBlank)?.let { FileAlias(it, false) },
            attachmentId?.takeIf(String::isNotBlank)?.let { FileAlias(it, false) },
            fileId?.takeIf(String::isNotBlank)?.let { FileAlias(it, true) }).distinct()

    private class FilePart(raw: AddMessage.Message, val aliases: List<FileAlias>) {
        var confirmedOwner = !raw.inferredOwner
        private var source: AddMessage.Message? = raw.copy(text = "")
        private var rendered: List<UsedeskMessage.File> = emptyList()

        fun rows(converter: MessageResponseConverter): List<UsedeskMessage.File> {
            source?.let {
                rendered = converter.convert(it).filterIsInstance<UsedeskMessage.File>()
                source = null
            }
            return rendered
        }
    }

    private inner class Comment(first: AddMessage.Message) {
        var body = first.copy(file = null)
            private set
        var chatId = first.chatId
        var updatedAt = first.updatedAt
            private set
        private var hasCaption = first.file == null || !first.text.isNullOrEmpty()
        private val files = linkedMapOf<AttachmentKey, FilePart>()
        private var lastSource: AddMessage.Message? = null
        private var lastContent = emptyList<UsedeskMessage>()

        init {
            append(first)
        }

        private fun acceptBody(raw: AddMessage.Message, hasCaption: Boolean): Boolean {
            if (body.text.isNullOrEmpty() && (!raw.text.isNullOrEmpty() || !this.hasCaption && hasCaption)) {
                body = raw.copy(file = null)
                this.hasCaption = hasCaption
                return true
            }
            return false
        }

        fun rememberTimestamp(value: String?) {
            if (value != null && !older(value, updatedAt)) updatedAt = value
        }

        fun append(raw: AddMessage.Message): Boolean {
            if (chatId == null) chatId = raw.chatId
            rememberTimestamp(raw.updatedAt)
            val changed = acceptBody(raw, raw.file == null || !raw.text.isNullOrEmpty())
            val file = raw.file ?: return changed
            val stableId = file.attachmentKey ?: raw.id?.takeIf { it != raw.commentId }
            val key = stableId?.let { AttachmentKey(it) } ?: AttachmentKey(null, file.content, file.name)
            files[key]?.let { existing ->
                if (!raw.inferredOwner) existing.confirmedOwner = true
                return changed
            }
            files[key] = FilePart(raw, file.aliases())
            return true
        }

        fun includeMissing(other: Comment): Boolean {
            if (chatId == null) chatId = other.chatId
            val newBody = !hasCaption && acceptBody(other.body, other.hasCaption)
            val previousSize = files.size
            for ((key, file) in other.files) {
                val existing = files.putIfAbsent(key, file)
                if (existing != null && file.confirmedOwner) existing.confirmedOwner = true
            }
            return newBody || previousSize != files.size
        }

        fun forEachAlias(action: (FileAlias, Boolean) -> Unit) {
            files.values.forEach { part -> part.aliases.forEach { action(it, part.confirmedOwner) } }
        }

        fun rows(converter: MessageResponseConverter, owner: String?, text: String?): List<UsedeskMessage> {
            val source = body.copy(id = owner ?: body.id, text = text ?: body.text)
            if (lastSource != source) {
                lastContent = converter.convert(source)
                lastSource = source
            }
            if (files.isEmpty()) return lastContent
            val attachments = files.values.flatMap { it.rows(converter) }
            return lastContent.filterIsInstance<UsedeskMessage.Text>() + attachments +
                lastContent.filterIsInstance<UsedeskMessage.File>()
        }
    }

    private val operators = mutableMapOf<String, Comment>()
    private val edits = mutableMapOf<String, Revision>()
    private val deleted = mutableSetOf<String>()
    private val addedSinceConnect = mutableSetOf<String>()
    var editSequence = 0L
        private set
    private var connectionStartedAt = 0L
    private var connection = 0

    fun connected() {
        connection++
        connectionStartedAt = editSequence
        addedSinceConnect.clear()
    }

    var oldestCommentId: String? = null
        private set

    private fun older(candidate: String?, previous: String?): Boolean =
        candidate != null && previous != null && candidate.normalizedChatTimestamp() < previous.normalizedChatTimestamp()

    private fun render(comment: Comment, owner: String? = null): List<UsedeskMessage> {
        val rows = comment.rows(converter, owner, owner?.let(edits::get)?.text)
        if (owner != null) rows.forEach { it.operatorCommentId = owner }
        return rows
    }

    fun add(current: List<UsedeskMessage>, raw: AddMessage.Message): List<UsedeskMessage> {
        val key = raw.operatorCommentId ?: return current
        if (key in deleted) return current
        val old = operators[key]
        if (old != null && !old.append(raw)) return current
        val comment = old ?: Comment(raw).also { operators[key] = it }
        addedSinceConnect.add(key)
        if (oldestCommentId == null && current.isEmpty()) oldestCommentId = key
        val rows = render(comment, key)
        return if (old == null) current + rows else replace(current, key, rows)
    }

    fun change(current: List<UsedeskMessage>, change: Change): List<UsedeskMessage> {
        val id = change.id?.takeIf { it.isNotBlank() } ?: return current
        if (change.status != "deleted" && (change.status != "edited" || change.text == null)) return current
        if (id in deleted) return current
        val comment = operators[id]
        if (comment != null && comment.chatId == null) comment.chatId = change.chat
        val previousTime = edits[id]?.updatedAt ?: comment?.updatedAt
        if (older(change.updatedAt, previousTime)) return current
        if (change.status == "deleted") {
            forget(id)
            return if (comment == null) current else replace(current, id, emptyList())
        }
        edits[id] = Revision(change.text ?: return current, change.updatedAt ?: previousTime, connection, ++editSequence)
        return if (comment == null) current else replace(current, id, render(comment, id))
    }

    private fun forget(key: String) {
        deleted.add(key)
        operators.remove(key)
        edits.remove(key)
        addedSinceConnect.remove(key)
    }

    private fun replace(current: List<UsedeskMessage>, key: String, replacement: List<UsedeskMessage>): List<UsedeskMessage> {
        val index = current.indexOfFirst { it.operatorCommentId == key }
        val parts = preserveRating(replacement, current.getOrNull(index))
        if (index < 0) {
            val date = parts.firstOrNull()?.createdAt ?: return current
            val insertAt = current.indexOfFirst { it.createdAt > date }.takeIf { it >= 0 } ?: current.size
            return current.take(insertAt) + parts + current.drop(insertAt)
        }
        return current.take(index) + parts + current.drop(index + 1).filterNot { it.operatorCommentId == key }
    }

    private fun preserveRating(parts: List<UsedeskMessage>, old: UsedeskMessage?): List<UsedeskMessage> {
        val rating = (old as? UsedeskMessageAgentText)?.rating ?: return parts
        if (rating.selectedId == null) return parts
        return parts.map { part ->
            if (part is UsedeskMessageAgentText && part.rating != null &&
                part.rating.selectedId == null && part.rating.options == rating.options
            ) part.copy(rating = part.rating.copy(selectedId = rating.selectedId)).also {
                it.operatorCommentId = part.operatorCommentId
            } else part
        }
    }

    fun normalizeSnapshot(comments: List<AddMessage.Message?>): List<AddMessage.Message?> {
        val owners by lazy(LazyThreadSafetyMode.NONE) {
            val result = mutableMapOf<Pair<String?, FileAlias>, SnapshotOwner?>()
            for ((owner, comment) in operators) {
                comment.forEachAlias { alias, confirmed ->
                    if (alias.id != owner) {
                        val key = comment.chatId to alias
                        val seen = result[key]
                        if (key !in result || seen?.id == owner) {
                            result[key] = SnapshotOwner(owner, confirmed || seen?.confirmed == true)
                        } else result[key] = null
                    }
                }
            }
            result
        }
        return comments.withSnapshotCommentIds { raw ->
            val chat = raw.chatId
            val matches = raw.file?.aliases().orEmpty().mapNotNull { owners[chat to it] }
            matches.maxByOrNull { it.confirmed }?.takeIf { owner -> matches.all { it.id == owner.id } }
        }
    }

    private fun page(normalized: List<AddMessage.Message?>): Map<PageKey, Comment> {
        val result = linkedMapOf<PageKey, Comment>()
        for (raw in normalized.filterNotNull()) {
            val id = raw.commentId ?: continue
            val group = PageKey(raw.type, id)
            val parts = result[group]
            if (parts == null) result[group] = Comment(raw) else parts.append(raw)
        }
        return result
    }

    private fun snapshot(key: String, incoming: Comment, startedAt: Long): List<UsedeskMessage> {
        if (key in deleted) return emptyList()
        val previous = operators[key]
        val timestamp = incoming.updatedAt
        val revision = edits[key]
        if (previous != null && older(timestamp, previous.updatedAt)) return render(previous, key)
        if (revision != null) {
            val newerVersion = older(revision.updatedAt, timestamp)
            val readAfterEdit = revision.sequence <= startedAt
            val authoritative = timestamp?.let { !older(it, revision.updatedAt) }
                ?: (previous != null && revision.connection != connection)
            if (newerVersion || readAfterEdit && authoritative) {
                edits[key] = Revision(incoming.body.text.orEmpty(), timestamp ?: revision.updatedAt, connection, revision.sequence)
            }
        }
        if (incoming.chatId == null) incoming.chatId = previous?.chatId
        incoming.rememberTimestamp(previous?.updatedAt)
        if (previous != null && key in addedSinceConnect) incoming.includeMissing(previous)
        operators[key] = incoming
        return render(incoming, key)
    }

    internal class ServerOrder {
        private val positions = mutableMapOf<PageKey, Int>()
        private var first = 0

        fun prepend(page: List<AddMessage.Message?>) {
            first -= page.size
            for (index in page.indices.reversed()) {
                val raw = page[index] ?: continue
                val position = first + index
                val owner = raw.operatorCommentId
                if (owner != null) {
                    positions[PageKey(AddMessage.TYPE_OPERATOR_TO_CLIENT, owner)] = position
                } else {
                    val type = if (raw.type == AddMessage.TYPE_CLIENT_TO_BOT) AddMessage.TYPE_CLIENT_TO_OPERATOR else raw.type
                    raw.id?.let { positions[PageKey(type, it)] = position }
                    raw.file?.attachmentKey?.let { positions[PageKey(type, it)] = position }
                }
            }
        }

        private fun key(row: UsedeskMessage): PageKey {
            val owner = row.operatorCommentId
            return when {
                owner != null -> PageKey(AddMessage.TYPE_OPERATOR_TO_CLIENT, owner)
                row is UsedeskMessageOwner.Client -> PageKey(AddMessage.TYPE_CLIENT_TO_OPERATOR, row.id)
                else -> PageKey(AddMessage.TYPE_BOT_TO_CLIENT, row.id)
            }
        }

        fun comparator(current: List<UsedeskMessage>): Comparator<UsedeskMessage> {
            // Keep rows outside the fetched range beside their next surviving server row.
            var next = Int.MAX_VALUE
            for (row in current.asReversed()) {
                if (!row.pending) next = positions.getOrPut(key(row)) { next }
            }
            return compareBy({ it.createdAt.timeInMillis }, { positions[key(it)] ?: Int.MAX_VALUE })
        }
    }

    private fun mergeByTime(
        retained: List<UsedeskMessage>,
        rows: List<UsedeskMessage>,
        order: Comparator<UsedeskMessage> = compareBy { it.createdAt.timeInMillis }
    ): List<UsedeskMessage> {
        val (pending, remote) = retained.partition { it.pending }
        return (remote + rows).sortedWith(order) + pending
    }

    fun prepend(current: List<UsedeskMessage>, comments: List<AddMessage.Message?>, startedAt: Long): List<UsedeskMessage> {
        val normalized = normalizeSnapshot(comments)
        val page = page(normalized)
        oldestCommentId = page.keys.firstOrNull()?.id ?: oldestCommentId
        val added = mutableListOf<UsedeskMessage>()
        val replaced = mutableSetOf<String>()
        val existing = current.filter { it.operatorCommentId == null && !it.pending }.mapTo(hashSetOf()) { it.javaClass to it.id }
        for ((group, incoming) in page) {
            if (group.type != AddMessage.TYPE_OPERATOR_TO_CLIENT) {
                added += render(incoming).filter { it.javaClass to it.id !in existing }
                continue
            }
            val key = group.id
            if (key in deleted) continue
            val known = operators[key]
            if (known == null) added += snapshot(key, incoming, startedAt)
            else if (known.includeMissing(incoming)) {
                replaced.add(key)
                added += preserveRating(render(known, key), current.firstOrNull { it.operatorCommentId == key })
            }
        }
        if (replaced.isEmpty()) return added + current
        val order = ServerOrder().apply { prepend(normalized) }
        return mergeByTime(current.filterNot { it.operatorCommentId in replaced }, added, order.comparator(current))
    }

    fun findGap(current: List<UsedeskMessage>, latest: List<AddMessage.Message?>): ((AddMessage.Message) -> Boolean)? {
        val last = current.asSequence().filterNot { it.pending }.maxByOrNull { it.createdAt.timeInMillis } ?: return null
        val cutoff = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(last.createdAt.time).normalizedChatTimestamp()
        val reachedHistory: (AddMessage.Message) -> Boolean = { raw ->
            val sameMessage = when (raw.type) {
                AddMessage.TYPE_OPERATOR_TO_CLIENT -> last.operatorCommentId != null && raw.operatorCommentId == last.operatorCommentId
                AddMessage.TYPE_CLIENT_TO_OPERATOR, AddMessage.TYPE_CLIENT_TO_BOT ->
                    last is UsedeskMessageOwner.Client && (raw.id == last.id || raw.file?.attachmentKey == last.id)
                AddMessage.TYPE_BOT_TO_CLIENT -> last is UsedeskMessageOwner.Agent && last.operatorCommentId == null &&
                    (raw.id == last.id || raw.file?.attachmentKey == last.id)
                else -> false
            }
            sameMessage || older(raw.createdAt, cutoff)
        }
        return reachedHistory.takeUnless { latest.filterNotNull().any(reachedHistory) }
    }

    fun olderOperators(normalized: List<AddMessage.Message?>): Map<String, String?> {
        val ids = normalized.mapNotNullTo(hashSetOf()) { it?.operatorCommentId }
        val scopes = normalized.mapNotNullTo(hashSetOf()) { it?.chatId }
        return operators.filter { (id, comment) ->
            id !in ids && (scopes.isEmpty() || comment.chatId == null || comment.chatId in scopes)
        }.mapValues { it.value.body.createdAt }
    }

    fun reconcileOlder(
        current: List<UsedeskMessage>,
        targets: Map<String, String?>,
        received: List<AddMessage.Message?>,
        readStarts: Map<String, Long>,
        serverOrder: ServerOrder
    ): List<UsedeskMessage> {
        val page = page(normalizeSnapshot(received))
        val byOwner = current.filter { it.operatorCommentId != null }.groupBy { it.operatorCommentId }
        val existing = current.filter { it.operatorCommentId == null && !it.pending }.mapTo(hashSetOf()) { it.javaClass to it.id }
        val replaced = mutableSetOf<String>()
        val rows = mutableListOf<UsedeskMessage>()
        for ((group, comment) in page) {
            if (group.type != AddMessage.TYPE_OPERATOR_TO_CLIENT) {
                rows += render(comment).filter { it.javaClass to it.id !in existing }
                continue
            }
            val key = group.id
            if (key !in targets && key in byOwner) continue
            replaced.add(key)
            rows += preserveRating(snapshot(key, comment, readStarts[key] ?: connectionStartedAt), byOwner[key]?.firstOrNull())
        }
        for (key in targets.keys - replaced) {
            if (key !in addedSinceConnect && edits[key]?.connection != connection) {
                forget(key)
                replaced.add(key)
            }
        }
        val merged = mergeByTime(current.filterNot { it.operatorCommentId in replaced }, rows, serverOrder.comparator(current))
        if (replaced.any { it == oldestCommentId && it in deleted }) {
            oldestCommentId = merged.firstOrNull { !it.pending }?.let { it.operatorCommentId ?: it.id }
        }
        return merged
    }

    fun refreshNormalized(
        current: List<UsedeskMessage>,
        normalized: List<AddMessage.Message?>,
        pageSize: Int
    ): List<UsedeskMessage> {
        val page = page(normalized)
        if (normalized.isNotEmpty() && page.isEmpty()) return current
        val ids = page.keys.filter { it.type == AddMessage.TYPE_OPERATOR_TO_CLIENT }.mapTo(hashSetOf()) { it.id }
        val pageChats = page.values.mapNotNullTo(hashSetOf()) { it.chatId }
        val oldText = current.filterIsInstance<UsedeskMessageAgentText>().associateBy { it.operatorCommentId }
        val rows = page.flatMap { (group, comment) ->
            if (group.type == AddMessage.TYPE_OPERATOR_TO_CLIENT) {
                preserveRating(snapshot(group.id, comment, connectionStartedAt), oldText[group.id])
            } else render(comment)
        }
        val remote = rows.filter { it.operatorCommentId == null }.mapTo(hashSetOf()) { it.javaClass to it.id }
        val clientIds = normalized.filterNotNull().filter { it.type == AddMessage.TYPE_CLIENT_TO_OPERATOR || it.type == AddMessage.TYPE_CLIENT_TO_BOT }
            .mapNotNullTo(hashSetOf()) { it.payload?.messageId }
        val complete = normalized.isEmpty() || (pageSize > 0 && normalized.size < pageSize)
        val overlap = current.indexOfFirst { it.operatorCommentId in ids || (!it.pending && it.javaClass to it.id in remote) }
        val firstTime = rows.firstOrNull()?.createdAt
        val removed = mutableSetOf<String>()
        val retained = current.filterIndexed { index, row ->
            val owner = row.operatorCommentId
            if (owner == null) {
                !(row is UsedeskMessageOwner.Client && row.localId in clientIds) &&
                    (row.pending || row.javaClass to row.id !in remote)
            } else {
                val covered = complete || (overlap >= 0 && index >= overlap) || (firstTime != null && row.createdAt > firstTime)
                val chat = operators[owner]?.chatId
                if (owner !in ids && covered && owner !in addedSinceConnect && edits[owner]?.connection != connection &&
                    (pageChats.isEmpty() || chat == null || chat in pageChats)) removed.add(owner)
                owner !in ids && owner !in removed
            }
        }
        removed.forEach(::forget)
        if (complete || oldestCommentId == null || retained.none { !it.pending } || page.keys.any { it.id == oldestCommentId }) {
            oldestCommentId = page.keys.firstOrNull()?.id
        }
        return mergeByTime(retained, rows)
    }
}

private val UsedeskMessage.pending: Boolean
    get() = this is UsedeskMessageOwner.Client && status != UsedeskMessageOwner.Client.Status.SUCCESSFULLY_SENT

internal fun String.normalizedChatTimestamp(): String {
    val value = removeSuffix("Z")
    return if ('.' in value) value.trimEnd('0').trimEnd('.') else value
}
