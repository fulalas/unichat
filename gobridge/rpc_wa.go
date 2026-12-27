package wmbridge

import (
	"strings"
)

type profileUpdate struct {
	Name  *string `json:"name"`
	About *string `json:"about"`
}

func waSend(connId int, p sendParams) (any, error) {
	qid, qtext, qsender := p.Quote.parts()
	var id string
	switch p.FileKind {
	case "":
		id = sendTextReply(connId, p.ChatID, p.MessageID, p.Text, qid, qtext, qsender, p.Mentions, p.LinkPreview)
	case "photo":
		id = sendImageMessage(connId, p.ChatID, p.MessageID, p.FilePath, p.Text, qid, qtext, qsender, p.ViewOnce)
	case "video":
		id = sendVideoMessage(connId, p.ChatID, p.MessageID, p.FilePath, p.Text, qid, qtext, qsender, p.ViewOnce, p.Animated)
	case "voice":
		id = sendAudioMessage(connId, p.ChatID, p.MessageID, p.FilePath, p.DurationS, qid, qtext, qsender, p.Waveform, p.ViewOnce)
	case "document":
		id = sendDocumentMessage(connId, p.ChatID, p.MessageID, p.FilePath, p.FileName, p.Mime, p.Text, qid, qtext, qsender)
	case "sticker":
		id = sendStickerMessage(connId, p.ChatID, p.MessageID, p.FilePath, p.Width, p.Height, p.Animated, qid, qtext, qsender)
	case "location":
		id = sendLocation(connId, p.ChatID, p.MessageID, p.Latitude, p.Longitude)
	case "contact":
		id = sendContactMessage(connId, p.ChatID, p.MessageID, p.ContactName, p.Vcard)
	case "poll":
		if p.Poll == nil {
			return nil, fail("bad_request", "poll missing")
		}
		id = sendPoll(connId, p.ChatID, p.MessageID, p.Poll.Question, p.Poll.Options, p.Poll.Multiple)
	default:
		return nil, fail("unsupported", "file_kind "+p.FileKind)
	}
	return idOr(id, errFailed)
}

func isChannelLink(link string) bool { return strings.Contains(link, "/channel/") }

var waMethods = map[string]rpcHandler{
	"has_session": method(func(c int, _ none) (any, error) { return obj{"linked": hasSession(c)}, nil }),
	"start": method(func(c int, _ none) (any, error) {
		if !connect(c) {
			return nil, fail("offline", "")
		}
		return obj{"edit_window_s": editWindowSeconds()}, nil
	}),
	"disconnect":     method(func(c int, _ none) (any, error) { disconnect(c); return done, nil }),
	"start_login":    method(func(c int, _ none) (any, error) { return okIf(startLogin(c)) }),
	"stop_login":     method(func(c int, _ none) (any, error) { stopLogin(c); return done, nil }),
	"pair_phone":     method(func(c int, p textParam) (any, error) { return okIf(requestPairCode(c, p.Phone)) }),
	"logout":         method(func(c int, _ none) (any, error) { logout(c); return done, nil }),
	"self_id":        method(func(c int, _ none) (any, error) { return obj{"user_id": getSelfId(c)}, nil }),
	"new_message_id": method(func(c int, _ none) (any, error) { return obj{"message_id": newMessageId(c)}, nil }),
	"send":           method(waSend),
	"edit": method(func(c int, p editParams) (any, error) {
		qid, qtext, qsender := p.Quote.parts()
		return okIf(editMessage(c, p.ChatID, p.MessageID, p.Text, p.Timestamp, p.Handle, qid, qtext, qsender,
			p.Mentions, p.LinkPreview))
	}),
	"delete_for_everyone": method(func(c int, p refsParam) (any, error) {
		ok := true
		for _, m := range p.Messages {
			ok = deleteMessageForEveryone(c, p.ChatID, m.MessageID) && ok
		}
		return okIf(ok)
	}),
	"delete_for_me": method(func(c int, p refsParam) (any, error) {
		return okIf(len(p.Messages) > 0 && deleteMessagesForMe(c, p.ChatID, p.Messages))
	}),
	"media_info": method(func(c int, p mediaParam) (any, error) {
		return mediaInfo(p.Handle), nil
	}),
	"forward": method(func(c int, p forwardParams) (any, error) {
		if len(p.Contents) != 1 {
			return nil, fail("bad_request", "one content expected")
		}
		m := p.Contents[0]
		return idOr(forwardMedia(c, p.ChatID, p.MessageID, m.Media.Handle, m.Text, m.Media.LocalPath), errFailed)
	}),
	"download": method(func(c int, p downloadParams) (any, error) {
		return obj{"path": downloadFile(c, p.ChatID, p.MessageID, p.Media.Handle, p.Outgoing, p.SenderID)}, nil
	}),
	"cancel_download": method(func(c int, p chatMsgParam) (any, error) {
		cancelDownload(p.ChatID, p.MessageID)
		return done, nil
	}),
	"refetch": method(func(c int, p refsParam) (any, error) {
		return okIf(requestMessagesResend(c, p.ChatID, p.Messages))
	}),
	"history": method(func(c int, p historyParams) (any, error) {
		return okIf(requestChatHistory(c, p.ChatID, p.BeforeID, p.BeforeTS, p.BeforeOutgoing, p.Limit, p.ForExport))
	}),
	"privacy": method(func(c int, _ none) (any, error) {
		levels := getPrivacySettings(c)
		if levels == nil {
			return nil, errFailed
		}
		return obj{"levels": levels}, nil
	}),
	"set_privacy": method(func(c int, p textParam) (any, error) { return okIf(setPrivacySetting(c, p.Setting, p.Level)) }),
	"profile": method(func(c int, _ none) (any, error) {
		return obj{"user_id": getSelfId(c), "name": getMyName(c), "about": getMyAbout(c)}, nil
	}),
	"person": method(func(c int, p textParam) (any, error) { return obj{"about": getUserAbout(c, p.UserID)}, nil }),
	"chat_for_phone": method(func(c int, p textParam) (any, error) {
		return chatResult(resolveNumber(c, p.Phone), resolveNumberFailed)
	}),
	"update_profile": method(func(c int, p profileUpdate) (any, error) {
		ok := true
		if p.Name != nil {
			ok = setMyName(c, *p.Name) && ok
		}
		if p.About != nil {
			ok = setAbout(c, *p.About) && ok
		}
		return okIf(ok)
	}),
	"set_avatar": method(func(c int, p textParam) (any, error) { return okIf(setProfilePicture(c, p.Path)) }),
	"mark_read": method(func(c int, p refsParam) (any, error) {
		for _, m := range p.Messages {
			markRead(c, p.ChatID, m.SenderID, m.MessageID, m.Timestamp)
		}
		return done, nil
	}),
	"mark_listened": method(func(c int, p chatMsgParam) (any, error) {
		markVoicePlayed(c, p.ChatID, p.SenderID, p.MessageID)
		return done, nil
	}),
	"set_online": method(func(c int, p presenceParams) (any, error) { setOnline(c, p.Online); return done, nil }),
	"watch_chats": method(func(c int, p presenceParams) (any, error) {
		for _, id := range p.ChatIDs {
			subscribePresence(c, id)
		}
		return done, nil
	}),
	"muted_chats": method(func(c int, p presenceParams) (any, error) {
		return obj{"chat_ids": mutedChats(c, p.ChatIDs)}, nil
	}),
	"set_muted": method(func(c int, p flagParam) (any, error) { return okIf(setMute(c, p.ChatID, p.Muted)) }),
	"set_archived": method(func(c int, p flagParam) (any, error) {
		return okIf(setArchived(c, p.ChatID, p.Archived, p.Last))
	}),
	"set_pinned": method(func(c int, p flagParam) (any, error) { return okIf(setPinned(c, p.ChatID, p.Pinned)) }),
	"delete_chat": method(func(c int, p refsParam) (any, error) {
		return okIf(deleteChat(c, p.ChatID, p.newest(), p.DeleteMedia))
	}),
	"leave_chat":       method(func(c int, p chatParam) (any, error) { return okIf(leaveChat(c, p.ChatID)) }),
	"channel_can_post": method(func(c int, p chatParam) (any, error) { return obj{"can_post": newsletterCanPost(c, p.ChatID)}, nil }),
	"resolve_chat_id":  method(func(c int, p chatParam) (any, error) { return obj{"chat_id": resolveChatId(c, p.ChatID)}, nil }),
	"contact_avatar": method(func(c int, p textParam) (any, error) {
		switch {
		case p.Cached:
			return obj{"path": getCachedAvatarPath(c, p.UserID)}, nil
		case p.Full:
			return obj{"path": getAvatarFullPath(c, p.UserID)}, nil
		default:
			return obj{"path": getAvatarPath(c, p.UserID)}, nil
		}
	}),
	"vote_poll": method(func(c int, p voteParams) (any, error) {
		return okIf(votePoll(c, p.ChatID, p.MessageID, p.SenderID, p.Outgoing, p.Options))
	}),
	"react": method(func(c int, p reactParams) (any, error) {
		if p.ServerID > 0 {
			return okIf(newsletterReact(c, p.ChatID, p.ServerID, p.Emoji))
		}
		return okIf(sendReaction(c, p.ChatID, p.MessageID, p.SenderID, p.Outgoing, p.Emoji))
	}),
	"recent_conversations": method(func(c int, _ none) (any, error) { return okIf(requestRecentConversations(c)) }),
	"full_history": method(func(c int, p struct {
		FromMs int64 `json:"from_ms"`
		Days   int   `json:"days"`
	}) (any, error) {
		return okIf(requestFullHistory(c, p.FromMs, p.Days))
	}),
	"full_app_state_sync": method(func(c int, _ none) (any, error) { return okIf(fullAppStateSync(c)) }),
	"request_unavailable": method(func(c int, p chatMsgParam) (any, error) {
		return okIf(requestUnavailableMessage(c, p.ChatID, p.SenderID, p.MessageID))
	}),
	"channel_page": method(func(c int, p historyParams) (any, error) {
		return obj{"count": fetchNewsletterPage(c, p.ChatID, p.Before, p.Limit)}, nil
	}),
	"channel_open": method(func(c int, p chatParam) (any, error) { return obj{"until": newsletterOpen(c, p.ChatID)}, nil }),
	"link_preview": method(func(c int, p textParam) (any, error) {
		if isChannelLink(p.Link) {
			return channelLinkPreview(c, p.Link), nil
		}
		return groupLinkPreview(c, p.Link), nil
	}),
	"join_link": method(func(c int, p textParam) (any, error) {
		id := ""
		if isChannelLink(p.Link) {
			id = followChannelLink(c, p.Link)
		} else {
			id = joinGroupLink(c, p.Link)
		}
		if id == joinRequested {
			return nil, nil
		}
		return strResult("chat_id", id)
	}),
	"full_history_on_link": method(func(c int, p textParam) (any, error) { setFullHistoryOnLink(p.Enabled); return done, nil }),
	"group_info": method(func(c int, p chatParam) (any, error) {
		return orFailed(getGroupDetails(c, p.ChatID))
	}),
	"create_group": method(func(c int, p membersParam) (any, error) {
		return strResult("chat_id", createGroup(c, p.Name, p.UserIDs))
	}),
	"change_members": method(func(c int, p membersParam) (any, error) {
		failed := changeGroupMembers(c, p.ChatID, p.UserIDs, p.Change)
		if failed == nil {
			return nil, errFailed
		}
		return obj{"failed": failed}, nil
	}),
	"set_group_name":        method(func(c int, p textParam) (any, error) { return okIf(setGroupName(c, p.ChatID, p.Name)) }),
	"set_group_description": method(func(c int, p textParam) (any, error) { return okIf(setGroupDescription(c, p.ChatID, p.Description)) }),
	"set_group_photo":       method(func(c int, p textParam) (any, error) { return okIf(setGroupPhoto(c, p.ChatID, p.Path)) }),
	"set_group_flag": method(func(c int, p flagParam) (any, error) {
		return okIf(setGroupFlag(c, p.ChatID, p.Flag, p.Enabled))
	}),
	"invite_link": method(func(c int, p textParam) (any, error) {
		return strResult("link", groupInviteLink(c, p.ChatID, p.Reset))
	}),
}
