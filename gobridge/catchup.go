package wmbridge

import (
	"context"
	"fmt"
	"strings"

	"github.com/google/uuid"
	"go.mau.fi/whatsmeow/appstate"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waSyncAction"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"google.golang.org/protobuf/proto"
)

func (c *conn) emitAnchor(jid types.JID, rng *waSyncAction.SyncActionMessageRange, live bool) {
	var best *waSyncAction.SyncActionMessage
	for _, m := range rng.GetMessages() {
		if m.GetKey().GetID() != "" && (best == nil || m.GetTimestamp() > best.GetTimestamp()) {
			best = m
		}
	}
	if best == nil {
		return
	}
	key := best.GetKey()
	sender := key.GetParticipant()
	if sender == "" && !key.GetFromMe() && jid.Server != types.GroupServer {
		sender = jid.String()
	}
	c.listener.OnChatAnchor(getChatId(c.getClient(), &jid, nil), key.GetID(), sender, key.GetFromMe(),
		best.GetTimestamp(), live)
}

func (c *conn) sendPeerRequest(req *waE2E.PeerDataOperationRequestMessage, label string) bool {
	client := c.getClient()
	if !client.IsConnected() {
		return false
	}
	resp, err := client.SendPeerMessage(context.Background(), &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{
		Type:                            waE2E.ProtocolMessage_PEER_DATA_OPERATION_REQUEST_MESSAGE.Enum(),
		PeerDataOperationRequestMessage: req,
	}})
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("%s request error %v", label, err))
		return false
	}
	mx.Lock()
	if c.bulkRequests == nil {
		c.bulkRequests = map[string]bool{}
	}
	c.bulkRequests[resp.ID] = true
	mx.Unlock()
	return true
}

func (c *conn) isBulkRequest(id string) bool {
	mx.Lock()
	defer mx.Unlock()
	return id != "" && c.bulkRequests[id]
}

func requestRecentConversations(connId int) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	return c.sendPeerRequest(&waE2E.PeerDataOperationRequestMessage{
		PeerDataOperationRequestType: waE2E.PeerDataOperationRequestType_RECENT_CONVERSATIONS_ON_DEMAND_REQUEST.Enum(),
		RecentConversationsOnDemandRequest: &waE2E.PeerDataOperationRequestMessage_RecentConversationsOnDemandRequest{
			ConversationCount:       proto.Uint32(200),
			MessagesPerConversation: proto.Uint32(200),
		},
	}, "recent conversations")
}

func requestFullHistory(connId int, fromMs int64, days int) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	dev := c.getClient().Store
	if dev.BusinessName == "" && !strings.HasPrefix(dev.Platform, "smb") {
		return false
	}
	return c.sendPeerRequest(&waE2E.PeerDataOperationRequestMessage{
		PeerDataOperationRequestType: waE2E.PeerDataOperationRequestType_FULL_HISTORY_SYNC_ON_DEMAND.Enum(),
		FullHistorySyncOnDemandRequest: &waE2E.PeerDataOperationRequestMessage_FullHistorySyncOnDemandRequest{
			RequestMetadata:   &waE2E.FullHistorySyncOnDemandRequestMetadata{RequestID: proto.String(uuid.NewString())},
			HistorySyncConfig: store.DeviceProps.GetHistorySyncConfig(),
			FullHistorySyncOnDemandConfig: &waE2E.FullHistorySyncOnDemandConfig{
				HistoryFromTimestamp: proto.Uint64(uint64(fromMs)),
				HistoryDurationDays:  proto.Uint32(uint32(days)),
			},
		},
	}, "full history")
}

func fullAppStateSync(connId int) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	client := c.getClient()
	client.EmitAppStateEventsOnFullSync = true
	defer func() { client.EmitAppStateEventsOnFullSync = false }()
	ok := false
	for _, name := range []appstate.WAPatchName{appstate.WAPatchRegularLow, appstate.WAPatchRegular, appstate.WAPatchRegularHigh} {
		if err := client.FetchAppState(context.TODO(), name, true, false); err != nil {
			c.log(LogWarning, fmt.Sprintf("app state %s full sync error %v", name, err))
		} else {
			ok = true
		}
	}
	return ok
}

func requestUnavailableMessage(connId int, chatId string, senderId string, msgId string) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		return false
	}
	senderJid, _ := types.ParseJID(senderId)
	return c.sendPeerRequest(c.getClient().BuildUnavailableMessageRequest(chatJid, senderJid, msgId).
		GetProtocolMessage().GetPeerDataOperationRequestMessage(), "unavailable message")
}
