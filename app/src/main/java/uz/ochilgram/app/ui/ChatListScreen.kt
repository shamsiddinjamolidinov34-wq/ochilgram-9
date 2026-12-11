package uz.ochilgram.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uz.ochilgram.app.tdlib.ChatCategory
import uz.ochilgram.app.tdlib.ChatSummary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatListScreen(
    chats: List<ChatSummary>,
    onOpenChat: (ChatSummary) -> Unit,
    onOpenSettings: () -> Unit
) {
    var selectedCategory by remember { mutableStateOf(ChatCategory.ALL) }
    var showCategoryDialog by remember { mutableStateOf(false) }

    val filteredChats = remember(chats, selectedCategory) {
        when (selectedCategory) {
            ChatCategory.ALL -> chats
            ChatCategory.PRIVATE -> chats.filter { it.isPrivate }
            ChatCategory.GROUPS -> chats.filter { it.isGroup }
            ChatCategory.CHANNELS -> chats.filter { it.isChannel }
            ChatCategory.BOTS -> chats.filter { it.isBot }
            ChatCategory.UNREAD -> chats.filter { it.unreadCount > 0 }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Ochilgram") },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Maxsus qulayliklar sozlamalari"
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            OutlinedButton(
                onClick = { showCategoryDialog = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .semantics {
                        contentDescription = "Toifani tanlang: hozir ${selectedCategory.label} bo‘limida turibdi, ${filteredChats.size} ta suhbat. O‘zgartirish uchun ikki marta bosing"
                    }
            ) {
                Icon(Icons.Default.FilterList, contentDescription = null)
                Text(
                    text = "  Toifani tanlang: ${selectedCategory.label} (${filteredChats.size})",
                    style = MaterialTheme.typography.titleSmall
                )
            }

            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(filteredChats, key = { it.id }) { chat ->
                    val unreadDesc = if (chat.unreadCount > 0) ", ${chat.unreadCount} ta o‘qilmagan xabar" else ""
                    val fullDesc = "${chat.title}$unreadDesc. Oxirgi xabar: ${chat.lastMessageText}"
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenChat(chat) }
                            .semantics(mergeDescendants = true) {
                                contentDescription = fullDesc
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = chat.title,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (chat.lastMessageText.isNotBlank()) {
                                Text(
                                    text = chat.lastMessageText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (chat.unreadCount > 0) {
                            Text(
                                text = chat.unreadCount.toString(),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }

    if (showCategoryDialog) {
        AlertDialog(
            onDismissRequest = { showCategoryDialog = false },
            title = { Text("Toifani tanlang") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChatCategory.entries.forEach { cat ->
                        val count = when (cat) {
                            ChatCategory.ALL -> chats.size
                            ChatCategory.PRIVATE -> chats.count { it.isPrivate }
                            ChatCategory.GROUPS -> chats.count { it.isGroup }
                            ChatCategory.CHANNELS -> chats.count { it.isChannel }
                            ChatCategory.BOTS -> chats.count { it.isBot }
                            ChatCategory.UNREAD -> chats.count { it.unreadCount > 0 }
                        }
                        val isSelected = cat == selectedCategory
                        if (isSelected) {
                            Button(
                                onClick = {
                                    selectedCategory = cat
                                    showCategoryDialog = false
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("${cat.label} ($count) — tanlangan")
                            }
                        } else {
                            OutlinedButton(
                                onClick = {
                                    selectedCategory = cat
                                    showCategoryDialog = false
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("${cat.label} ($count)")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCategoryDialog = false }) {
                    Text("Yopish")
                }
            }
        )
    }
}
