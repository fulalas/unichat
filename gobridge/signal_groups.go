package wmbridge

import (
	"fmt"
	"strings"

	"github.com/google/uuid"
	"go.mau.fi/mautrix-signal/pkg/signalmeow"
	"go.mau.fi/mautrix-signal/pkg/signalmeow/types"
)

func sgACIs(ids []string) []uuid.UUID {
	out := []uuid.UUID{}
	for _, id := range ids {
		bare, isPNI := sgTrimPNI(sgBareID(id))
		if isPNI {
			continue
		}
		if u, err := uuid.Parse(bare); err == nil {
			out = append(out, u)
		}
	}
	return out
}

func sgGroupID(chatId string) (types.GroupIdentifier, bool) {
	return sgAsGroup(sgBareID(chatId))
}

func signalGroupDetails(chatId string) *groupJSON {
	c, client, device := sgActive()
	if client == nil || device == nil {
		return nil
	}
	gid, ok := sgGroupID(chatId)
	if !ok {
		return nil
	}
	ctx, cancel := groupCtx()
	defer cancel()
	group, _, err := client.RetrieveGroupByID(ctx, gid, 0)
	if err != nil || group == nil {
		if err != nil {
			c.log(LogWarning, "group details failed: "+err.Error())
		}
		return nil
	}
	out := groupJSON{
		Name:        group.Title,
		Description: group.Description,
		Announce:    group.AnnouncementsOnly,
	}
	if group.AccessControl != nil {
		out.Locked = group.AccessControl.Attributes == signalmeow.AccessControl_ADMINISTRATOR
	}
	for _, m := range group.Members {
		id := sgIDPrefix + m.ACI.String()
		admin := m.Role == signalmeow.GroupMember_ADMINISTRATOR
		if admin && m.ACI == device.ACI {
			out.SelfAdmin = true
		}
		out.Members = append(out.Members, groupMemberJSON{ID: id, ChatID: id, Admin: admin})
	}
	return &out
}

func signalCreateGroup(name string, members []string) string {
	c, client, device := sgActive()
	if client == nil || device == nil {
		return ""
	}
	group := &signalmeow.Group{
		Title: name,
		Members: []*signalmeow.GroupMember{
			{ACI: device.ACI, Role: signalmeow.GroupMember_ADMINISTRATOR},
		},
		AccessControl: &signalmeow.GroupAccessControl{
			Members:           signalmeow.AccessControl_MEMBER,
			Attributes:        signalmeow.AccessControl_MEMBER,
			AddFromInviteLink: signalmeow.AccessControl_UNSATISFIABLE,
		},
	}
	for _, aci := range sgACIs(members) {
		if aci == device.ACI {
			continue
		}
		group.Members = append(group.Members,
			&signalmeow.GroupMember{ACI: aci, Role: signalmeow.GroupMember_DEFAULT})
	}
	ctx, cancel := groupCtx()
	defer cancel()
	created, err := client.CreateGroup(ctx, group)
	if err != nil || created == nil {
		if err != nil {
			c.log(LogWarning, "create group failed: "+err.Error())
		}
		return ""
	}
	id := sgIDPrefix + string(created.GroupIdentifier)
	c.mu.Lock()
	c.known[id] = true
	c.mu.Unlock()
	return id
}

func sgUpdateGroup(chatId string, change *signalmeow.GroupChange) (ok bool) {
	c, client, _ := sgActive()
	if client == nil {
		return false
	}
	defer func() {
		if r := recover(); r != nil {
			c.log(LogWarning, fmt.Sprintf("group update failed: %v", r))
			ok = false
		}
	}()
	gid, ok := sgGroupID(chatId)
	if !ok {
		return false
	}
	ctx, cancel := groupCtx()
	defer cancel()
	if _, err := client.UpdateGroup(ctx, change, gid); err != nil {
		c.log(LogWarning, "group update failed: "+err.Error())
		return false
	}
	return true
}

func signalChangeGroupMembers(chatId string, members []string, action string) string {
	change := &signalmeow.GroupChange{}
	acis := sgACIs(members)
	if len(acis) == 0 {
		return "error"
	}
	for i := range acis {
		aci := acis[i]
		switch action {
		case "add":
			change.AddMembers = append(change.AddMembers, &signalmeow.AddMember{
				GroupMember: signalmeow.GroupMember{ACI: aci, Role: signalmeow.GroupMember_DEFAULT},
			})
		case "remove":
			change.DeleteMembers = append(change.DeleteMembers, &aci)
		case "promote":
			change.ModifyMemberRoles = append(change.ModifyMemberRoles,
				&signalmeow.RoleMember{ACI: aci, Role: signalmeow.GroupMember_ADMINISTRATOR})
		case "demote":
			change.ModifyMemberRoles = append(change.ModifyMemberRoles,
				&signalmeow.RoleMember{ACI: aci, Role: signalmeow.GroupMember_DEFAULT})
		default:
			return "error"
		}
	}
	if !sgUpdateGroup(chatId, change) {
		return "error"
	}
	return ""
}

func signalSetGroupName(chatId string, name string) bool {
	return sgUpdateGroup(chatId, &signalmeow.GroupChange{ModifyTitle: &name})
}

func signalSetGroupDescription(chatId string, description string) bool {
	return sgUpdateGroup(chatId, &signalmeow.GroupChange{ModifyDescription: &description})
}

func signalSetGroupFlag(chatId string, flag string, on bool) bool {
	switch flag {
	case "announce":
		return sgUpdateGroup(chatId, &signalmeow.GroupChange{ModifyAnnouncementsOnly: &on})
	case "locked":
		access := signalmeow.AccessControl_MEMBER
		if on {
			access = signalmeow.AccessControl_ADMINISTRATOR
		}
		return sgUpdateGroup(chatId, &signalmeow.GroupChange{ModifyAttributesAccess: &access})
	}
	return false
}

func signalGroupInviteLink(chatId string, reset bool) string {
	c, client, _ := sgActive()
	if client == nil {
		return ""
	}
	gid, ok := sgGroupID(chatId)
	if !ok {
		return ""
	}
	ctx, cancel := groupCtx()
	defer cancel()
	group, _, err := client.RetrieveGroupByID(ctx, gid, 0)
	if err != nil || group == nil {
		return ""
	}
	access := signalmeow.AccessControl_UNSATISFIABLE
	if group.AccessControl != nil {
		access = group.AccessControl.AddFromInviteLink
	}
	open := access != signalmeow.AccessControl_UNSATISFIABLE && group.InviteLinkPassword != nil
	if !reset && !open {
		return ""
	}
	if reset {
		if access == signalmeow.AccessControl_UNSATISFIABLE {
			access = signalmeow.AccessControl_ADMINISTRATOR
		}
		password := signalmeow.GenerateInviteLinkPassword()
		if !sgUpdateGroup(chatId, &signalmeow.GroupChange{
			ModifyAddFromInviteLinkAccess: &access,
			ModifyInviteLinkPassword:      &password,
		}) {
			return ""
		}
		group, _, err = client.RetrieveGroupByID(ctx, gid, 0)
		if err != nil || group == nil {
			return ""
		}
	}
	link, err := group.GetInviteLink()
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("invite link failed: %v", err))
		return ""
	}
	return strings.TrimSpace(link)
}

func signalDisableInviteLink(chatId string) bool {
	access := signalmeow.AccessControl_UNSATISFIABLE
	return sgUpdateGroup(chatId, &signalmeow.GroupChange{ModifyAddFromInviteLinkAccess: &access})
}
