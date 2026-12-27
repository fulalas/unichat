package wmbridge

const sgWindowSeconds = 24 * 60 * 60

func sgErr(code string) error {
	if code == "" {
		return nil
	}
	return fail("failed", code)
}

func sgDone(code string) (any, error) {
	if err := sgErr(code); err != nil {
		return nil, err
	}
	return done, nil
}

func sgSendKind(p sendParams) (any, error) {
	qid, qtext, qsender := p.Quote.parts()
	var id string
	switch p.FileKind {
	case "":
		id = signalSendTextQuoted(p.ChatID, p.MessageID, p.Text, p.Styles, qid, qtext, qsender, p.LinkPreview)
	case "photo", "video", "voice", "document", "sticker":
		id = signalSendAttachment(p.ChatID, p.MessageID, p.FilePath, p.Text, p.Mime, p.FileKind == "voice", p.Animated,
			p.Waveform, p.DurationS, p.ViewOnce)
	case "location":
		id = signalSendLocation(p.ChatID, p.MessageID, p.Latitude, p.Longitude)
	case "contact":
		id = signalSendContact(p.ChatID, p.MessageID, p.ContactName, p.ContactPhones)
	case "poll":
		if p.Poll == nil {
			return nil, fail("bad_request", "poll missing")
		}
		id = signalSendPoll(p.ChatID, p.MessageID, p.Poll.Question, p.Poll.Options, p.Poll.Multiple)
	default:
		return nil, fail("unsupported", "file_kind "+p.FileKind)
	}
	return idOr(id, errFailed)
}

var sgMethods = map[string]rpcHandler{
	"has_session": method(func(_ int, _ none) (any, error) { return obj{"linked": signalHasSession()}, nil }),
	"start": method(func(_ int, _ none) (any, error) {
		if !signalConnect() {
			return nil, fail("offline", "")
		}
		return obj{"edit_window_s": sgWindowSeconds, "revoke_window_s": sgWindowSeconds}, nil
	}),
	"disconnect":    method(func(_ int, _ none) (any, error) { signalDisconnect(); return done, nil }),
	"start_link":    method(func(_ int, p textParam) (any, error) { signalLinkStart(p.Name); return done, nil }),
	"stop_link":     method(func(_ int, _ none) (any, error) { signalLinkStop(); return done, nil }),
	"sync_contacts": method(func(_ int, _ none) (any, error) { return obj{"restored": signalSyncContacts()}, nil }),
	"logout":        method(func(_ int, _ none) (any, error) { signalLogout(); return done, nil }),
	"self_id":       method(func(_ int, _ none) (any, error) { return obj{"user_id": signalSelfID()}, nil }),
	"send":          method(func(_ int, p sendParams) (any, error) { return sgSendKind(p) }),
	"register_start": method(func(_ int, p textParam) (any, error) {
		if err := sgErr(signalRegisterStart(p.Phone)); err != nil {
			return nil, err
		}
		return obj{"captcha": signalRegisterNeedsCaptcha()}, nil
	}),
	"register_captcha": method(func(_ int, p textParam) (any, error) {
		if err := sgErr(signalRegisterSubmitCaptcha(p.Token)); err != nil {
			return nil, err
		}
		return obj{"captcha": signalRegisterNeedsCaptcha()}, nil
	}),
	"register_request_code": method(func(_ int, p textParam) (any, error) {
		transport := "sms"
		if p.Voice {
			transport = "voice"
		}
		if err := sgErr(signalRegisterRequestCode(transport)); err != nil {
			return nil, err
		}
		return obj{"captcha": signalRegisterNeedsCaptcha()}, nil
	}),
	"register_code": method(func(_ int, p textParam) (any, error) { return sgDone(signalRegisterSubmitCode(p.Phone, p.Code)) }),
	"restore_pin":   method(func(_ int, p textParam) (any, error) { return sgDone(signalRestoreFromPIN(p.Pin)) }),
	"discover_contacts": method(func(_ int, p struct {
		Phones []string `json:"phones"`
	}) (any, error) {
		return sgDone(signalDiscoverContacts(p.Phones))
	}),
	"download": method(func(_ int, p downloadParams) (any, error) {
		signalDownloadAttachment(p.ChatID, p.MessageID, p.Media.Handle)
		return obj{"path": ""}, nil
	}),
	"vote_poll": method(func(_ int, p voteParams) (any, error) {
		return okIf(signalVotePoll(p.ChatID, p.MessageID, p.SenderID, p.Choices, p.Stamp))
	}),
	"close_poll": method(func(_ int, p chatMsgParam) (any, error) { return okIf(signalEndPoll(p.ChatID, p.MessageID)) }),
	"react": method(func(_ int, p reactParams) (any, error) {
		signalReact(p.ChatID, p.MessageID, p.SenderID, p.Emoji)
		return done, nil
	}),
	"delete_for_everyone": method(func(_ int, p refsParam) (any, error) {
		for _, m := range p.Messages {
			signalDelete(p.ChatID, m.MessageID)
		}
		return done, nil
	}),
	"delete_for_me": method(func(_ int, p refsParam) (any, error) {
		return okIf(signalDeleteForMe(p.ChatID, p.Messages))
	}),
	"delete_chat": method(func(_ int, p refsParam) (any, error) {
		return okIf(signalDeleteChat(p.ChatID, p.Messages))
	}),
	"leave_chat": method(func(_ int, p chatParam) (any, error) { return okIf(signalLeaveGroup(p.ChatID)) }),
	"edit": method(func(_ int, p editParams) (any, error) {
		return okIf(signalEdit(p.ChatID, p.MessageID, p.Text, p.Styles, p.Handles, p.LinkPreview))
	}),
	"mark_read": method(func(_ int, p refsParam) (any, error) {
		for _, m := range p.Messages {
			signalMarkRead(p.ChatID, m.MessageID)
		}
		return done, nil
	}),
	"send_presence": method(func(_ int, p presenceParams) (any, error) {
		signalSetTyping(p.ChatID, p.State == "typing")
		return done, nil
	}),
	"profile": method(func(_ int, _ none) (any, error) {
		return obj{"user_id": signalSelfID(), "name": signalMyName(), "about": signalMyAbout(), "phone": signalMyPhone()}, nil
	}),
	"update_profile": method(func(_ int, p textParam) (any, error) {
		return okIf(signalSetProfile(p.Name, p.About, p.Discoverable))
	}),
	"set_avatar": method(func(_ int, p textParam) (any, error) {
		return okIf(signalSetAvatar(p.Path, p.Discoverable))
	}),
	"set_discoverable": method(func(_ int, p textParam) (any, error) { return okIf(signalSetDiscoverable(p.Enabled)) }),
	"chat_for_phone": method(func(_ int, p textParam) (any, error) {
		return chatResult(signalLookupNumber(p.Phone), sgLookupFailed)
	}),
	"group_info": method(func(_ int, p chatParam) (any, error) {
		return orFailed(signalGroupDetails(p.ChatID))
	}),
	"create_group": method(func(_ int, p membersParam) (any, error) {
		return strResult("chat_id", signalCreateGroup(p.Name, p.UserIDs))
	}),
	"change_members": method(func(_ int, p membersParam) (any, error) {
		if signalChangeGroupMembers(p.ChatID, p.UserIDs, p.Change) == "error" {
			return nil, errFailed
		}
		return obj{"failed": []string{}}, nil
	}),
	"set_group_name":        method(func(_ int, p textParam) (any, error) { return okIf(signalSetGroupName(p.ChatID, p.Name)) }),
	"set_group_description": method(func(_ int, p textParam) (any, error) { return okIf(signalSetGroupDescription(p.ChatID, p.Description)) }),
	"set_group_flag": method(func(_ int, p flagParam) (any, error) {
		return okIf(signalSetGroupFlag(p.ChatID, p.Flag, p.Enabled))
	}),
	"invite_link": method(func(_ int, p textParam) (any, error) {
		return strResult("link", signalGroupInviteLink(p.ChatID, p.Reset))
	}),
	"media_info": method(func(_ int, p mediaParam) (any, error) { return mediaInfo(p.Handle), nil }),
	"cancel_download": method(func(_ int, p chatMsgParam) (any, error) {
		cancelDownload(p.ChatID, p.MessageID)
		return done, nil
	}),
	"disable_invite_link": method(func(_ int, p chatParam) (any, error) { return okIf(signalDisableInviteLink(p.ChatID)) }),
}
