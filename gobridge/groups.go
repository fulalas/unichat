package wmbridge

import (
	"context"
	"errors"
	"fmt"
	"os"
	"strings"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/types"
)

const groupOpTimeout = 30 * time.Second

type groupMemberJSON struct {
	ID     string `json:"id"`
	ChatID string `json:"chat"`
	Admin  bool   `json:"admin"`
	Owner  bool   `json:"owner"`
}

type groupJSON struct {
	Name        string            `json:"name"`
	Description string            `json:"description"`
	Announce    bool              `json:"announce"`
	Locked      bool              `json:"locked"`
	SelfAdmin   bool              `json:"selfAdmin"`
	Members     []groupMemberJSON `json:"members"`
}

func groupCtx() (context.Context, context.CancelFunc) {
	return context.WithTimeout(context.Background(), groupOpTimeout)
}

func waChat(connId int, chatId string, server string) (*conn, types.JID, bool) {
	c := getConn(connId)
	if c == nil {
		return nil, types.JID{}, false
	}
	jid, err := types.ParseJID(chatId)
	if err != nil || jid.Server != server {
		return c, types.JID{}, false
	}
	return c, jid, true
}

func waGroup(connId int, chatId string) (*conn, types.JID, bool) {
	return waChat(connId, chatId, types.GroupServer)
}

func (c *conn) isSelf(id string) bool {
	client := c.getClient()
	own := client.Store.ID
	return own != nil && (id == strFromJid(own.ToNonAD()) || id == strFromJid(client.Store.LID.ToNonAD()))
}

func participantChat(p types.GroupParticipant) types.JID {
	if !p.PhoneNumber.IsEmpty() {
		return p.PhoneNumber
	}
	return p.JID
}

func waUserJids(ids []string) []types.JID {
	out := []types.JID{}
	for _, id := range ids {
		jid, err := types.ParseJID(strings.Replace(id, "@c.us", "@s.whatsapp.net", 1))
		if err == nil {
			out = append(out, jid.ToNonAD())
		}
	}
	return out
}

func waGroupDo(connId int, chatId string, what string,
	op func(ctx context.Context, client *whatsmeow.Client, jid types.JID) error) bool {
	c, jid, ok := waGroup(connId, chatId)
	if !ok {
		return false
	}
	ctx, cancel := groupCtx()
	defer cancel()
	if err := op(ctx, c.getClient(), jid); err != nil {
		c.log(LogWarning, fmt.Sprintf("group %s error %v", what, err))
		return false
	}
	return true
}

func getGroupDetails(connId int, chatId string) *groupJSON {
	c, jid, ok := waGroup(connId, chatId)
	if !ok {
		return nil
	}
	ctx, cancel := groupCtx()
	defer cancel()
	client := c.getClient()
	info, err := client.GetGroupInfo(ctx, jid)
	if err != nil || info == nil {
		if err != nil {
			c.log(LogWarning, fmt.Sprintf("group details error %v", err))
		}
		return nil
	}
	out := groupJSON{
		Name:        info.Name,
		Description: info.Topic,
		Announce:    info.IsAnnounce,
		Locked:      info.IsLocked,
	}
	for _, p := range info.Participants {
		if p.Error != 0 || p.JID.IsEmpty() {
			continue
		}
		member := groupMemberJSON{
			ID:     strFromJid(p.JID),
			ChatID: strFromJid(participantChat(p)),
			Admin:  p.IsAdmin || p.IsSuperAdmin,
			Owner:  p.IsSuperAdmin,
		}
		if member.Admin && (c.isSelf(member.ID) || c.isSelf(member.ChatID)) {
			out.SelfAdmin = true
		}
		out.Members = append(out.Members, member)
	}
	return &out
}

func createGroup(connId int, name string, members []string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	ctx, cancel := groupCtx()
	defer cancel()
	info, err := c.getClient().CreateGroup(ctx, whatsmeow.ReqCreateGroup{
		Name:         name,
		Participants: waUserJids(members),
	})
	if err != nil || info == nil {
		c.log(LogWarning, fmt.Sprintf("create group error %v", err))
		return ""
	}
	return strFromJid(info.JID)
}

func changeGroupMembers(connId int, chatId string, members []string, action string) []string {
	c, jid, ok := waGroup(connId, chatId)
	if !ok {
		return nil
	}
	var change whatsmeow.ParticipantChange
	switch action {
	case "add":
		change = whatsmeow.ParticipantChangeAdd
	case "remove":
		change = whatsmeow.ParticipantChangeRemove
	case "promote":
		change = whatsmeow.ParticipantChangePromote
	case "demote":
		change = whatsmeow.ParticipantChangeDemote
	default:
		return nil
	}
	ctx, cancel := groupCtx()
	defer cancel()
	result, err := c.getClient().UpdateGroupParticipants(ctx, jid, waUserJids(members), change)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("group members %s error %v", action, err))
		return nil
	}
	failed := []string{}
	for _, p := range result {
		if p.Error != 0 {
			failed = append(failed, strFromJid(participantChat(p)))
		}
	}
	return failed
}

func setGroupName(connId int, chatId string, name string) bool {
	return waGroupDo(connId, chatId, "name", func(ctx context.Context, client *whatsmeow.Client, jid types.JID) error {
		return client.SetGroupName(ctx, jid, name)
	})
}

func setGroupDescription(connId int, chatId string, description string) bool {
	return waGroupDo(connId, chatId, "description", func(ctx context.Context, client *whatsmeow.Client, jid types.JID) error {
		return client.SetGroupDescription(ctx, jid, description)
	})
}

func setGroupPhoto(connId int, chatId string, jpegPath string) bool {
	data, err := os.ReadFile(jpegPath)
	if err != nil {
		return false
	}
	c, jid, ok := waGroup(connId, chatId)
	if !ok {
		return false
	}
	ctx, cancel := groupCtx()
	defer cancel()
	if _, err := c.getClient().SetGroupPhoto(ctx, jid, data); err != nil {
		c.log(LogWarning, fmt.Sprintf("group photo error %v", err))
		return false
	}
	removeAvatarFiles(c, chatId)
	c.listener.OnAvatarChanged(chatId)
	return true
}

func setGroupFlag(connId int, chatId string, flag string, on bool) bool {
	return waGroupDo(connId, chatId, flag, func(ctx context.Context, client *whatsmeow.Client, jid types.JID) error {
		switch flag {
		case "announce":
			return client.SetGroupAnnounce(ctx, jid, on)
		case "locked":
			return client.SetGroupLocked(ctx, jid, on)
		}
		return fmt.Errorf("unknown flag")
	})
}

func groupInviteLink(connId int, chatId string, reset bool) string {
	c, jid, ok := waGroup(connId, chatId)
	if !ok {
		return ""
	}
	ctx, cancel := groupCtx()
	defer cancel()
	link, err := c.getClient().GetGroupInviteLink(ctx, jid, reset)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("invite link error %v", err))
		return ""
	}
	return link
}

func linkCode(link string) string {
	link = strings.TrimRight(strings.TrimSpace(link), "/")
	if i := strings.IndexAny(link, "?#"); i >= 0 {
		link = link[:i]
	}
	if i := strings.LastIndex(link, "/"); i >= 0 {
		link = link[i+1:]
	}
	return link
}

type groupLink struct {
	Title   string `json:"title"`
	Members int    `json:"members"`
}

func groupLinkPreview(connId int, link string) *groupLink {
	c := getConn(connId)
	if c == nil {
		return nil
	}
	ctx, cancel := groupCtx()
	defer cancel()
	info, err := c.getClient().GetGroupInfoFromLink(ctx, linkCode(link))
	if err != nil || info == nil {
		return nil
	}
	return &groupLink{info.Name, len(info.Participants)}
}

func joinGroupLink(connId int, link string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	ctx, cancel := groupCtx()
	defer cancel()
	jid, err := c.getClient().JoinGroupWithLink(ctx, linkCode(link))
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("join group error %v", err))
		return ""
	}
	id := strFromJid(jid)
	info, err := c.getClient().GetGroupInfo(ctx, jid)
	if errors.Is(err, whatsmeow.ErrNotInGroup) || (err == nil && info != nil && !c.isMember(info)) {
		return joinRequested
	}
	if err != nil || info == nil {
		return id
	}
	c.listener.OnContact(id, info.Name, "", false, true, false)
	c.listener.OnChat(id, info.Name, 0, false, time.Now().Unix())
	return id
}

const joinRequested = "requested"

func (c *conn) isMember(info *types.GroupInfo) bool {
	for _, p := range info.Participants {
		if c.isSelf(strFromJid(p.JID)) || c.isSelf(strFromJid(p.PhoneNumber)) {
			return true
		}
	}
	return false
}
