package wmbridge

import (
	"encoding/json"
)

type EventSink interface {
	OnEvent(event string) string
}

type jsonEvents struct{ sink EventSink }

type evMedia struct {
	Handle    string `json:"handle"`
	Size      int64  `json:"size,omitempty"`
	Animated  bool   `json:"animated,omitempty"`
	FileName  string `json:"file_name,omitempty"`
	DurationS int    `json:"duration_s,omitempty"`
}

type evContent struct {
	Kind      string   `json:"kind"`
	Text      string   `json:"text,omitempty"`
	Media     *evMedia `json:"media,omitempty"`
	Latitude  float64  `json:"latitude,omitempty"`
	Longitude float64  `json:"longitude,omitempty"`
}

type evQuote struct {
	Text string `json:"text,omitempty"`
	Kind string `json:"kind,omitempty"`
}

type evMessage struct {
	ChatID     string    `json:"chat_id"`
	MessageID  string    `json:"message_id"`
	SenderID   string    `json:"sender_id"`
	SenderName string    `json:"sender_name"`
	Timestamp  int64     `json:"timestamp"`
	Outgoing   bool      `json:"outgoing"`
	Content    evContent `json:"content"`
	ReplyToID  string    `json:"reply_to_id,omitempty"`
	Edited     bool      `json:"edited,omitempty"`
	Forwarded  bool      `json:"forwarded,omitempty"`
	Quote      *evQuote  `json:"quote,omitempty"`
	Read       bool      `json:"read,omitempty"`
	History    bool      `json:"history,omitempty"`
}

var kindOfType = map[string]string{
	"": "text", "image": "photo", "audio": "voice", "music": "audio", "gif": "video",
	"livelocation": "live_location", "groupinvite": "invite",
}

func contentOf(msgType, text, fileId string, fileSize int64, lat, lon float64) evContent {
	kind, ok := kindOfType[msgType]
	if !ok {
		kind = msgType
	}
	c := evContent{Kind: kind, Text: text, Latitude: lat, Longitude: lon}
	if fileId != "" {
		c.Media = &evMedia{Handle: fileId, Size: fileSize, Animated: msgType == "gif"}
		if msgType == "music" {
			c.Media.FileName, c.Media.DurationS = musicMeta(fileId)
		}
	}
	return c
}

func (j jsonEvents) emit(name string, data any) string {
	b, err := json.Marshal(map[string]any{"event": name, "data": data})
	if err != nil {
		return ""
	}
	return j.sink.OnEvent(string(b))
}

type obj = map[string]any

func (j jsonEvents) OnStateChanged(state string) { j.emit("connection", obj{"state": state}) }
func (j jsonEvents) OnQrCode(code string)        { j.emit("login", obj{"kind": "show_qr", "qr": code}) }
func (j jsonEvents) OnPairCode(code string)      { j.emit("pair_code", obj{"code": code}) }
func (j jsonEvents) OnPairError(code string)     { j.emit("pair_error", obj{"code": code}) }
func (j jsonEvents) OnContact(id, name, phone string, isSelf, isGroup, isSaved bool) {
	j.emit("contact", obj{"user_id": id, "name": name, "phone": phone, "self": isSelf, "group": isGroup, "saved": isSaved})
}
func (j jsonEvents) OnChat(chatId, name string, unreadCount int, isArchived bool, lastMessageTime int64) {
	j.emit("chat", obj{"chat_id": chatId, "title": name, "unread_count": unreadCount, "archived": isArchived,
		"last_activity": lastMessageTime})
}
func (j jsonEvents) OnContactsSynced() { j.emit("contacts_synced", obj{}) }
func (j jsonEvents) OnMessage(chatId, msgId, senderId, text string, fromMe bool, timeSent int64, isRead bool,
	msgType, fileId string, fileSize int64, latitude, longitude float64, isHistory, isEdited bool,
	quotedId, quotedText, quotedType, senderName string, isForwarded bool) {
	m := evMessage{ChatID: chatId, MessageID: msgId, SenderID: senderId, SenderName: senderName,
		Timestamp: timeSent, Outgoing: fromMe, Content: contentOf(msgType, text, fileId, fileSize, latitude, longitude),
		ReplyToID: quotedId, Edited: isEdited, Forwarded: isForwarded, Read: isRead, History: isHistory}
	if quotedText != "" || quotedType != "" {
		m.Quote = &evQuote{Text: quotedText, Kind: quotedType}
	}
	j.emit("message", m)
}
func (j jsonEvents) OnMessageDeleted(chatId, msgId string) {
	j.emit("messages_deleted", obj{"chat_id": chatId, "message_ids": []string{msgId}})
}
func (j jsonEvents) OnMessageDeletedForMe(chatId, msgId string) {
	j.emit("messages_deleted", obj{"chat_id": chatId, "message_ids": []string{msgId}, "for_me": true})
}
func (j jsonEvents) OnReaction(chatId, msgId, senderId, emoji string, reactedAt int64) {
	j.emit("reaction", obj{"chat_id": chatId, "message_id": msgId, "sender_id": senderId, "emoji": emoji,
		"timestamp": reactedAt})
}
func (j jsonEvents) OnPoll(chatId, msgId string, options []string, multi bool) {
	j.emit("poll", obj{"chat_id": chatId, "message_id": msgId, "options": options, "multiple": multi})
}
func (j jsonEvents) OnPollVote(chatId, pollId, voterId string, choices []string, votedAt int64) {
	j.emit("poll_votes", obj{"chat_id": chatId, "message_id": pollId,
		"votes": []obj{{"voter_id": voterId, "choices": choices, "stamp": votedAt}}})
}
func (j jsonEvents) OnPollClosed(chatId, msgId string) {
	j.emit("poll_closed", obj{"chat_id": chatId, "message_id": msgId})
}
func (j jsonEvents) OnServerId(chatId, msgId string, serverId int64) {
	j.emit("server_id", obj{"chat_id": chatId, "message_id": msgId, "server_id": serverId})
}
func (j jsonEvents) OnReactionCounts(chatId, msgId string, serverId int64, counts []reactionCount) {
	j.emit("reactions", obj{"chat_id": chatId, "message_id": msgId, "server_id": serverId, "reactions": counts})
}
func (j jsonEvents) OnFileDownloaded(chatId, msgId, filePath string, status int) {
	j.emit("downloaded", obj{"chat_id": chatId, "message_id": msgId, "path": filePath, "status": status})
}
func (j jsonEvents) OnDownloadProgress(chatId, msgId string, done, total int64) {
	j.emit("download_progress", obj{"chat_id": chatId, "message_id": msgId, "received": done, "total": total})
}
func (j jsonEvents) OnThumbnail(chatId, msgId string, data []byte) {
	j.emit("thumbnail", obj{"chat_id": chatId, "message_id": msgId, "data": data})
}
func (j jsonEvents) OnMessageRead(chatId, msgId string) {
	j.emit("delivery", obj{"chat_id": chatId, "message_ids": []string{msgId}, "status": "read"})
}
func (j jsonEvents) OnMessagePlayed(chatId, msgId string) {
	j.emit("played", obj{"chat_id": chatId, "message_ids": []string{msgId}})
}
func (j jsonEvents) OnChatReadSelf(chatId, msgId string) {
	j.emit("read_self", obj{"chat_id": chatId, "message_id": msgId})
}
func (j jsonEvents) OnMessageRef(chatId string, msgIds []string, senderId, reason string) {
	j.emit("message_ref", obj{"chat_id": chatId, "message_ids": msgIds, "sender_id": senderId, "reason": reason})
}
func (j jsonEvents) OnMessageSendFailed(chatId, msgId string) {
	j.emit("send_failed", obj{"chat_id": chatId, "message_id": msgId})
}
func (j jsonEvents) OnMute(chatId string, muted bool) {
	j.emit("chat_flag", obj{"chat_id": chatId, "muted": muted})
}
func (j jsonEvents) OnArchive(chatId string, archived bool) {
	j.emit("chat_flag", obj{"chat_id": chatId, "archived": archived})
}
func (j jsonEvents) OnPin(chatId string, pinned bool) {
	j.emit("chat_flag", obj{"chat_id": chatId, "pinned": pinned})
}
func (j jsonEvents) OnChatAnchor(chatId, msgId, senderId string, fromMe bool, timestamp int64, live bool) {
	j.emit("anchor", obj{"chat_id": chatId, "message_id": msgId, "sender_id": senderId, "outgoing": fromMe,
		"timestamp": timestamp, "live": live})
}
func (j jsonEvents) OnStorageFlags(entries []storageFlag) []string {
	var missing []string
	json.Unmarshal([]byte(j.emit("storage_flags", obj{"entries": entries})), &missing)
	return missing
}
func (j jsonEvents) OnChatDeleted(chatId string, deleteMedia bool) {
	j.emit("chat_removed", obj{"chat_id": chatId, "delete_media": deleteMedia})
}
func (j jsonEvents) OnAvatarChanged(chatId string) { j.emit("avatar_changed", obj{"chat_id": chatId}) }
func (j jsonEvents) OnChatState(chatId, userId, state string) {
	j.emit("presence", obj{"chat_id": chatId, "user_id": userId, "state": state})
}
func (j jsonEvents) OnPresence(userId string, isOnline bool, lastSeen int64) {
	state := "offline"
	if isOnline {
		state = "online"
	}
	j.emit("presence", obj{"user_id": userId, "state": state, "last_seen": lastSeen})
}
func (j jsonEvents) OnSyncProgress(progress int) { j.emit("sync", obj{"progress": progress}) }
func (j jsonEvents) OnChatHistoryDelivered(chatId string, count int, forExport bool, oldestId string,
	oldestTime int64, oldestFromMe bool) {
	j.emit("history_page", obj{"chat_id": chatId, "count": count, "for_export": forExport,
		"oldest_id": oldestId, "oldest_ts": oldestTime, "oldest_outgoing": oldestFromMe})
}
func (j jsonEvents) OnExportMessage(chatId, msgId, senderId, text string, fromMe bool, timeSent int64,
	msgType, fileId, senderName string, isEdited bool) {
	j.emit("export_message", evMessage{ChatID: chatId, MessageID: msgId, SenderID: senderId,
		SenderName: senderName, Timestamp: timeSent, Outgoing: fromMe,
		Content: contentOf(msgType, text, fileId, 0, 0, 0), Edited: isEdited})
}
func (j jsonEvents) OnExportRevoke(chatId, msgId string) {
	j.emit("export_revoke", obj{"chat_id": chatId, "message_id": msgId})
}
func (j jsonEvents) OnCall(callId, chatId, state, reason string) {
	j.emit("call", obj{"call_id": callId, "chat_id": chatId, "state": state, "reason": reason})
}
func (j jsonEvents) OnLog(level int, message string) {
	j.emit("log", obj{"level": level, "message": message})
}
