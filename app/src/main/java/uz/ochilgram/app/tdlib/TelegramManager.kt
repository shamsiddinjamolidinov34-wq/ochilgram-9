package uz.ochilgram.app.tdlib

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import uz.ochilgram.app.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

sealed class AuthState {
    data object Loading : AuthState()
    data object WaitPhone : AuthState()
    data object WaitCode : AuthState()
    data class WaitPassword(val hint: String) : AuthState()
    data object Ready : AuthState()
}

enum class ChatCategory(val label: String) {
    ALL("Barchasi"),
    PRIVATE("Chatlar"),
    GROUPS("Guruhlar"),
    CHANNELS("Kanallar"),
    BOTS("Botlar"),
    UNREAD("O‘qilmaganlar")
}

data class ChatSummary(
    val id: Long,
    val title: String,
    val lastMessageText: String,
    val unreadCount: Int,
    val order: Long,
    val isPrivate: Boolean,
    val isGroup: Boolean,
    val isChannel: Boolean,
    val isBot: Boolean,
    val canSendMessages: Boolean,
    val lastReadInboxMessageId: Long
)

data class ChatMessageItem(
    val id: Long,
    val chatId: Long,
    val senderName: String,
    val isOutgoing: Boolean,
    val timeText: String,
    val text: String,
    val mediaTypeLabel: String?,
    val fileId: Int?,
    val localFilePath: String?,
    val isDownloaded: Boolean,
    val downloadProgress: Int,
    val reactionSummary: String?,
    val commentCount: Int,
    val canGetComments: Boolean,
    val canBeDeleted: Boolean
)

data class FileDownloadState(
    val fileId: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val isCompleted: Boolean
) {
    val percent: Int
        get() = if (totalBytes > 0) ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100) else 0
}

sealed class ChatEvent {
    data class ActionAnnouncement(val chatId: Long, val text: String) : ChatEvent()
    data class IncomingMessage(val chatId: Long) : ChatEvent()
    data class OutgoingSent(val chatId: Long) : ChatEvent()
}

class TelegramManager(private val context: Context) {
    private val scope = CoroutineScope(Dispatchers.IO)
    private var client: Client? = null

    private val _authState = MutableStateFlow<AuthState>(AuthState.Loading)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private val _authError = MutableStateFlow<String?>(null)
    val authError: StateFlow<String?> = _authError.asStateFlow()

    private val _chats = MutableStateFlow<List<ChatSummary>>(emptyList())
    val chats: StateFlow<List<ChatSummary>> = _chats.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessageItem>>(emptyList())
    val messages: StateFlow<List<ChatMessageItem>> = _messages.asStateFlow()

    private val _fileStates = MutableStateFlow<Map<Int, FileDownloadState>>(emptyMap())
    val fileStates: StateFlow<Map<Int, FileDownloadState>> = _fileStates.asStateFlow()

    private val _events = MutableSharedFlow<ChatEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<ChatEvent> = _events.asSharedFlow()

    private val usersCache = ConcurrentHashMap<Long, TdApi.User>()
    private val supergroupsCache = ConcurrentHashMap<Long, TdApi.Supergroup>()
    private val chatsCache = ConcurrentHashMap<Long, TdApi.Chat>()
    private val rawMessages = ConcurrentHashMap<Long, MutableList<TdApi.Message>>()
    private val actionCooldowns = ConcurrentHashMap<String, Long>()

    @Volatile
    var activeChatId: Long? = null
        private set

    fun start() {
        if (client != null) return
        scope.launch {
            try {
                runCatching { System.loadLibrary("cryptox") }
                runCatching { System.loadLibrary("sslx") }
                runCatching { System.loadLibrary("tdjni") }
                Client.execute(TdApi.SetLogVerbosityLevel(1))
                client = Client.create(
                    { obj -> handleUpdate(obj) },
                    null,
                    null
                )
            } catch (t: Throwable) {
                _authError.value = "Ishga tushirish xatosi: ${t.javaClass.simpleName}: ${t.message}"
            }
        }
    }

    private fun handleUpdate(obj: TdApi.Object) {
        when (obj) {
            is TdApi.UpdateAuthorizationState -> handleAuth(obj.authorizationState)
            is TdApi.UpdateUser -> {
                usersCache[obj.user.id] = obj.user
                refreshChatList()
            }
            is TdApi.UpdateSupergroup -> {
                supergroupsCache[obj.supergroup.id] = obj.supergroup
                refreshChatList()
            }
            is TdApi.UpdateNewChat -> {
                chatsCache[obj.chat.id] = obj.chat
                prefetchChatMeta(obj.chat)
                refreshChatList()
            }
            is TdApi.UpdateChatTitle -> {
                chatsCache[obj.chatId]?.let { it.title = obj.title }
                refreshChatList()
            }
            is TdApi.UpdateChatPermissions -> {
                chatsCache[obj.chatId]?.let { it.permissions = obj.permissions }
                refreshChatList()
            }
            is TdApi.UpdateChatLastMessage -> {
                chatsCache[obj.chatId]?.let {
                    it.lastMessage = obj.lastMessage
                    for (pos in obj.positions) {
                        if (pos.list is TdApi.ChatListMain) {
                            it.positions = arrayOf(pos)
                        }
                    }
                }
                refreshChatList()
            }
            is TdApi.UpdateChatPosition -> {
                if (obj.position.list is TdApi.ChatListMain) {
                    chatsCache[obj.chatId]?.let { it.positions = arrayOf(obj.position) }
                    refreshChatList()
                }
            }
            is TdApi.UpdateChatReadInbox -> {
                chatsCache[obj.chatId]?.let {
                    it.unreadCount = obj.unreadCount
                    it.lastReadInboxMessageId = obj.lastReadInboxMessageId
                }
                refreshChatList()
            }
            is TdApi.UpdateNewMessage -> {
                val msg = obj.message
                val list = rawMessages.getOrPut(msg.chatId) { mutableListOf() }
                synchronized(list) {
                    if (list.none { it.id == msg.id }) {
                        list.add(msg)
                        list.sortBy { it.date }
                    }
                }
                if (activeChatId == msg.chatId) {
                    refreshActiveMessages(msg.chatId)
                    markMessagesRead(msg.chatId, longArrayOf(msg.id))
                    if (!msg.isOutgoing) {
                        _events.tryEmit(ChatEvent.IncomingMessage(msg.chatId))
                    }
                }
            }
            is TdApi.UpdateMessageSendSucceeded -> {
                val msg = obj.message
                val list = rawMessages.getOrPut(msg.chatId) { mutableListOf() }
                synchronized(list) {
                    list.removeAll { it.id == obj.oldMessageId }
                    list.add(msg)
                    list.sortBy { it.date }
                }
                if (activeChatId == msg.chatId) {
                    refreshActiveMessages(msg.chatId)
                    _events.tryEmit(ChatEvent.OutgoingSent(msg.chatId))
                }
            }
            is TdApi.UpdateDeleteMessages -> {
                if (obj.isPermanent || obj.fromCache.not()) {
                    rawMessages[obj.chatId]?.let { list ->
                        synchronized(list) {
                            list.removeAll { it.id in obj.messageIds }
                        }
                    }
                    if (activeChatId == obj.chatId) {
                        refreshActiveMessages(obj.chatId)
                    }
                }
            }
            is TdApi.UpdateFile -> {
                val f = obj.file
                val state = FileDownloadState(
                    fileId = f.id,
                    downloadedBytes = f.local.downloadedSize,
                    totalBytes = f.expectedSize.takeIf { it > 0 } ?: f.size,
                    isCompleted = f.local.isDownloadingCompleted
                )
                val updated = _fileStates.value.toMutableMap()
                updated[f.id] = state
                _fileStates.value = updated
                activeChatId?.let { refreshActiveMessages(it) }
            }
            is TdApi.UpdateChatAction -> handleChatAction(obj)
        }
    }

    private fun prefetchChatMeta(chat: TdApi.Chat) {
        when (val t = chat.type) {
            is TdApi.ChatTypePrivate -> {
                if (!usersCache.containsKey(t.userId)) {
                    client?.send(TdApi.GetUser(t.userId), null)
                }
            }
            is TdApi.ChatTypeSupergroup -> {
                if (!supergroupsCache.containsKey(t.supergroupId)) {
                    client?.send(TdApi.GetSupergroup(t.supergroupId), null)
                }
            }
        }
    }

    private fun handleChatAction(obj: TdApi.UpdateChatAction) {
        if (obj.chatId != activeChatId) return
        val actionLabel = when (obj.action) {
            is TdApi.ChatActionTyping -> "yozyapti"
            is TdApi.ChatActionRecordingVoiceNote -> "ovozli xabar yozmoqda"
            is TdApi.ChatActionUploadingVoiceNote -> "ovozli xabar yubormoqda"
            is TdApi.ChatActionRecordingVideoNote -> "videoxabar yozmoqda"
            is TdApi.ChatActionUploadingVideoNote -> "videoxabar yubormoqda"
            is TdApi.ChatActionUploadingVideo -> "video yubormoqda"
            is TdApi.ChatActionUploadingDocument -> "fayl yubormoqda"
            is TdApi.ChatActionUploadingPhoto -> "rasm yubormoqda"
            is TdApi.ChatActionChoosingSticker -> "stiker tanlamoqda"
            else -> return
        }
        val senderId = when (val s = obj.senderId) {
            is TdApi.MessageSenderUser -> s.userId
            is TdApi.MessageSenderChat -> s.chatId
            else -> 0L
        }
        val senderName = resolveSenderName(obj.senderId)
        val key = "${obj.chatId}_${senderId}_${obj.action.javaClass.simpleName}"
        val now = System.currentTimeMillis()
        val last = actionCooldowns[key] ?: 0L
        if (now - last < 15_000L) return
        actionCooldowns[key] = now
        _events.tryEmit(ChatEvent.ActionAnnouncement(obj.chatId, "$senderName $actionLabel"))
    }

    private fun handleAuth(state: TdApi.AuthorizationState) {
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                val baseDir = File(context.filesDir, "tdlib")
                val params = TdApi.SetTdlibParameters().apply {
                    databaseDirectory = File(baseDir, "db").absolutePath
                    filesDirectory = File(baseDir, "files").absolutePath
                    useMessageDatabase = true
                    useChatInfoDatabase = true
                    useFileDatabase = true
                    useSecretChats = false
                    apiId = BuildConfig.API_ID
                    apiHash = BuildConfig.API_HASH
                    systemLanguageCode = "uz"
                    deviceModel = Build.MODEL
                    systemVersion = Build.VERSION.RELEASE
                    applicationVersion = BuildConfig.VERSION_NAME
                }
                client?.send(params, null)
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> _authState.value = AuthState.WaitPhone
            is TdApi.AuthorizationStateWaitCode -> _authState.value = AuthState.WaitCode
            is TdApi.AuthorizationStateWaitPassword -> _authState.value = AuthState.WaitPassword(state.passwordHint)
            is TdApi.AuthorizationStateReady -> {
                _authError.value = null
                _authState.value = AuthState.Ready
                loadChats()
            }
            is TdApi.AuthorizationStateClosed -> {
                client = null
                start()
            }
        }
    }

    fun sendPhoneNumber(phone: String) {
        _authError.value = null
        client?.send(TdApi.SetAuthenticationPhoneNumber(phone.trim(), null)) { res ->
            if (res is TdApi.Error) _authError.value = res.message
        }
    }

    fun sendCode(code: String) {
        _authError.value = null
        client?.send(TdApi.CheckAuthenticationCode(code.trim())) { res ->
            if (res is TdApi.Error) _authError.value = res.message
        }
    }

    fun sendPassword(password: String) {
        _authError.value = null
        client?.send(TdApi.CheckAuthenticationPassword(password)) { res ->
            if (res is TdApi.Error) _authError.value = res.message
        }
    }

    fun loadChats(limit: Int = 100) {
        client?.send(TdApi.LoadChats(TdApi.ChatListMain(), limit), null)
    }

    fun openChat(chatId: Long) {
        activeChatId = chatId
        client?.send(TdApi.OpenChat(chatId), null)
        refreshActiveMessages(chatId)
        fetchHistory(chatId, fromMessageId = 0L, autoContinue = true)
    }

    fun closeChat() {
        activeChatId?.let { client?.send(TdApi.CloseChat(it), null) }
        activeChatId = null
        _messages.value = emptyList()
    }

    fun loadOlderMessages(chatId: Long) {
        val oldestId = rawMessages[chatId]?.let { synchronized(it) { it.minOfOrNull { m -> m.id } } } ?: 0L
        fetchHistory(chatId, fromMessageId = oldestId, autoContinue = false)
    }

    fun fetchHistory(chatId: Long, fromMessageId: Long = 0L, autoContinue: Boolean = false) {
        client?.send(TdApi.GetChatHistory(chatId, fromMessageId, 0, 50, false)) { res ->
            if (res is TdApi.Messages) {
                val list = rawMessages.getOrPut(chatId) { mutableListOf() }
                var totalSize = 0
                var oldestId = 0L
                synchronized(list) {
                    res.messages.forEach { m ->
                        if (list.none { it.id == m.id }) list.add(m)
                    }
                    list.sortBy { it.date }
                    totalSize = list.size
                    oldestId = list.minOfOrNull { it.id } ?: 0L
                }
                if (activeChatId == chatId) {
                    refreshActiveMessages(chatId)
                    val ids = res.messages.map { it.id }.toLongArray()
                    if (ids.isNotEmpty()) markMessagesRead(chatId, ids)
                }
                if (autoContinue && res.messages.isNotEmpty() && totalSize < 30 && oldestId != 0L) {
                    fetchHistory(chatId, fromMessageId = oldestId, autoContinue = false)
                }
            }
        }
    }

    private fun markMessagesRead(chatId: Long, messageIds: LongArray) {
        if (messageIds.isEmpty()) return
        client?.send(TdApi.ViewMessages(chatId, messageIds, null, false), null)
    }

    fun sendTextMessage(chatId: Long, text: String, replyToMessageId: Long = 0L) {
        if (text.isBlank()) return
        val content = TdApi.InputMessageText().apply {
            this.text = TdApi.FormattedText(text.trim(), null)
        }
        val replyTo = if (replyToMessageId != 0L) {
            TdApi.InputMessageReplyToMessage().apply {
                messageId = replyToMessageId
            }
        } else null
        client?.send(TdApi.SendMessage(chatId, null, replyTo, null, null, content)) { res ->
            if (res is TdApi.Ok || res is TdApi.Message) {
                _events.tryEmit(ChatEvent.OutgoingSent(chatId))
            }
        }
    }

    fun sendVoiceMessage(chatId: Long, filePath: String, durationSeconds: Int) {
        val inputFile = TdApi.InputFileLocal(filePath)
        val content = TdApi.InputMessageVoiceNote().apply {
            voiceNote = inputFile
            duration = durationSeconds
        }
        client?.send(TdApi.SendMessage(chatId, null, null, null, null, content), null)
    }

    fun forwardMessage(fromChatId: Long, messageId: Long, toChatId: Long, withoutAuthor: Boolean) {
        client?.send(
            TdApi.ForwardMessages(
                toChatId,
                null,
                fromChatId,
                longArrayOf(messageId),
                null,
                withoutAuthor,
                false
            ),
            null
        )
    }

    fun deleteMessage(chatId: Long, messageId: Long) {
        client?.send(TdApi.DeleteMessages(chatId, longArrayOf(messageId), true), null)
    }

    fun downloadFile(fileId: Int) {
        client?.send(TdApi.DownloadFile(fileId, 32, 0, 0, false), null)
    }

    fun openCommentsThread(chatId: Long, messageId: Long, onReady: (Long) -> Unit) {
        client?.send(TdApi.GetMessageThread(chatId, messageId)) { res ->
            if (res is TdApi.MessageThreadInfo) {
                scope.launch(Dispatchers.Main) {
                    onReady(res.chatId)
                }
            }
        }
    }

    private fun refreshChatList() {
        val items = chatsCache.values.mapNotNull { chat ->
            val pos = chat.positions.firstOrNull { it.list is TdApi.ChatListMain }
            val order = pos?.order ?: 0L
            if (order == 0L && chat.lastMessage == null) return@mapNotNull null

            val type = chat.type
            val isPrivate = type is TdApi.ChatTypePrivate
            val isBot = if (type is TdApi.ChatTypePrivate) {
                usersCache[type.userId]?.type is TdApi.UserTypeBot
            } else false
            val isChannel = (type as? TdApi.ChatTypeSupergroup)?.isChannel == true
            val isGroup = (type is TdApi.ChatTypeBasicGroup) || (type is TdApi.ChatTypeSupergroup && !type.isChannel)

            val canSend = when (type) {
                is TdApi.ChatTypePrivate, is TdApi.ChatTypeSecret -> true
                is TdApi.ChatTypeBasicGroup -> chat.permissions.canSendBasicMessages
                is TdApi.ChatTypeSupergroup -> {
                    val sg = supergroupsCache[type.supergroupId]
                    if (type.isChannel) {
                        when (val st = sg?.status) {
                            is TdApi.ChatMemberStatusCreator -> true
                            is TdApi.ChatMemberStatusAdministrator -> st.rights.canPostMessages
                            else -> false
                        }
                    } else {
                        chat.permissions.canSendBasicMessages
                    }
                }
                else -> false
            }

            ChatSummary(
                id = chat.id,
                title = chat.title.ifBlank { "Nomsiz chat" },
                lastMessageText = chat.lastMessage?.let { describeContentShort(it.content) } ?: "",
                unreadCount = chat.unreadCount,
                order = order,
                isPrivate = isPrivate && !isBot,
                isGroup = isGroup,
                isChannel = isChannel,
                isBot = isBot,
                canSendMessages = canSend,
                lastReadInboxMessageId = chat.lastReadInboxMessageId
            )
        }.sortedByDescending { it.order }
        _chats.value = items
    }

    private fun refreshActiveMessages(chatId: Long) {
        val list = rawMessages[chatId]?.let { synchronized(it) { it.toList() } } ?: return
        val sdf = SimpleDateFormat("HH:mm", Locale.getDefault())
        _messages.value = list.map { m ->
            val (mediaLabel, fileObj) = extractMedia(m.content)
            val fileId = fileObj?.id
            val fileState = fileId?.let { _fileStates.value[it] }
            val isDownloaded = fileState?.isCompleted ?: (fileObj?.local?.isDownloadingCompleted == true)
            val progress = fileState?.percent ?: if (isDownloaded) 100 else 0
            val localPath = fileObj?.local?.path?.takeIf { it.isNotBlank() }

            val replyCount = (m.interactionInfo?.replyInfo?.replyCount) ?: 0
            val canComments = m.isChannelPost && m.interactionInfo?.replyInfo != null
            val reactions = m.interactionInfo?.reactions?.reactions?.joinToString(", ") { r ->
                val emoji = (r.type as? TdApi.ReactionTypeEmoji)?.emoji ?: "reaksiya"
                "$emoji ${r.totalCount}"
            }

            ChatMessageItem(
                id = m.id,
                chatId = m.chatId,
                senderName = if (m.isOutgoing) "Siz" else resolveSenderName(m.senderId),
                isOutgoing = m.isOutgoing,
                timeText = sdf.format(Date(m.date * 1000L)),
                text = extractText(m.content),
                mediaTypeLabel = mediaLabel,
                fileId = fileId,
                localFilePath = localPath,
                isDownloaded = isDownloaded,
                downloadProgress = progress,
                reactionSummary = reactions?.takeIf { it.isNotBlank() },
                commentCount = replyCount,
                canGetComments = canComments,
                canBeDeleted = true
            )
        }
    }

    private fun resolveSenderName(sender: TdApi.MessageSender): String {
        return when (sender) {
            is TdApi.MessageSenderUser -> {
                val u = usersCache[sender.userId]
                if (u != null) listOf(u.firstName, u.lastName).filter { it.isNotBlank() }.joinToString(" ")
                else {
                    client?.send(TdApi.GetUser(sender.userId), null)
                    "Foydalanuvchi"
                }
            }
            is TdApi.MessageSenderChat -> chatsCache[sender.chatId]?.title ?: "Kanal"
            else -> "Noma’lum"
        }
    }

    private fun extractText(content: TdApi.MessageContent): String {
        return when (content) {
            is TdApi.MessageText -> content.text.text
            is TdApi.MessagePhoto -> content.caption.text
            is TdApi.MessageVideo -> content.caption.text
            is TdApi.MessageAnimation -> content.caption.text
            is TdApi.MessageVoiceNote -> content.caption.text
            is TdApi.MessageAudio -> listOf(content.audio.performer, content.audio.title, content.caption.text)
                .filter { it.isNotBlank() }.joinToString(" — ")
            is TdApi.MessageDocument -> listOf(content.document.fileName, content.caption.text)
                .filter { it.isNotBlank() }.joinToString(" — ")
            is TdApi.MessagePoll -> "So‘rovnoma: ${content.poll.question.text}"
            else -> ""
        }
    }

    private fun extractMedia(content: TdApi.MessageContent): Pair<String?, TdApi.File?> {
        return when (content) {
            is TdApi.MessageVoiceNote -> "Ovozli xabar (${content.voiceNote.duration} soniya)" to content.voiceNote.voice
            is TdApi.MessageAudio -> "Audio (${content.audio.duration} soniya)" to content.audio.audio
            is TdApi.MessageVideo -> "Video (${content.video.duration} soniya)" to content.video.video
            is TdApi.MessageAnimation -> "GIF animatsiya" to content.animation.animation
            is TdApi.MessagePhoto -> "Rasm" to content.photo.sizes.lastOrNull()?.photo
            is TdApi.MessageDocument -> "Fayl" to content.document.document
            is TdApi.MessageSticker -> "Stiker ${content.sticker.emoji}" to null
            else -> null to null
        }
    }

    private fun describeContentShort(content: TdApi.MessageContent): String {
        return when (content) {
            is TdApi.MessageText -> content.text.text
            is TdApi.MessageVoiceNote -> "Ovozli xabar"
            is TdApi.MessageAudio -> "Audio: ${content.audio.title}"
            is TdApi.MessageVideo -> "Video"
            is TdApi.MessageAnimation -> "GIF"
            is TdApi.MessagePhoto -> "Rasm"
            is TdApi.MessageDocument -> "Fayl: ${content.document.fileName}"
            is TdApi.MessageSticker -> "Stiker ${content.sticker.emoji}"
            is TdApi.MessagePoll -> "So‘rovnoma"
            else -> "Xabar"
        }
    }
}
