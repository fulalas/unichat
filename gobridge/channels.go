package wmbridge

import (
	"context"
	"fmt"
	"sort"
	"strings"
	"sync"
	"time"

	"google.golang.org/protobuf/proto"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

func reactionCountsText(counts map[string]int) string {
	keys := make([]string, 0, len(counts))
	for emoji, n := range counts {
		if emoji != "" && n > 0 {
			keys = append(keys, emoji)
		}
	}
	sort.Slice(keys, func(i, j int) bool { return counts[keys[i]] > counts[keys[j]] })
	parts := make([]string, 0, len(keys))
	for _, emoji := range keys {
		parts = append(parts, fmt.Sprintf("%s=%d", emoji, counts[emoji]))
	}
	return strings.Join(parts, ",")
}

func emitNewsletterMessage(c *conn, jid types.JID, m *types.NewsletterMessage, isHistory bool) {
	if m == nil || (m.MessageID == "" && m.MessageServerID == 0) {
		return
	}
	chatId := strFromJid(jid)
	if m.Message != nil && m.MessageID != "" {
		info := types.MessageInfo{
			MessageSource: types.MessageSource{Chat: jid, Sender: jid},
			ID:            m.MessageID,
			ServerID:      m.MessageServerID,
			Timestamp:     m.Timestamp,
		}
		handleMessageFull(c, info, m.Message, true, false, isHistory, false, false)
	}
	if m.Message == nil && m.MessageID != "" && m.MessageServerID != 0 {
		c.listener.OnServerId(chatId, m.MessageID, int64(m.MessageServerID))
	}
	if m.ReactionCounts != nil {
		c.listener.OnReactionCounts(chatId, m.MessageID, int64(m.MessageServerID),
			reactionCountsText(m.ReactionCounts))
	}
}

func handleNewsletterLiveUpdate(c *conn, evt *events.NewsletterLiveUpdate) {
	for _, m := range evt.Messages {
		emitNewsletterMessage(c, evt.JID, m, false)
	}
}

func FetchNewsletterPage(connId int, chatId string, before int64, count int) int {
	c, jid, ok := waChat(connId, chatId, types.NewsletterServer)
	if !ok {
		return -1
	}
	ctx, cancel := groupCtx()
	defer cancel()
	msgs, err := c.getClient().GetNewsletterMessages(ctx, jid, &whatsmeow.GetNewsletterMessagesParams{
		Count:  count,
		Before: types.MessageServerID(before),
	})
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("newsletter page error %v", err))
		return -1
	}
	for _, m := range msgs {
		emitNewsletterMessage(c, jid, m, true)
	}
	return len(msgs)
}

func NewsletterOpen(connId int, chatId string) int64 {
	c, jid, ok := waChat(connId, chatId, types.NewsletterServer)
	if !ok {
		return 0
	}
	ctx, cancel := context.WithTimeout(context.Background(), newsletterFetchTimeout)
	defer cancel()
	dur, err := c.getClient().NewsletterSubscribeLiveUpdates(ctx, jid)
	if err != nil {
		c.log(LogDebug, fmt.Sprintf("newsletter live updates error %v", err))
		return 0
	}
	return int64(dur.Seconds())
}

func NewsletterReact(connId int, chatId string, serverId int64, emoji string) bool {
	c, jid, ok := waChat(connId, chatId, types.NewsletterServer)
	if !ok || serverId == 0 {
		return false
	}
	ctx, cancel := context.WithTimeout(context.Background(), newsletterFetchTimeout)
	defer cancel()
	if err := c.getClient().NewsletterSendReaction(ctx, jid, types.MessageServerID(serverId), emoji, ""); err != nil {
		c.log(LogWarning, fmt.Sprintf("newsletter reaction error %v", err))
		return false
	}
	return true
}

func ChannelLinkPreview(connId int, link string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	ctx, cancel := context.WithTimeout(context.Background(), newsletterFetchTimeout)
	defer cancel()
	meta, err := c.getClient().GetNewsletterInfoWithInvite(ctx, linkCode(link))
	if err != nil || meta == nil {
		return ""
	}
	return fmt.Sprintf("%s\n%d", meta.ThreadMeta.Name.Text, meta.ThreadMeta.SubscriberCount)
}

func FollowChannelLink(connId int, link string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	ctx, cancel := context.WithTimeout(context.Background(), newsletterFetchTimeout)
	defer cancel()
	client := c.getClient()
	meta, err := client.GetNewsletterInfoWithInvite(ctx, linkCode(link))
	if err != nil || meta == nil {
		return ""
	}
	if err := client.FollowNewsletter(ctx, meta.ID); err != nil {
		c.log(LogWarning, fmt.Sprintf("follow channel error %v", err))
		return ""
	}
	id := strFromJid(meta.ID)
	name := meta.ThreadMeta.Name.Text
	c.listener.OnContact(id, name, "", false, false, false)
	c.listener.OnChat(id, name, 0, false, time.Now().Unix())
	return id
}

var defaultSyncLimits struct {
	sync.Once
	days, sizeMb *uint32
}

func SetFullHistoryOnLink(on bool) {
	cfg := store.DeviceProps.HistorySyncConfig
	defaultSyncLimits.Do(func() {
		defaultSyncLimits.days, defaultSyncLimits.sizeMb = cfg.FullSyncDaysLimit, cfg.FullSyncSizeMbLimit
	})
	store.DeviceProps.RequireFullSync = proto.Bool(on)
	if on {
		cfg.FullSyncDaysLimit = proto.Uint32(3650)
		cfg.FullSyncSizeMbLimit = proto.Uint32(10240)
	} else {
		cfg.FullSyncDaysLimit, cfg.FullSyncSizeMbLimit = defaultSyncLimits.days, defaultSyncLimits.sizeMb
	}
}
