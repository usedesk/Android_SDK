package ru.usedesk.sample.ui.main

import android.app.DownloadManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ru.usedesk.chat_sdk.UsedeskChatSdk
import ru.usedesk.chat_sdk.domain.UsedeskChat
import ru.usedesk.chat_sdk.entity.UsedeskActionListener
import ru.usedesk.chat_sdk.entity.UsedeskFile
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageOwner

internal class ChatDownloads(
    private val scope: CoroutineScope,
    private val manager: DownloadManager
) : UsedeskActionListener {
    private var chat: UsedeskChat? = null
    private var pending: Download? = null
    private val active = mutableMapOf<Long, Download>()
    var openedFile: UsedeskFile? = null

    @Volatile
    private var messages = emptyList<UsedeskMessage>()

    fun prepare(url: String, name: String) {
        val current = UsedeskChatSdk.getInstance()
        if (chat !== current) {
            clear()
            chat = current
            current?.addActionListener(this)
        }
        val files = messages.asSequence().filterIsInstance<UsedeskMessage.File>()
            .filter { it.file.content == url && it.file.name == name }
        val source = files.firstOrNull { it.file === openedFile } ?: files.singleOrNull()
        pending = Download(url, name, source?.takeIf { it is UsedeskMessageOwner.Agent })
    }

    fun start(enqueue: (String, String) -> Long?) {
        val download = pending ?: return
        pending = null
        if (download.source != null && messages.none(download::matches)) return detachIfIdle()
        val id = enqueue(download.url, download.name)
        if (id != null && download.source != null) active[id] = download
        detachIfIdle()
    }

    fun permissionDenied() {
        pending = null
        detachIfIdle()
    }

    fun finished(id: Long) {
        active.remove(id)
        detachIfIdle()
    }

    override fun onModel(
        model: UsedeskChat.Model,
        newMessages: List<UsedeskMessage>,
        updatedMessages: List<UsedeskMessage>,
        removedMessages: List<UsedeskMessage>
    ) {
        messages = model.messages
        if (removedMessages.isEmpty()) return
        scope.launch {
            pending = pending?.takeUnless { removedMessages.any(it::matches) }
            active.entries.removeAll { (id, download) ->
                if (removedMessages.none(download::matches)) return@removeAll false
                scope.launch(Dispatchers.IO) { cancelIfActive(id) }
                true
            }
            detachIfIdle()
        }
    }

    private fun detachIfIdle() {
        if (pending == null && active.isEmpty()) clear()
    }

    fun clear() {
        chat?.let {
            it.removeActionListener(this)
            if (it === UsedeskChatSdk.getInstance()) UsedeskChatSdk.release(false)
        }
        chat = null
        pending = null
        active.clear()
        messages = emptyList()
    }

    private fun cancelIfActive(id: Long) {
        try {
            manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                if (!cursor.moveToFirst()) return
                when (cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                    DownloadManager.STATUS_PENDING,
                    DownloadManager.STATUS_RUNNING,
                    DownloadManager.STATUS_PAUSED -> manager.remove(id)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private class Download(
        val url: String,
        val name: String,
        val source: UsedeskMessage.File?
    ) {
        fun matches(message: UsedeskMessage) = source != null &&
            message is UsedeskMessageOwner.Agent && message is UsedeskMessage.File &&
            message.id == source.id && message.file.content == url
    }
}
