package wmbridge

import (
	"context"
	"fmt"
	"os"
	"sort"
	"strings"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

func (c *conn) hsyncDir() string { return c.path + "/hsync" }

func (c *conn) storeHistoryNotification(id string, notif *waE2E.HistorySyncNotification) {
	suffix := "-" + safeName(id, false)
	if entries, err := os.ReadDir(c.hsyncDir()); err == nil {
		for _, e := range entries {
			if strings.HasSuffix(e.Name(), suffix) {
				return
			}
		}
	}
	raw, err := proto.Marshal(notif)
	if err == nil {
		err = os.MkdirAll(c.hsyncDir(), 0700)
	}
	if err == nil {
		path := fmt.Sprintf("%s/%020d%s", c.hsyncDir(), time.Now().UnixNano(), suffix)
		if err = os.WriteFile(path+".part", raw, 0600); err == nil {
			err = os.Rename(path+".part", path)
		}
	}
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("history notification store error %v", err))
	}
	c.drainHistory()
}

func (c *conn) drainHistory() {
	select {
	case c.hsyncKick <- struct{}{}:
	default:
	}
}

func (c *conn) historyWorker() {
	for range c.hsyncKick {
		c.drainHistoryOnce()
	}
}

func (c *conn) drainHistoryOnce() {
	entries, err := os.ReadDir(c.hsyncDir())
	if err != nil {
		return
	}
	var names []string
	for _, e := range entries {
		if !e.IsDir() && !strings.HasSuffix(e.Name(), ".part") {
			names = append(names, e.Name())
		}
	}
	sort.Strings(names)
	for _, name := range names {
		client := c.getClient()
		if client == nil || !client.IsConnected() {
			return
		}
		c.processStoredHistory(client, name)
	}
}

func (c *conn) processStoredHistory(client *whatsmeow.Client, name string) {
	path := c.hsyncDir() + "/" + name
	_, id, _ := strings.Cut(name, "-")
	notif := &waE2E.HistorySyncNotification{}
	raw, err := os.ReadFile(path)
	if err == nil {
		err = proto.Unmarshal(raw, notif)
	}
	if err != nil {
		os.Remove(path)
		return
	}
	ctx := context.Background()
	data, err := client.DownloadHistorySync(ctx, notif, true)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("history download error %v", err))
		return
	}
	handleHistorySync(c, &events.HistorySync{Data: data}, c.isBulkRequest(notif.GetPeerDataRequestSessionID()))
	if err := client.SendProtocolMessageReceipt(ctx, types.MessageID(id), types.ReceiptTypeHistorySync); err != nil {
		c.log(LogWarning, fmt.Sprintf("history receipt error %v", err))
	}
	os.Remove(path)
}
