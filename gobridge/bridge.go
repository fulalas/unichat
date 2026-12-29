
package wmbridge

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"regexp"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protoreflect"

	_ "github.com/mattn/go-sqlite3"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/appstate"
	"go.mau.fi/whatsmeow/proto/waAICommon"
	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waCompanionReg"
	"go.mau.fi/whatsmeow/proto/waE2E"
	waHistorySync "go.mau.fi/whatsmeow/proto/waHistorySync"
	"go.mau.fi/whatsmeow/proto/waMmsRetry"
	"go.mau.fi/whatsmeow/proto/waSyncAction"
	"go.mau.fi/whatsmeow/proto/waWeb"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"go.mau.fi/whatsmeow/types/richresponse"
	waLog "go.mau.fi/whatsmeow/util/log"
)

type eventListener interface {
	OnStateChanged(state string)
	OnQrCode(code string)
	OnPairCode(code string)
	OnPairError(code string)
	OnContact(id string, name string, phone string, isSelf bool, isGroup bool, isSaved bool)
	OnChat(chatId string, name string, unreadCount int, isArchived bool, lastMessageTime int64)
	OnContactsSynced()
	OnMessage(chatId string, msgId string, senderId string, text string, fromMe bool, timeSent int64, isRead bool, msgType string, fileId string, fileSize int64, latitude float64, longitude float64, isHistory bool, isEdited bool, quotedId string, quotedText string, quotedType string, senderName string, isForwarded bool)
	OnMessageDeleted(chatId string, msgId string)
	OnMessageDeletedForMe(chatId string, msgId string)
	OnReaction(chatId string, msgId string, senderId string, emoji string, reactedAt int64)
	OnPoll(chatId string, msgId string, options []string, multi bool)
	OnPollVote(chatId string, pollId string, voterId string, choices []string, votedAt int64)
	OnPollClosed(chatId string, msgId string)
	OnServerId(chatId string, msgId string, serverId int64)
	OnReactionCounts(chatId string, msgId string, serverId int64, counts []reactionCount)
	OnFileDownloaded(chatId string, msgId string, filePath string, status int)
	OnDownloadProgress(chatId string, msgId string, done int64, total int64)
	OnThumbnail(chatId string, msgId string, data []byte)
	OnMessageRead(chatId string, msgId string)
	OnMessagePlayed(chatId string, msgId string)
	OnChatReadSelf(chatId string, msgId string)
	OnMessageRef(chatId string, msgIds []string, senderId string, reason string)
	OnMessageSendFailed(chatId string, msgId string)
	OnMute(chatId string, muted bool)
	OnArchive(chatId string, archived bool)
	OnChatAnchor(chatId string, msgId string, senderId string, fromMe bool, timestamp int64, live bool)
	OnPin(chatId string, pinned bool)
	OnStorageFlags(entries []storageFlag) []string
	OnChatDeleted(chatId string, deleteMedia bool)
	OnAvatarChanged(chatId string)
	OnChatState(chatId string, userId string, state string)
	OnPresence(userId string, isOnline bool, lastSeen int64)
	OnSyncProgress(progress int)
	OnChatHistoryDelivered(chatId string, count int, forExport bool, oldestId string, oldestTime int64, oldestFromMe bool)
	OnExportMessage(chatId string, msgId string, senderId string, text string, fromMe bool, timeSent int64, msgType string, fileId string, senderName string, isEdited bool)
	OnExportRevoke(chatId string, msgId string)
	OnCall(callId string, chatId string, state string, reason string)
	OnLog(level int, message string)
}

const (
	LogDebug   = 0
	LogInfo    = 1
	LogWarning = 2
	LogError   = 3
)

type conn struct {
	id int
	clientPtr atomic.Pointer[whatsmeow.Client]
	calls     atomic.Pointer[callSet]
	container *sqlstore.Container
	path      string
	listener  eventListener
	state     string
	timeReads map[string]time.Time
	statePending    []string
	stateDelivering bool
	loginActive     bool
	loginGen int
	loginCancel context.CancelFunc
	qrReady  bool
	pendingPairPhone string
	pairSentRound    int
	loginRound       int
	historyChat      string
	historyForExport bool
	historyActive    bool
	mediaRetries map[string]*pendingMediaRetry
	contactsSyncing bool
	newslettersFetched bool
	newsletterRoles    map[string]types.NewsletterRole
	bulkRequests map[string]bool
	hsyncKick    chan struct{}
}

const mediaRetryTimeout = 60 * time.Second

type pendingMediaRetry struct {
	chatId        string
	downloadable  whatsmeow.DownloadableMessage
	setDirectPath func(string)
	ext           string
	total         int64
	timer         *time.Timer
}

func (c *conn) setPendingMediaRetry(msgId string, r *pendingMediaRetry) bool {
	mx.Lock()
	defer mx.Unlock()
	if _, exists := c.mediaRetries[msgId]; exists {
		return false
	}
	c.mediaRetries[msgId] = r
	return true
}

func (c *conn) hasPendingMediaRetry(msgId string) bool {
	mx.Lock()
	defer mx.Unlock()
	_, ok := c.mediaRetries[msgId]
	return ok
}

func (c *conn) takeAllPendingMediaRetries() []*pendingMediaRetry {
	mx.Lock()
	defer mx.Unlock()
	out := make([]*pendingMediaRetry, 0, len(c.mediaRetries))
	for id, r := range c.mediaRetries {
		out = append(out, r)
		delete(c.mediaRetries, id)
	}
	return out
}

func (c *conn) takePendingMediaRetry(msgId string) (*pendingMediaRetry, bool) {
	mx.Lock()
	defer mx.Unlock()
	r, ok := c.mediaRetries[msgId]
	if ok {
		delete(c.mediaRetries, msgId)
	}
	return r, ok
}

func (c *conn) setPendingHistory(chatId string, forExport bool) {
	mx.Lock()
	c.historyChat = chatId
	c.historyForExport = forExport
	c.historyActive = true
	mx.Unlock()
}

func (c *conn) clearPendingActive() {
	mx.Lock()
	c.historyActive = false
	mx.Unlock()
}

func (c *conn) exportRouted(chatId string) bool {
	mx.Lock()
	defer mx.Unlock()
	return c.historyForExport && c.historyChat == chatId
}

func (c *conn) takePendingHistory() (chatId string, forExport bool, ok bool) {
	mx.Lock()
	defer mx.Unlock()
	if !c.historyActive {
		return "", false, false
	}
	c.historyActive = false
	return c.historyChat, c.historyForExport, true
}

var (
	mx         sync.Mutex
	nextConnId int           = 0
	conns      map[int]*conn = make(map[int]*conn)
)

func getConn(connId int) *conn {
	mx.Lock()
	defer mx.Unlock()
	return conns[connId]
}

func (c *conn) getClient() *whatsmeow.Client { return c.clientPtr.Load() }

func (c *conn) setClient(client *whatsmeow.Client) { c.clientPtr.Store(client) }

func (c *conn) log(level int, msg string) {
	defer func() { recover() }()
	c.listener.OnLog(level, msg)
}

func (c *conn) setState(state string) {
	mx.Lock()
	if c.state == state {
		mx.Unlock()
		return
	}
	c.state = state
	c.statePending = append(c.statePending, state)
	if c.stateDelivering {
		mx.Unlock()
		return
	}
	c.stateDelivering = true
	for len(c.statePending) > 0 {
		next := c.statePending[0]
		c.statePending = c.statePending[1:]
		mx.Unlock()
		c.listener.OnStateChanged(next)
		mx.Lock()
	}
	c.stateDelivering = false
	mx.Unlock()
}

func (c *conn) getTimeRead(chatId string) time.Time {
	mx.Lock()
	defer mx.Unlock()
	return c.timeReads[chatId]
}

func (c *conn) setTimeRead(chatId string, t time.Time) {
	mx.Lock()
	defer mx.Unlock()
	if t.After(c.timeReads[chatId]) {
		c.timeReads[chatId] = t
	}
}

type bridgeLogger struct {
	c   *conn
	mod string
}

func (l *bridgeLogger) Debugf(msg string, args ...interface{}) {}
func (l *bridgeLogger) Infof(msg string, args ...interface{}) {
	l.c.log(LogInfo, l.mod+": "+fmt.Sprintf(msg, args...))
}
func (l *bridgeLogger) Warnf(msg string, args ...interface{}) {
	l.c.log(LogWarning, l.mod+": "+fmt.Sprintf(msg, args...))
}
func (l *bridgeLogger) Errorf(msg string, args ...interface{}) {
	l.c.log(LogError, l.mod+": "+fmt.Sprintf(msg, args...))
}
func (l *bridgeLogger) Sub(mod string) waLog.Logger {
	return &bridgeLogger{c: l.c, mod: l.mod + "/" + mod}
}

func Init(dataDir string, sink EventSink) int {
	c := &conn{
		path:         dataDir,
		listener:     jsonEvents{sink},
		hsyncKick:    make(chan struct{}, 1),
		state:        "disconnected",
		timeReads:    make(map[string]time.Time),
		mediaRetries: make(map[string]*pendingMediaRetry),
		newsletterRoles: make(map[string]types.NewsletterRole),
	}

	if err := os.MkdirAll(dataDir+"/avatars", os.ModePerm); err != nil {
		c.log(LogError, fmt.Sprintf("mkdir error %v", err))
		return -1
	}

	ctx := context.TODO()
	dbLog := &bridgeLogger{c: c, mod: "db"}
	sessionPath := dataDir + "/session.db"
	sqlAddress := fmt.Sprintf("file:%s?_foreign_keys=on&_txlock=immediate", sessionPath)
	container, err := sqlstore.New(ctx, "sqlite3", sqlAddress, dbLog)
	if err != nil {
		c.log(LogError, fmt.Sprintf("sqlite error %v", err))
		return -1
	}

	deviceStore, err := container.GetFirstDevice(ctx)
	if err != nil {
		c.log(LogError, fmt.Sprintf("dev store error %v", err))
		return -1
	}

	store.DeviceProps.RequireFullSync = proto.Bool(false)
	store.DeviceProps.HistorySyncConfig.SupportCallLogHistory = proto.Bool(false)
	store.DeviceProps.HistorySyncConfig.SupportRecentSyncChunkMessageCountTuning = proto.Bool(true)
	store.DeviceProps.HistorySyncConfig.OnDemandReady = proto.Bool(true)
	store.DeviceProps.PlatformType = waCompanionReg.DeviceProps_FIREFOX.Enum()
	store.DeviceProps.Os = proto.String("Linux")

	c.container = container

	mx.Lock()
	connId := nextConnId
	nextConnId++
	c.id = connId
	conns[connId] = c
	mx.Unlock()

	client := newDeviceClient(connId, c, deviceStore)
	if client == nil {
		c.log(LogError, "client error")
		mx.Lock()
		delete(conns, connId)
		mx.Unlock()
		return -1
	}
	c.setClient(client)
	go c.historyWorker()
	go sweepPartialMedia(c)
	return connId
}

func newDeviceClient(connId int, c *conn, deviceStore *store.Device) *whatsmeow.Client {
	clientLog := &bridgeLogger{c: c, mod: "client"}
	client := whatsmeow.NewClient(deviceStore, clientLog)
	if client != nil {
		client.AutomaticMessageRerequestFromPhone = true
		client.SynchronousAck = true
		client.EnableDecryptedEventBuffer = true
		client.ManualHistorySyncDownload = true
		client.DisableManualHistorySyncReceipt = true
		client.AddEventHandler(func(evt interface{}) { handleEvent(connId, c, evt) })
		installCalls(c, client)
	}
	return client
}

func hasSession(connId int) bool {
	c := getConn(connId)
	return c != nil && c.getClient().Store.ID != nil
}

func connect(connId int) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	c.setState("connecting")
	if err := c.getClient().Connect(); err != nil {
		c.log(LogError, fmt.Sprintf("connect failed %v", err))
		c.setState("disconnected")
		return false
	}
	return true
}

func disconnect(connId int) {
	c := getConn(connId)
	if c == nil {
		return
	}
	c.getClient().Disconnect()
	c.setState("disconnected")
}

func startLogin(connId int) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}

	mx.Lock()
	if c.loginActive {
		mx.Unlock()
		return true
	}
	c.loginActive = true
	c.loginGen++
	gen := c.loginGen
	mx.Unlock()

	go loginLoop(c, gen)
	return true
}

func stopLogin(connId int) {
	c := getConn(connId)
	if c == nil {
		return
	}
	mx.Lock()
	active := c.loginActive
	c.loginActive = false
	cancel := c.loginCancel
	c.loginCancel = nil
	mx.Unlock()
	if cancel != nil {
		cancel()
	}
	if active && c.getClient().Store.ID == nil {
		c.getClient().Disconnect()
	}
}

func (c *conn) beginLoginRound(gen int, round int) bool {
	mx.Lock()
	defer mx.Unlock()
	if !c.loginActive || c.loginGen != gen {
		return false
	}
	c.loginRound = round
	return true
}

func (c *conn) setLoginQrReady(gen int, ready bool) {
	mx.Lock()
	if c.loginGen == gen {
		c.qrReady = ready
	}
	mx.Unlock()
}

func (c *conn) isQrReady() bool {
	mx.Lock()
	defer mx.Unlock()
	return c.qrReady
}

func loginLoop(c *conn, gen int) {
	defer func() {
		mx.Lock()
		if c.loginGen == gen {
			c.loginActive = false
			c.qrReady = false
		}
		mx.Unlock()
	}()

	for round := 1; round <= 20; round++ {
		if !c.beginLoginRound(gen, round) {
			return
		}
		c.setState("connecting")

		ctx, cancel := context.WithCancel(context.Background())
		mx.Lock()
		if c.loginGen != gen {
			mx.Unlock()
			cancel()
			return
		}
		c.loginCancel = cancel
		mx.Unlock()
		ch, err := c.getClient().GetQRChannel(ctx)
		if err != nil {
			cancel()
			if errors.Is(err, whatsmeow.ErrQRStoreContainsID) {
				_ = c.getClient().Connect()
				return
			}
			c.log(LogError, fmt.Sprintf("qr channel error %v", err))
			c.setState("disconnected")
			return
		}

		if err := c.getClient().Connect(); err != nil {
			cancel()
			c.log(LogError, fmt.Sprintf("connect failed %v", err))
			c.setState("disconnected")
			return
		}

		timedOut := false
		for evt := range ch {
			switch evt.Event {
			case whatsmeow.QRChannelEventCode:
				c.setLoginQrReady(gen, true)
				c.listener.OnQrCode(evt.Code)
				if phone, round := c.pairRequestDue(); phone != "" {
					go sendPairCode(c, phone, round)
				}
			case whatsmeow.QRChannelSuccess.Event:
				c.log(LogInfo, "qr channel success")
				c.clearPendingPair()
				cancel()
				return
			case whatsmeow.QRChannelClientOutdated.Event:
				c.setState("outdated")
				cancel()
				return
			case whatsmeow.QRChannelTimeout.Event:
				c.log(LogWarning, "qr timeout, restarting login flow")
				timedOut = true
			case whatsmeow.QRChannelEventError:
				c.log(LogError, fmt.Sprintf("qr channel error %v", evt.Error))
				c.setState("disconnected")
				cancel()
				return
			default:
				c.log(LogWarning, "qr channel event (ignored) "+evt.Event)
			}
		}

		cancel()
		c.setLoginQrReady(gen, false)
		if !timedOut {
			return
		}
		c.getClient().Disconnect()
		time.Sleep(1 * time.Second)
	}
	c.setState("disconnected")
}

func (c *conn) pairRequestDue() (string, int) {
	mx.Lock()
	defer mx.Unlock()
	if c.pendingPairPhone == "" || c.pairSentRound == c.loginRound {
		return "", 0
	}
	c.pairSentRound = c.loginRound
	return c.pendingPairPhone, c.loginRound
}

func (c *conn) clearPendingPair() {
	mx.Lock()
	c.pendingPairPhone = ""
	mx.Unlock()
}

func sendPairCode(c *conn, phoneNumber string, round int) bool {
	pairCode, err := c.getClient().PairPhone(context.TODO(), phoneNumber, true,
		whatsmeow.PairClientFirefox, "Firefox (Linux)")
	if err != nil {
		c.log(LogError, fmt.Sprintf("pair phone error %v", err))
		mx.Lock()
		if c.pairSentRound == round {
			c.pairSentRound = 0
		}
		mx.Unlock()
		c.listener.OnPairError(pairErrorCode(err))
		return false
	}
	c.listener.OnPairCode(pairCode)
	return true
}

func requestPairCode(connId int, phoneNumber string) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}

	if len(phoneNumber) <= 6 {
		c.listener.OnPairError(pairErrorCode(whatsmeow.ErrPhoneNumberTooShort))
		return false
	}
	if strings.HasPrefix(phoneNumber, "0") {
		c.listener.OnPairError(pairErrorCode(whatsmeow.ErrPhoneNumberIsNotInternational))
		return false
	}

	mx.Lock()
	c.pendingPairPhone = phoneNumber
	c.pairSentRound = 0
	mx.Unlock()

	if !c.getClient().IsConnected() || !c.isQrReady() {
		startLogin(c.id)
		for i := 0; i < 150; i++ {
			if c.isQrReady() && c.getClient().IsConnected() {
				break
			}
			time.Sleep(100 * time.Millisecond)
		}
	}
	if !c.getClient().IsConnected() {
		c.listener.OnPairError("notconnected")
		return false
	}

	phone, round := c.pairRequestDue()
	if phone == "" {
		return true
	}
	return sendPairCode(c, phone, round)
}

func pairErrorCode(err error) string {
	switch {
	case errors.Is(err, whatsmeow.ErrPhoneNumberTooShort):
		return "short"
	case errors.Is(err, whatsmeow.ErrPhoneNumberIsNotInternational):
		return "international"
	case errors.Is(err, whatsmeow.ErrNotConnected):
		return "notconnected"
	default:
		return "other:" + err.Error()
	}
}

func logout(connId int) {
	c := getConn(connId)
	if c == nil {
		return
	}
	ctx := context.TODO()
	if err := c.getClient().Logout(ctx); err != nil {
		c.log(LogWarning, fmt.Sprintf("logout error %v", err))
		c.getClient().Disconnect()
		if err := c.getClient().Store.Delete(ctx); err != nil {
			c.log(LogError, fmt.Sprintf("store delete after failed logout %v", err))
		}
	}
	ok := c.resetDevice()
	c.setState("logged_out")
	if !ok {
		c.setState(stateStoreBroken)
	}
}

const stateStoreBroken = "store_broken"

func (c *conn) resetDevice() bool {
	ctx := context.TODO()
	c.getClient().Disconnect()
	for _, pending := range c.takeAllPendingMediaRetries() {
		if pending.timer != nil {
			pending.timer.Stop()
		}
	}
	mx.Lock()
	c.timeReads = map[string]time.Time{}
	c.historyChat = ""
	c.historyActive = false
	c.historyForExport = false
	c.bulkRequests = nil
	mx.Unlock()
	os.RemoveAll(c.hsyncDir())
	deviceStore, err := c.container.GetFirstDevice(ctx)
	if err != nil {
		c.log(LogError, fmt.Sprintf("dev store error after logout %v", err))
		return false
	}
	client := newDeviceClient(c.id, c, deviceStore)
	if client == nil {
		c.log(LogError, "could not rebuild the device client after logout")
		return false
	}
	c.setClient(client)
	return true
}

func requestContactsAsync(c *conn) {
	mx.Lock()
	if c.contactsSyncing {
		mx.Unlock()
		return
	}
	c.contactsSyncing = true
	mx.Unlock()
	go func() {
		defer func() {
			mx.Lock()
			c.contactsSyncing = false
			mx.Unlock()
		}()
		requestContacts(c)
	}()
}

func getSelfId(connId int) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	client := c.getClient()
	if client.Store.ID == nil {
		return ""
	}
	return strFromJid(*client.Store.ID)
}

const sendAckTimeout = 8 * time.Second

func sendWithEcho(c *conn, chatJid types.JID, msgID string, message *waE2E.Message, what string) string {
	if msgID == "" {
		msgID = c.getClient().GenerateMessageID()
	}
	resp, err := c.getClient().SendMessage(context.Background(), chatJid, message,
		whatsmeow.SendRequestExtra{ID: msgID, Timeout: sendAckTimeout})
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("%s error %v", what, err))
		failEcho(c, chatJid, msgID)
		return ""
	}
	echoSentMessage(c, chatJid, resp, message)
	return resp.ID
}

func newMessageId(connId int) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	return c.getClient().GenerateMessageID()
}

type previewData struct {
	Url         string `json:"url"`
	Title       string `json:"title"`
	Description string `json:"description"`
	Thumbnail   []byte `json:"thumbnail"`
	Image       []byte `json:"image"`
	Width       int    `json:"width"`
	Height      int    `json:"height"`
}

func (p *previewData) empty() bool { return p == nil || p.Url == "" }

func (p *previewData) hasImage() bool {
	return len(p.Image) > 0 && p.Width > 0 && p.Height > 0
}

const linkThumbUploadTimeout = 10 * time.Second

var linkThumbUploads sync.Map


func buildTextMessage(c *conn, text string, ctxInfo *waE2E.ContextInfo, preview *previewData) *waE2E.Message {
	if ctxInfo == nil && preview.empty() {
		return &waE2E.Message{Conversation: proto.String(text)}
	}
	extended := &waE2E.ExtendedTextMessage{
		Text:        proto.String(text),
		ContextInfo: ctxInfo,
	}
	applyLinkPreview(c, extended, preview)
	return &waE2E.Message{ExtendedTextMessage: extended}
}

func applyLinkPreview(c *conn, message *waE2E.ExtendedTextMessage, p *previewData) {
	if p.empty() {
		return
	}
	message.MatchedText = proto.String(p.Url)
	message.PreviewType = waE2E.ExtendedTextMessage_NONE.Enum()
	if p.Title != "" {
		message.Title = proto.String(p.Title)
	}
	if p.Description != "" {
		message.Description = proto.String(p.Description)
	}
	if len(p.Thumbnail) > 0 {
		message.JPEGThumbnail = p.Thumbnail
	}
	if !p.hasImage() {
		return
	}
	key := sha256.Sum256(p.Image)
	uploaded, ok := linkThumbUploads.Load(key)
	if !ok {
		ctx, cancel := context.WithTimeout(context.Background(), linkThumbUploadTimeout)
		defer cancel()
		resp, err := c.getClient().Upload(ctx, p.Image, whatsmeow.MediaLinkThumbnail)
		if err != nil {
			c.log(LogWarning, fmt.Sprintf("link thumbnail upload error %v", err))
			return
		}
		uploaded = resp
		linkThumbUploads.Store(key, resp)
	}
	resp := uploaded.(whatsmeow.UploadResponse)
	message.ThumbnailDirectPath = proto.String(resp.DirectPath)
	message.ThumbnailSHA256 = resp.FileSHA256
	message.ThumbnailEncSHA256 = resp.FileEncSHA256
	message.MediaKey = resp.MediaKey
	message.MediaKeyTimestamp = proto.Int64(time.Now().Unix())
	message.ThumbnailWidth = proto.Uint32(uint32(p.Width))
	message.ThumbnailHeight = proto.Uint32(uint32(p.Height))
}

func sendLocation(connId int, chatId string, msgId string, latitude float64, longitude float64) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("jid error %v", err))
		return ""
	}
	message := waE2E.Message{LocationMessage: &waE2E.LocationMessage{
		DegreesLatitude:  proto.Float64(latitude),
		DegreesLongitude: proto.Float64(longitude),
	}}
	return sendWithEcho(c, chatJid, msgId, &message, "send location")
}

func sendContactMessage(connId int, chatId string, msgId string, displayName string, vcard string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("jid error %v", err))
		return ""
	}
	message := waE2E.Message{ContactMessage: &waE2E.ContactMessage{
		DisplayName: proto.String(displayName),
		Vcard:       proto.String(vcard),
	}}
	return sendWithEcho(c, chatJid, msgId, &message, "send contact")
}

func sendTextReply(connId int, chatId string, msgId string, text string, quotedId string, quotedText string, quotedSender string, mentions []string, preview *previewData) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		return ""
	}
	ctxInfo := buildQuoteContext(quotedId, quotedText, quotedSender)
	if len(mentions) > 0 {
		if ctxInfo == nil {
			ctxInfo = &waE2E.ContextInfo{}
		}
		ctxInfo.MentionedJID = mentions
	}
	what := "send"
	if quotedId != "" {
		what = "send reply"
	}
	return sendWithEcho(c, chatJid, msgId, buildTextMessage(c, text, ctxInfo, preview), what)
}

func sendReaction(connId int, chatId string, msgId string, msgSenderId string, msgFromMe bool, emoji string) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	client := c.getClient()
	if client.Store.ID == nil {
		return false
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		return false
	}
	self := *client.Store.ID
	senderJid := self
	if !msgFromMe {
		senderJid, err = types.ParseJID(msgSenderId)
		if err != nil {
			return false
		}
	}
	message := client.BuildReaction(chatJid, senderJid, msgId, emoji)
	if _, err = client.SendMessage(context.Background(), chatJid, message); err != nil {
		c.log(LogWarning, fmt.Sprintf("send reaction error %v", err))
		return false
	}
	c.listener.OnReaction(chatId, msgId, strFromJid(self), emoji, time.Now().Unix())
	return true
}

func editWindowSeconds() int64 {
	return int64(whatsmeow.EditWindow / time.Second)
}

type waMediaProto interface {
	proto.Message
	whatsmeow.DownloadableMessage
	GetFileLength() uint64
	GetMimetype() string
}

func parseWaFileId(fileId string) (string, waMediaProto) {
	kind, encoded, found := strings.Cut(fileId, ":")
	if !found {
		return "", nil
	}
	raw, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil {
		return "", nil
	}
	var m waMediaProto
	switch kind {
	case "img":
		m = &waE2E.ImageMessage{}
	case "vid", "ptv":
		m = &waE2E.VideoMessage{}
	case "aud":
		m = &waE2E.AudioMessage{}
	case "doc":
		m = &waE2E.DocumentMessage{}
	case "stk":
		m = &waE2E.StickerMessage{}
	default:
		return "", nil
	}
	if proto.Unmarshal(raw, m) != nil {
		return "", nil
	}
	return kind, m
}

func mediaEditMessage(fileId string, caption string) *waE2E.Message {
	_, m := parseWaFileId(fileId)
	switch t := m.(type) {
	case *waE2E.ImageMessage:
		if !t.GetViewOnce() {
			t.Caption = proto.String(caption)
			return &waE2E.Message{ImageMessage: t}
		}
	case *waE2E.VideoMessage:
		if !t.GetViewOnce() {
			t.Caption = proto.String(caption)
			return &waE2E.Message{VideoMessage: t}
		}
	}
	return nil
}

func applyEditContext(c *conn, message *waE2E.Message, newText string, ctx *waE2E.ContextInfo, preview *previewData) *waE2E.Message {
	switch {
	case message.GetImageMessage() != nil:
		if ctx != nil {
			message.ImageMessage.ContextInfo = ctx
		}
	case message.GetVideoMessage() != nil:
		if ctx != nil {
			message.VideoMessage.ContextInfo = ctx
		}
	default:
		return buildTextMessage(c, newText, ctx, preview)
	}
	return message
}

func editMessage(connId int, chatId string, msgId string, newText string, origTimeSent int64, fileId string, quotedId string, quotedText string, quotedSender string, mentions []string, preview *previewData) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	if origTimeSent > 0 && time.Now().Unix()-origTimeSent > editWindowSeconds() {
		c.log(LogWarning, "edit rejected: outside the protocol edit window")
		return false
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		return false
	}
	message := &waE2E.Message{Conversation: proto.String(newText)}
	if fileId != "" {
		media := mediaEditMessage(fileId, newText)
		if media == nil {
			c.log(LogWarning, "edit rejected: media message could not be rebuilt")
			return false
		}
		message = media
	}
	ctx := buildQuoteContext(quotedId, quotedText, quotedSender)
	if len(mentions) > 0 {
		if ctx == nil {
			ctx = &waE2E.ContextInfo{}
		}
		ctx.MentionedJID = mentions
	}
	message = applyEditContext(c, message, newText, ctx, preview)
	_, err = c.getClient().SendMessage(context.Background(), chatJid, c.getClient().BuildEdit(chatJid, msgId, message))
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("edit message error %v", err))
		return false
	}
	senderId := ""
	if c.getClient().Store.ID != nil {
		senderId = strFromJid(*c.getClient().Store.ID)
	}
	c.listener.OnMessage(chatId, msgId, senderId, newText, true, time.Now().Unix(), false, "", "", 0, 0, 0, false, true, "", "", "", "", false)
	return true
}

func deleteMessageForEveryone(connId int, chatId string, msgId string) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		return false
	}
	var senderJid types.JID
	if c.getClient().Store.ID != nil {
		senderJid = *c.getClient().Store.ID
	}
	_, err = c.getClient().SendMessage(context.Background(), chatJid, c.getClient().BuildRevoke(chatJid, senderJid, msgId))
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("revoke message error %v", err))
		return false
	}
	c.listener.OnMessageDeleted(chatId, msgId)
	return true
}

func echoSentMessage(c *conn, chatJid types.JID, resp whatsmeow.SendResponse, message *waE2E.Message) {
	var messageInfo types.MessageInfo
	messageInfo.Chat = chatJid
	messageInfo.IsFromMe = true
	if c.getClient().Store.ID != nil {
		messageInfo.Sender = *c.getClient().Store.ID
	}
	messageInfo.ID = resp.ID
	messageInfo.ServerID = resp.ServerID
	messageInfo.Timestamp = resp.Timestamp
	handleMessageFull(c, messageInfo, message, false, false, false, false, true)
}

func failEcho(c *conn, chatJid types.JID, msgID string) {
	c.listener.OnMessageSendFailed(getChatId(c.getClient(), &chatJid, nil), msgID)
}

func buildQuoteContext(quotedId string, quotedText string, quotedSender string) *waE2E.ContextInfo {
	if quotedId == "" {
		return nil
	}
	quotedSender = strings.Replace(quotedSender, "@c.us", "@s.whatsapp.net", 1)
	return &waE2E.ContextInfo{
		StanzaID:      proto.String(quotedId),
		Participant:   proto.String(quotedSender),
		QuotedMessage: &waE2E.Message{Conversation: proto.String(quotedText)},
	}
}

func sendMedia(c *conn, chatId string, msgID string, filePath string, msgType string,
	mediaType whatsmeow.MediaType,
	build func(uploaded whatsmeow.UploadResponse) (*waE2E.Message, string)) string {
	client := c.getClient()
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("jid error %v", err))
		return ""
	}
	if msgID == "" {
		msgID = client.GenerateMessageID()
	}

	uploaded, err := uploadFile(c, client, msgID, filePath, mediaType)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("upload error %v", err))
		failEcho(c, chatJid, msgID)
		return ""
	}
	message, ext := build(uploaded)
	return sendBuiltMedia(c, chatJid, msgID, msgType, message, ext, filePath)
}

func sendBuiltMedia(c *conn, chatJid types.JID, msgID string, msgType string,
	message *waE2E.Message, ext string, filePath string) string {
	resp, err := c.getClient().SendMessage(context.Background(), chatJid, message,
		whatsmeow.SendRequestExtra{ID: msgID})
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("send %s error %v", msgType, err))
		failEcho(c, chatJid, msgID)
		return ""
	}
	echoSentMessage(c, chatJid, resp, message)
	finishMediaSend(c, chatJid, resp.ID, ext, filePath)
	return resp.ID
}


func forwardMediaMessage(fileId string, caption string) (*waE2E.Message, string) {
	kind, m := parseWaFileId(fileId)
	if m == nil || len(m.GetMediaKey()) != 32 {
		return nil, ""
	}
	var text *string
	if caption != "" {
		text = proto.String(caption)
	}
	switch t := m.(type) {
	case *waE2E.ImageMessage:
		t.Caption = text
		return &waE2E.Message{ImageMessage: t}, extFromMime(t.GetMimetype(), ".jpg")
	case *waE2E.VideoMessage:
		ext := extFromMime(t.GetMimetype(), ".mp4")
		if kind == "ptv" {
			return &waE2E.Message{PtvMessage: t}, ext
		}
		t.Caption = text
		return &waE2E.Message{VideoMessage: t}, ext
	case *waE2E.AudioMessage:
		return &waE2E.Message{AudioMessage: t}, extFromMime(t.GetMimetype(), ".ogg")
	case *waE2E.DocumentMessage:
		return &waE2E.Message{DocumentMessage: t}, extFromFileName(t.GetFileName(), ".bin")
	case *waE2E.StickerMessage:
		return &waE2E.Message{StickerMessage: t}, extFromMime(t.GetMimetype(), ".webp")
	}
	return nil, ""
}

func forwardMedia(connId int, chatId string, msgId string, fileId string, caption string, localPath string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	message, ext := forwardMediaMessage(fileId, caption)
	if message == nil {
		return ""
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("jid error %v", err))
		return ""
	}
	if msgId == "" {
		msgId = c.getClient().GenerateMessageID()
	}
	return sendBuiltMedia(c, chatJid, msgId, "forward", message, ext, localPath)
}

func uploadFile(c *conn, client *whatsmeow.Client, msgId string, filePath string,
	mediaType whatsmeow.MediaType) (whatsmeow.UploadResponse, error) {
	var resp whatsmeow.UploadResponse
	src, err := os.Open(filePath)
	if err != nil {
		return resp, err
	}
	defer src.Close()
	base, err := mediaPath(c, msgId, ".upload")
	if err != nil {
		return resp, err
	}
	tmpPath := fmt.Sprintf("%s.part%d", base, time.Now().UnixNano())
	tmp, err := os.Create(tmpPath)
	if err != nil {
		return resp, err
	}
	defer func() {
		tmp.Close()
		os.Remove(tmpPath)
	}()
	return client.UploadReader(context.Background(), src, tmp, mediaType)
}

func wrapViewOnce(msg *waE2E.Message, extension bool) *waE2E.Message {
	if extension {
		return &waE2E.Message{
			ViewOnceMessageV2Extension: &waE2E.FutureProofMessage{Message: msg},
		}
	}
	return &waE2E.Message{ViewOnceMessageV2: &waE2E.FutureProofMessage{Message: msg}}
}

func sendImageMessage(connId int, chatId string, msgId string, filePath string, caption string, quotedId string, quotedText string, quotedSender string, viewOnce bool) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	return sendMedia(c, chatId, msgId, filePath, "image", whatsmeow.MediaImage,
		func(uploaded whatsmeow.UploadResponse) (*waE2E.Message, string) {
			mimeType := "image/jpeg"
			lower := strings.ToLower(filePath)
			if strings.HasSuffix(lower, ".png") {
				mimeType = "image/png"
			} else if strings.HasSuffix(lower, ".webp") {
				mimeType = "image/webp"
			}
			imageMessage := waE2E.ImageMessage{
				URL:           proto.String(uploaded.URL),
				DirectPath:    proto.String(uploaded.DirectPath),
				MediaKey:      uploaded.MediaKey,
				Mimetype:      proto.String(mimeType),
				FileEncSHA256: uploaded.FileEncSHA256,
				FileSHA256:    uploaded.FileSHA256,
				FileLength:    proto.Uint64(uploaded.FileLength),
			}
			if len(caption) > 0 {
				imageMessage.Caption = proto.String(caption)
			}
			if viewOnce {
				imageMessage.ViewOnce = proto.Bool(true)
			}
			imageMessage.ContextInfo = buildQuoteContext(quotedId, quotedText, quotedSender)
			out := &waE2E.Message{ImageMessage: &imageMessage}
			if viewOnce {
				out = wrapViewOnce(out, false)
			}
			return out, extFromMime(mimeType, ".jpg")
		})
}

func sendVideoMessage(connId int, chatId string, msgId string, filePath string, caption string, quotedId string, quotedText string, quotedSender string, viewOnce bool, gif bool) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	return sendMedia(c, chatId, msgId, filePath, "video", whatsmeow.MediaVideo,
		func(uploaded whatsmeow.UploadResponse) (*waE2E.Message, string) {
			mimeType := "video/mp4"
			if strings.HasSuffix(strings.ToLower(filePath), ".3gp") {
				mimeType = "video/3gpp"
			}
			videoMessage := waE2E.VideoMessage{
				URL:           proto.String(uploaded.URL),
				DirectPath:    proto.String(uploaded.DirectPath),
				MediaKey:      uploaded.MediaKey,
				Mimetype:      proto.String(mimeType),
				FileEncSHA256: uploaded.FileEncSHA256,
				FileSHA256:    uploaded.FileSHA256,
				FileLength:    proto.Uint64(uploaded.FileLength),
			}
			if len(caption) > 0 {
				videoMessage.Caption = proto.String(caption)
			}
			if viewOnce {
				videoMessage.ViewOnce = proto.Bool(true)
			}
			if gif {
				videoMessage.GifPlayback = proto.Bool(true)
			}
			videoMessage.ContextInfo = buildQuoteContext(quotedId, quotedText, quotedSender)
			out := &waE2E.Message{VideoMessage: &videoMessage}
			if viewOnce {
				out = wrapViewOnce(out, false)
			}
			return out, extFromMime(mimeType, ".mp4")
		})
}

func finishMediaSend(c *conn, chatJid types.JID, msgId string, ext string, srcPath string) {
	chatId := getChatId(c.getClient(), &chatJid, nil)
	if localPath := copyToMedia(c, msgId, ext, srcPath); localPath != "" {
		c.listener.OnFileDownloaded(chatId, msgId, localPath, 2)
	} else {
		c.listener.OnFileDownloaded(chatId, msgId, "", 0)
	}
}

func sendAudioMessage(connId int, chatId string, msgId string, filePath string, durationSeconds int, quotedId string, quotedText string, quotedSender string, waveform []byte, viewOnce bool) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	return sendMedia(c, chatId, msgId, filePath, "audio", whatsmeow.MediaAudio,
		func(uploaded whatsmeow.UploadResponse) (*waE2E.Message, string) {
			audioMessage := waE2E.AudioMessage{
				URL:           proto.String(uploaded.URL),
				DirectPath:    proto.String(uploaded.DirectPath),
				MediaKey:      uploaded.MediaKey,
				Mimetype:      proto.String("audio/ogg; codecs=opus"),
				FileEncSHA256: uploaded.FileEncSHA256,
				FileSHA256:    uploaded.FileSHA256,
				FileLength:    proto.Uint64(uploaded.FileLength),
				Seconds:       proto.Uint32(uint32(durationSeconds)),
				PTT:           proto.Bool(true),
			}
			if len(waveform) > 0 {
				audioMessage.Waveform = waveform
			}
			if viewOnce {
				audioMessage.ViewOnce = proto.Bool(true)
			}
			audioMessage.ContextInfo = buildQuoteContext(quotedId, quotedText, quotedSender)
			out := &waE2E.Message{AudioMessage: &audioMessage}
			if viewOnce {
				out = wrapViewOnce(out, true)
			}
			return out, ".ogg"
		})
}

func sendDocumentMessage(connId int, chatId string, msgId string, filePath string, fileName string, mimeType string, caption string, quotedId string, quotedText string, quotedSender string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	if fileName == "" {
		fileName = "file"
	}
	if mimeType == "" {
		mimeType = "application/octet-stream"
	}
	return sendMedia(c, chatId, msgId, filePath, "document", whatsmeow.MediaDocument,
		func(uploaded whatsmeow.UploadResponse) (*waE2E.Message, string) {
			documentMessage := waE2E.DocumentMessage{
				URL:           proto.String(uploaded.URL),
				DirectPath:    proto.String(uploaded.DirectPath),
				MediaKey:      uploaded.MediaKey,
				Mimetype:      proto.String(mimeType),
				FileEncSHA256: uploaded.FileEncSHA256,
				FileSHA256:    uploaded.FileSHA256,
				FileLength:    proto.Uint64(uploaded.FileLength),
				FileName:      proto.String(fileName),
			}
			documentMessage.ContextInfo = buildQuoteContext(quotedId, quotedText, quotedSender)
			out := &waE2E.Message{DocumentMessage: &documentMessage}
			if caption != "" {
				documentMessage.Caption = proto.String(caption)
				out = &waE2E.Message{DocumentWithCaptionMessage: &waE2E.FutureProofMessage{Message: out}}
			}
			return out, extFromFileName(fileName, ".bin")
		})
}

func encodeFileId(kind string, m proto.Message) string {
	m = proto.Clone(m)
	switch t := m.(type) {
	case *waE2E.ImageMessage:
		t.JPEGThumbnail, t.ContextInfo = nil, nil
	case *waE2E.VideoMessage:
		t.JPEGThumbnail, t.ContextInfo = nil, nil
	case *waE2E.AudioMessage:
		t.ContextInfo = nil
	case *waE2E.DocumentMessage:
		t.JPEGThumbnail, t.ContextInfo = nil, nil
	case *waE2E.StickerMessage:
		t.PngThumbnail, t.ContextInfo = nil, nil
	}
	raw, err := proto.Marshal(m)
	if err != nil {
		return ""
	}
	return kind + ":" + base64.StdEncoding.EncodeToString(raw)
}

// The encoded file id carries the whole media proto, so a size missing from the
// database (rows stored before file_size existed) is recoverable offline.
func mediaInfo(handle string) obj {
	if strings.HasPrefix(handle, sgIDPrefix) {
		ptr, err := sgParseFileID(handle)
		if err != nil {
			return obj{"size": 0}
		}
		var waveform []int
		for _, b := range ptr.GetAudioWaveform() {
			waveform = append(waveform, int(b)*100/255)
		}
		return obj{"size": ptr.GetSize(), "waveform": waveform, "voice": sgVoice(ptr.GetFlags()),
			"file_name": ptr.GetFileName(), "duration_s": int(ptr.GetAudioDurationSeconds())}
	}
	kind, m := parseWaFileId(handle)
	if m == nil {
		return obj{"size": 0}
	}
	vid, isVid := m.(*waE2E.VideoMessage)
	img, isImg := m.(*waE2E.ImageMessage)
	var waveform []int
	voice, seconds := false, 0
	if aud, ok := m.(*waE2E.AudioMessage); ok {
		for _, b := range aud.GetWaveform() {
			waveform = append(waveform, int(b))
		}
		voice, seconds = audioType(aud) == "audio", int(aud.GetSeconds())
	}
	return obj{
		"waveform":    waveform,
		"voice":       voice,
		"duration_s":  seconds,
		"size":        m.GetFileLength(),
		"gif":         isVid && kind == "vid" && vid.GetGifPlayback(),
		"editable":    (isImg && !img.GetViewOnce()) || (isVid && !vid.GetViewOnce()),
		"forwardable": len(m.GetMediaKey()) == 32,
	}
}

func downloadFile(connId int, chatId string, msgId string, fileId string, fromMe bool, senderId string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	fail := func(why string, err error) string {
		c.log(LogWarning, fmt.Sprintf("%s error %v", why, err))
		c.listener.OnFileDownloaded(chatId, msgId, "", 3)
		return ""
	}

	if c.hasPendingMediaRetry(msgId) {
		return ""
	}

	_, media := parseWaFileId(fileId)
	if media == nil {
		return fail("file id parse", nil)
	}
	var downloadable whatsmeow.DownloadableMessage = media
	var setDirectPath func(string)
	ext := ""
	total := int64(media.GetFileLength())
	switch m := media.(type) {
	case *waE2E.ImageMessage:
		setDirectPath = func(p string) { m.DirectPath = proto.String(p) }
		ext = extFromMime(m.GetMimetype(), ".jpg")
	case *waE2E.StickerMessage:
		setDirectPath = func(p string) { m.DirectPath = proto.String(p) }
		ext = extFromMime(m.GetMimetype(), ".webp")
	case *waE2E.AudioMessage:
		setDirectPath = func(p string) { m.DirectPath = proto.String(p) }
		ext = extFromMime(m.GetMimetype(), ".ogg")
	case *waE2E.VideoMessage:
		setDirectPath = func(p string) { m.DirectPath = proto.String(p) }
		ext = extFromMime(m.GetMimetype(), ".mp4")
	case *waE2E.DocumentMessage:
		setDirectPath = func(p string) { m.DirectPath = proto.String(p) }
		ext = extFromFileName(m.GetFileName(), ".bin")
	}

	path, err := downloadToPath(c, chatId, msgId, downloadable, ext, total)
	if err == nil {
		c.listener.OnFileDownloaded(chatId, msgId, path, 2)
		return path
	}
	if errors.Is(err, context.Canceled) {
		c.listener.OnFileDownloaded(chatId, msgId, "", 0)
		return ""
	}
	if !isExpiredMediaErr(err) {
		return fail("download", err)
	}

	chatJid, jerr := types.ParseJID(chatId)
	if jerr != nil {
		return fail("download", err)
	}
	info := &types.MessageInfo{
		MessageSource: types.MessageSource{
			Chat:     chatJid,
			IsFromMe: fromMe,
			IsGroup:  chatJid.Server == types.GroupServer,
		},
		ID: msgId,
	}
	if info.IsGroup {
		if senderJid, serr := types.ParseJID(senderId); serr == nil {
			info.Sender = senderJid
		}
	}
	pending := &pendingMediaRetry{
		chatId:        chatId,
		downloadable:  downloadable,
		setDirectPath: setDirectPath,
		ext:           ext,
		total:         total,
	}
	pending.timer = time.AfterFunc(mediaRetryTimeout, func() {
		if _, ok := c.takePendingMediaRetry(msgId); ok {
			c.log(LogWarning, fmt.Sprintf("media retry timed out: chat=%s msg=%s", chatId, msgId))
			c.listener.OnFileDownloaded(chatId, msgId, "", 3)
		}
	})
	if !c.setPendingMediaRetry(msgId, pending) {
		pending.timer.Stop()
		return ""
	}
	if rerr := c.getClient().SendMediaRetryReceipt(context.Background(), info, downloadable.GetMediaKey()); rerr != nil {
		if p, ok := c.takePendingMediaRetry(msgId); ok && p.timer != nil {
			p.timer.Stop()
		}
		return fail("media retry request", rerr)
	}
	c.log(LogDebug, fmt.Sprintf("media retry requested: chat=%s msg=%s", chatId, msgId))
	return ""
}

func isExpiredMediaErr(err error) bool {
	return errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith403) ||
		errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith404) ||
		errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith410)
}

func downloadToPath(c *conn, chatId string, msgId string, downloadable whatsmeow.DownloadableMessage, ext string, total int64) (string, error) {
	path, err := mediaPath(c, msgId, ext)
	if err != nil {
		return "", err
	}
	tmp := fmt.Sprintf("%s.part%d", path, time.Now().UnixNano())
	f, err := os.Create(tmp)
	if err != nil {
		return "", err
	}
	pf := &progressFile{f: f, listener: c.listener, chatId: chatId, msgId: msgId, total: total}
	ctx, release := downloadContext(chatId, msgId)
	err = c.getClient().DownloadToFile(ctx, downloadable, pf)
	if err != nil && ctx.Err() != nil {
		err = ctx.Err()
	}
	release()
	if cerr := f.Close(); cerr != nil && err == nil {
		err = cerr
	}
	if err != nil {
		os.Remove(tmp)
		return "", err
	}
	if err := os.Rename(tmp, path); err != nil {
		os.Remove(tmp)
		return "", err
	}
	return path, nil
}

func sweepPartialMedia(c *conn) {
	sweepPartials(c.path+"/media", ".part")
	sweepPartials(c.path+"/avatars", ".tmp")
}

func sweepPartials(dir string, marker string) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	cutoff := time.Now().Add(-time.Hour)
	for _, e := range entries {
		if e.IsDir() {
			continue
		}
		name := e.Name()
		i := strings.LastIndex(name, marker)
		if i < 0 {
			continue
		}
		suffix := name[i+len(marker):]
		if suffix == "" || strings.TrimLeft(suffix, "0123456789") != "" {
			continue
		}
		if info, ierr := e.Info(); ierr != nil || info.ModTime().After(cutoff) {
			continue
		}
		_ = os.Remove(dir + "/" + name)
	}
}

func musicMeta(handle string) (name string, seconds int) {
	if strings.HasPrefix(handle, sgIDPrefix) {
		if ptr, err := sgParseFileID(handle); err == nil {
			return ptr.GetFileName(), int(ptr.GetAudioDurationSeconds())
		}
		return "", 0
	}
	if _, m := parseWaFileId(handle); m != nil {
		if aud, ok := m.(*waE2E.AudioMessage); ok {
			return "", int(aud.GetSeconds())
		}
	}
	return "", 0
}

func audioType(aud *waE2E.AudioMessage) string {
	if aud.GetPTT() || len(aud.GetWaveform()) > 0 {
		return "audio"
	}
	return "music"
}

func formatDuration(seconds int) string {
	return fmt.Sprintf("%d:%02d", seconds/60, seconds%60)
}

func extFromFileName(name string, fallback string) string {
	i := strings.LastIndex(name, ".")
	if i < 0 {
		return fallback
	}
	ext := name[i:]
	if len(ext) > 12 {
		return fallback
	}
	for _, r := range ext[1:] {
		if !((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9')) {
			return fallback
		}
	}
	if len(ext) == 1 {
		return fallback
	}
	return strings.ToLower(ext)
}

func extFromMime(mimeType string, fallback string) string {
	mimeType, _, _ = strings.Cut(mimeType, ";")
	switch strings.TrimSpace(mimeType) {
	case "image/png":
		return ".png"
	case "image/webp":
		return ".webp"
	case "image/gif":
		return ".gif"
	case "image/jpeg":
		return ".jpg"
	case "video/mp4":
		return ".mp4"
	case "video/3gpp":
		return ".3gp"
	case "audio/ogg", "audio/opus":
		return ".ogg"
	case "audio/mpeg", "audio/mp3":
		return ".mp3"
	case "audio/mp4", "audio/m4a", "audio/x-m4a":
		return ".m4a"
	case "audio/aac":
		return ".aac"
	case "audio/amr":
		return ".amr"
	case "audio/wav", "audio/x-wav":
		return ".wav"
	case "audio/flac":
		return ".flac"
	}
	return fallback
}

func mediaPath(c *conn, msgId string, ext string) (string, error) {
	dir := c.path + "/media"
	if err := os.MkdirAll(dir, os.ModePerm); err != nil {
		return "", err
	}
	cleanExt := ""
	if ext != "" {
		cleanExt = "." + safeName(strings.TrimPrefix(ext, "."), false)
	}
	return dir + "/" + safeName(msgId, false) + cleanExt, nil
}

func safeName(s string, allowDot bool) string {
	return strings.Map(func(r rune) rune {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9', r == '-':
			return r
		case allowDot && r == '.':
			return r
		}
		return '_'
	}, s)
}

func copyToMedia(c *conn, msgId string, ext string, srcPath string) string {
	if srcPath == "" {
		return ""
	}
	path, err := mediaPath(c, msgId, ext)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("mkdir media error %v", err))
		return ""
	}
	src, err := os.Open(srcPath)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("read media error %v", err))
		return ""
	}
	defer src.Close()
	dst, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0600)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("write media error %v", err))
		return ""
	}
	_, err = io.Copy(dst, src)
	if cerr := dst.Close(); cerr != nil && err == nil {
		err = cerr
	}
	if err != nil {
		os.Remove(path)
		c.log(LogWarning, fmt.Sprintf("write media error %v", err))
		return ""
	}
	return path
}

const progressStepBytes = 512 << 10

type progressFile struct {
	f        *os.File
	listener eventListener
	chatId   string
	msgId    string
	total    int64
	written  int64
	reported int64
}

func (p *progressFile) Write(b []byte) (int, error) {
	n, err := p.f.Write(b)
	p.written += int64(n)
	if p.total > 0 && p.written-p.reported >= progressStepBytes {
		p.reported = p.written
		done := p.written
		if done > p.total {
			done = p.total
		}
		p.listener.OnDownloadProgress(p.chatId, p.msgId, done, p.total)
	}
	return n, err
}

func (p *progressFile) Seek(offset int64, whence int) (int64, error) {
	if offset == 0 && whence == io.SeekStart {
		p.written = 0
		p.reported = 0
	}
	return p.f.Seek(offset, whence)
}

// Signal reports progress over the encrypted stream, which is padded past the
// plaintext size; rescale so the counts match the size the message advertises.
type progressScaler struct {
	listener eventListener
	chatId   string
	msgId    string
	size     int64
	reported int64
}

func (p *progressScaler) report(read int64, total int64) {
	if total <= 0 || read-p.reported < progressStepBytes {
		return
	}
	p.reported = read
	done := read * p.size / total
	if done > p.size {
		done = p.size
	}
	p.listener.OnDownloadProgress(p.chatId, p.msgId, done, p.size)
}

type downloadCancel struct{ cancel context.CancelFunc }

var downloadCancels = map[string]*downloadCancel{}

// Downloads are queued on a worker pool, so a cancel routinely arrives before
// the transfer has a context to cancel. Remember it until the transfer starts.
var downloadCancelled = map[string]time.Time{}

const maxCancelMemo = 1024

// A tombstone only covers the transfer the user was looking at. Without an
// expiry, a cancel that raced the end of a transfer would kill the next one.
const cancelMemoTTL = 30 * time.Second

func downloadContext(chatId string, msgId string) (context.Context, func()) {
	ctx, cancel := context.WithCancel(context.Background())
	key := chatId + "/" + msgId
	entry := &downloadCancel{cancel: cancel}
	mx.Lock()
	old := downloadCancels[key]
	downloadCancels[key] = entry
	at, tombstoned := downloadCancelled[key]
	delete(downloadCancelled, key)
	mx.Unlock()
	if old != nil {
		old.cancel()
	}
	if tombstoned && time.Since(at) < cancelMemoTTL {
		cancel()
	}
	return ctx, func() {
		mx.Lock()
		if downloadCancels[key] == entry {
			delete(downloadCancels, key)
		}
		mx.Unlock()
		cancel()
	}
}

func cancelDownload(chatId string, msgId string) {
	key := chatId + "/" + msgId
	mx.Lock()
	entry := downloadCancels[key]
	delete(downloadCancels, key)
	if entry == nil {
		// A cancel for a download that never starts is never consumed; the
		// memo is only a hint, so drop the whole set rather than grow forever.
		if len(downloadCancelled) >= maxCancelMemo {
			downloadCancelled = map[string]time.Time{}
		}
		downloadCancelled[key] = time.Now()
	}
	mx.Unlock()
	if entry != nil {
		entry.cancel()
	}
}

func (p *progressFile) Read(b []byte) (int, error)               { return p.f.Read(b) }
func (p *progressFile) ReadAt(b []byte, off int64) (int, error)  { return p.f.ReadAt(b, off) }
func (p *progressFile) WriteAt(b []byte, off int64) (int, error) { return p.f.WriteAt(b, off) }
func (p *progressFile) Truncate(size int64) error                { return p.f.Truncate(size) }
func (p *progressFile) Stat() (os.FileInfo, error)               { return p.f.Stat() }

func requestMessagesResend(connId int, chatId string, refs []msgRef) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	client := c.getClient()
	if client.Store.ID == nil || !client.IsConnected() {
		return false
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		return false
	}
	var reqs []*waE2E.PeerDataOperationRequestMessage_PlaceholderMessageResendRequest
	for _, ref := range refs {
		msgId := ref.MessageID
		senderJid, err := types.ParseJID(ref.SenderID)
		if msgId == "" || err != nil || senderJid.IsEmpty() {
			continue
		}
		reqs = append(reqs, &waE2E.PeerDataOperationRequestMessage_PlaceholderMessageResendRequest{
			MessageKey: client.BuildMessageKey(chatJid, senderJid, msgId),
		})
	}
	if len(reqs) == 0 {
		return false
	}
	if !c.sendPeerRequest(&waE2E.PeerDataOperationRequestMessage{
		PeerDataOperationRequestType:    waE2E.PeerDataOperationRequestType_PLACEHOLDER_MESSAGE_RESEND.Enum(),
		PlaceholderMessageResendRequest: reqs,
	}, "resend") {
		return false
	}
	c.log(LogDebug, fmt.Sprintf("resend requested: chat=%s count=%d", chatId, len(reqs)))
	return true
}

func requestChatHistory(connId int, chatId string, oldestMsgId string, oldestTimeSent int64, oldestFromMe bool, count int, forExport bool) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	client := c.getClient()
	if client.Store.ID == nil {
		return false
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		return false
	}
	info := &types.MessageInfo{
		MessageSource: types.MessageSource{
			Chat:     chatJid,
			IsFromMe: oldestFromMe,
		},
		ID:        oldestMsgId,
		Timestamp: time.Unix(oldestTimeSent, 0),
	}
	msg := client.BuildHistorySyncRequest(info, count)
	if msg == nil {
		return false
	}
	c.setPendingHistory(chatId, forExport)
	_, err = client.SendMessage(context.Background(), client.Store.ID.ToNonAD(), msg,
		whatsmeow.SendRequestExtra{Peer: true})
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("history request error %v", err))
		c.clearPendingActive()
		return false
	}
	c.log(LogDebug, fmt.Sprintf("history request sent: chat=%s anchor=%s t=%d count=%d export=%v",
		chatId, oldestMsgId, oldestTimeSent, count, forExport))
	return true
}

func getPrivacySettings(connId int) map[string]string {
	c := getConn(connId)
	if c == nil {
		return nil
	}
	s, err := c.getClient().TryFetchPrivacySettings(context.TODO(), true)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("privacy fetch error %v", err))
		return nil
	}
	return map[string]string{"last": string(s.LastSeen), "online": string(s.Online), "profile": string(s.Profile),
		"status": string(s.Status), "readreceipts": string(s.ReadReceipts)}
}

func setPrivacySetting(connId int, name string, value string) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	_, err := c.getClient().SetPrivacySetting(context.TODO(),
		types.PrivacySettingType(name), types.PrivacySetting(value))
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("privacy set error %v", err))
		return false
	}
	return true
}

func getMyAbout(connId int) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	client := c.getClient()
	if client.Store.ID == nil {
		return ""
	}
	self := client.Store.ID.ToNonAD()
	infos, err := client.GetUserInfo(context.TODO(), []types.JID{self})
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("about fetch error %v", err))
		return ""
	}
	return infos[self].Status
}

func getUserAbout(connId int, userId string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	jid, err := types.ParseJID(userId)
	if err != nil {
		return ""
	}
	infos, err := c.getClient().GetUserInfo(context.TODO(), []types.JID{jid})
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("peer about fetch error %v", err))
		return ""
	}
	return infos[jid].Status
}

const resolveNumberFailed = "failed"

func resolveNumber(connId int, phone string) string {
	c := getConn(connId)
	if c == nil || phone == "" {
		return resolveNumberFailed
	}
	client := c.getClient()
	found, err := client.IsOnWhatsApp(context.TODO(), []string{phone})
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("number lookup error %v", err))
		return resolveNumberFailed
	}
	for _, r := range found {
		if !r.IsIn {
			continue
		}
		if !r.PhoneNumber.IsEmpty() {
			return strFromJid(r.PhoneNumber)
		}
		return getChatId(client, &r.JID, nil)
	}
	return ""
}

func getMyName(connId int) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	return c.getClient().Store.PushName
}

func setMyName(connId int, name string) bool {
	c := getConn(connId)
	if c == nil || name == "" {
		return false
	}
	client := c.getClient()
	if client.Store.ID == nil {
		return false
	}
	client.Store.PushName = name
	if err := client.Store.Save(context.TODO()); err != nil {
		c.log(LogWarning, fmt.Sprintf("save push name error %v", err))
		return false
	}
	if err := client.SendPresence(context.TODO(), types.PresenceAvailable); err != nil {
		c.log(LogWarning, fmt.Sprintf("announce push name error %v", err))
	}
	return true
}

func setAbout(connId int, text string) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	client := c.getClient()
	if err := client.SetStatusMessage(context.TODO(),
		types.SetStatusInput{Text: proto.String(text)}); err != nil {
		c.log(LogWarning, fmt.Sprintf("about set error %v", err))
		if _, probeErr := client.GetSubscribedNewsletters(context.TODO()); probeErr != nil {
			c.log(LogWarning, fmt.Sprintf("about set: mex probe query also failed %v", probeErr))
		} else {
			c.log(LogInfo, "about set: mex probe query succeeded")
		}
		return false
	}
	return true
}

func readOptional(path string) ([]byte, error) {
	if path == "" {
		return nil, nil
	}
	return os.ReadFile(path)
}

func setProfilePicture(connId int, jpegPath string) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	client := c.getClient()
	if client.Store.ID == nil {
		return false
	}
	data, err := readOptional(jpegPath)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("read avatar error %v", err))
		return false
	}
	self := client.Store.ID.ToNonAD()
	if _, err := client.SetGroupPhoto(context.TODO(), self, data); err != nil {
		c.log(LogWarning, fmt.Sprintf("set profile picture error %v", err))
		return false
	}
	selfId := strFromJid(self)
	removeAvatarFiles(c, selfId)
	return true
}

func markReceipt(c *conn, chatId string, senderId string, msgId string, ts time.Time, receiptType ...types.ReceiptType) {
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		return
	}
	senderJid, err := types.ParseJID(senderId)
	if err != nil {
		senderJid = chatJid
	}
	err = c.getClient().MarkRead(context.TODO(), []types.MessageID{msgId}, ts, chatJid, senderJid, receiptType...)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("mark receipt error %v", err))
	}
}

func markRead(connId int, chatId string, senderId string, msgId string, timeSent int64) {
	c := getConn(connId)
	if c == nil {
		return
	}
	sent := time.Unix(timeSent, 0)
	c.setTimeRead(chatId, sent)
	markReceipt(c, chatId, senderId, msgId, sent)
}

func markVoicePlayed(connId int, chatId string, senderId string, msgId string) {
	c := getConn(connId)
	if c == nil {
		return
	}
	markReceipt(c, chatId, senderId, msgId, time.Now(), types.ReceiptTypePlayed)
}

func setOnline(connId int, online bool) {
	c := getConn(connId)
	if c == nil {
		return
	}
	client := c.getClient()
	if client == nil || !client.IsConnected() || client.Store.ID == nil || client.Store.PushName == "" {
		return
	}
	presence := types.PresenceUnavailable
	if online {
		presence = types.PresenceAvailable
	}
	if err := client.SendPresence(context.TODO(), presence); err != nil {
		c.log(LogWarning, fmt.Sprintf("send presence error %v", err))
	}
}

func subscribePresence(connId int, userId string) {
	c := getConn(connId)
	if c == nil {
		return
	}
	userJid, err := types.ParseJID(userId)
	if err != nil || (userJid.Server != types.DefaultUserServer && userJid.Server != types.HiddenUserServer) {
		return
	}
	ctx := context.TODO()
	if err := c.getClient().SubscribePresence(ctx, lidForPN(ctx, c, userJid)); err != nil {
		c.log(LogWarning, fmt.Sprintf("subscribe presence error %v", err))
	}
}

func isMuteActive(act *waSyncAction.MuteAction) bool {
	if act == nil || !act.GetMuted() {
		return false
	}
	end := act.GetMuteEndTimestamp()
	return end <= 0 || time.UnixMilli(end).After(time.Now())
}

func chatMuted(c *conn, chatId string) bool {
	jid, err := types.ParseJID(chatId)
	if err != nil {
		return false
	}
	ctx := context.TODO()
	candidates := []types.JID{jid}
	if jid.Server == types.DefaultUserServer {
		if lid, _ := c.getClient().Store.LIDs.GetLIDForPN(ctx, jid); !lid.IsEmpty() {
			candidates = append(candidates, lid)
		}
	} else if jid.Server == types.HiddenUserServer {
		if pn, _ := c.getClient().Store.LIDs.GetPNForLID(ctx, jid); !pn.IsEmpty() {
			candidates = append(candidates, pn)
		}
	}
	for _, cand := range candidates {
		settings, err := c.getClient().Store.ChatSettings.GetChatSettings(ctx, cand)
		if err != nil || !settings.Found {
			continue
		}
		if !settings.MutedUntil.IsZero() && settings.MutedUntil.After(time.Now()) {
			return true
		}
	}
	return false
}

func mutedChats(connId int, chatIds []string) []string {
	muted := []string{}
	c := getConn(connId)
	if c == nil {
		return muted
	}
	for _, id := range chatIds {
		if id != "" && chatMuted(c, id) {
			muted = append(muted, id)
		}
	}
	return muted
}

func lidForPN(ctx context.Context, c *conn, jid types.JID) types.JID {
	if client := c.getClient(); client != nil && jid.Server == types.DefaultUserServer {
		if lid, _ := client.Store.LIDs.GetLIDForPN(ctx, jid); !lid.IsEmpty() {
			return lid
		}
	}
	return jid
}

func sendChatAppState(connId int, chatId string, label string, build func(target types.JID) appstate.PatchInfo) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	jid, err := types.ParseJID(chatId)
	if err != nil {
		return false
	}
	ctx := context.TODO()
	if err := c.getClient().SendAppState(ctx, build(lidForPN(ctx, c, jid))); err != nil {
		c.log(LogWarning, fmt.Sprintf("%s error %v", label, err))
		return false
	}
	return true
}

func setMute(connId int, chatId string, muted bool) bool {
	return sendChatAppState(connId, chatId, "set mute", func(target types.JID) appstate.PatchInfo {
		return appstate.BuildMute(target, muted, 0)
	})
}

func deleteChat(connId int, chatId string, last msgRef, deleteMedia bool) bool {
	return sendChatAppState(connId, chatId, "delete chat", func(target types.JID) appstate.PatchInfo {
		ts, key := lastMessageKey(target, last)
		return appstate.BuildDeleteChat(target, ts, key, deleteMedia)
	})
}

func lastMessageKey(target types.JID, last msgRef) (time.Time, *waCommon.MessageKey) {
	if last.MessageID == "" {
		return time.Time{}, nil
	}
	key := &waCommon.MessageKey{
		RemoteJID: proto.String(target.String()),
		FromMe:    proto.Bool(last.Outgoing),
		ID:        proto.String(last.MessageID),
	}
	if target.Server == types.GroupServer && last.SenderID != "" {
		if sender, err := types.ParseJID(last.SenderID); err == nil {
			key.Participant = proto.String(sender.String())
		}
	}
	return time.Unix(last.Timestamp, 0), key
}

func setArchived(connId int, chatId string, archived bool, last msgRef) bool {
	return sendChatAppState(connId, chatId, "archive", func(target types.JID) appstate.PatchInfo {
		ts, key := lastMessageKey(target, last)
		return appstate.BuildArchive(target, archived, ts, key)
	})
}

func (c *conn) keepChatsArchived(force bool) {
	client := c.getClient()
	if client == nil || client.Store.ID == nil {
		return
	}
	user := client.Store.ID.User
	marker := c.path + "/keep-archived-sent"
	if done, err := os.ReadFile(marker); !force && err == nil && string(done) == user {
		return
	}
	patch := appstate.PatchInfo{
		Type: appstate.WAPatchRegularLow,
		Mutations: []appstate.MutationInfo{{
			Index:   []string{appstate.IndexSettingUnarchiveChats},
			Version: 4,
			Value: &waSyncAction.SyncActionValue{
				UnarchiveChatsSetting: &waSyncAction.UnarchiveChatsSetting{UnarchiveChats: proto.Bool(false)},
			},
		}},
	}
	if err := client.SendAppState(context.TODO(), patch); err != nil {
		c.log(LogWarning, fmt.Sprintf("keep chats archived error %v", err))
		return
	}
	if err := os.WriteFile(marker, []byte(user), 0600); err != nil {
		c.log(LogWarning, fmt.Sprintf("keep chats archived marker error %v", err))
	}
}

func deleteMessagesForMe(connId int, chatId string, refs []msgRef) bool {
	return sendChatAppState(connId, chatId, "delete for me", func(target types.JID) appstate.PatchInfo {
		patch := appstate.PatchInfo{Type: appstate.WAPatchRegularHigh}
		for _, m := range refs {
			isFromMe, participant := "0", "0"
			if m.Outgoing {
				isFromMe = "1"
			} else if target.Server == types.GroupServer {
				if sender, err := types.ParseJID(m.SenderID); err == nil {
					participant = sender.String()
				}
			}
			patch.Mutations = append(patch.Mutations, appstate.MutationInfo{
				Index:   []string{appstate.IndexDeleteMessageForMe, target.String(), m.MessageID, isFromMe, participant},
				Version: 3,
				Value: &waSyncAction.SyncActionValue{
					DeleteMessageForMeAction: &waSyncAction.DeleteMessageForMeAction{
						DeleteMedia:      proto.Bool(false),
						MessageTimestamp: proto.Int64(m.Timestamp),
					},
				},
			})
		}
		return patch
	})
}

func setPinned(connId int, chatId string, pinned bool) bool {
	return sendChatAppState(connId, chatId, "pin", func(target types.JID) appstate.PatchInfo {
		return appstate.BuildPin(target, pinned)
	})
}

func leaveChat(connId int, chatId string) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	jid, err := types.ParseJID(chatId)
	if err != nil {
		return false
	}
	ctx := context.TODO()
	if jid.Server == types.NewsletterServer {
		err = c.getClient().UnfollowNewsletter(ctx, jid)
	} else {
		err = c.getClient().LeaveGroup(ctx, jid)
	}
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("leave chat error %v", err))
		return false
	}
	return true
}

func contactName(info types.ContactInfo) string {
	if info.FullName != "" {
		return info.FullName
	}
	if info.FirstName != "" {
		return info.FirstName
	}
	return info.PushName
}

func requestContacts(c *conn) {
	client := c.getClient()
	if client.Store.ID == nil {
		return
	}
	ctx := context.TODO()

	selfId := strFromJid(*client.Store.ID)
	selfName := client.Store.PushName
	c.listener.OnContact(selfId, selfName, phoneFromUserId(selfId), true, false, true)
	selfLid := ""
	if lid := client.Store.LID; !lid.IsEmpty() {
		selfLid = strFromJid(lid.ToNonAD())
		c.listener.OnContact(selfLid, selfName, "", true, false, false)
	}

	contacts, err := client.Store.Contacts.GetAllContacts(ctx)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("get contacts error %v", err))
	} else {
		type contactEntry struct {
			name  string
			saved bool
		}
		names := make(map[string]contactEntry)
		isSaved := func(info types.ContactInfo) bool {
			return info.FullName != "" || info.FirstName != ""
		}

		for jid, info := range contacts {
			if jid.Server == types.HiddenUserServer {
				continue
			}
			name := contactName(info)
			if name == "" {
				continue
			}
			names[strFromJid(jid)] = contactEntry{name, isSaved(info)}
			if lid, _ := client.Store.LIDs.GetLIDForPN(ctx, jid); !lid.IsEmpty() {
				names[strFromJid(lid)] = contactEntry{name, false}
			}
		}

		for jid, info := range contacts {
			if jid.Server != types.HiddenUserServer {
				continue
			}
			userId := strFromJid(jid)
			if _, known := names[userId]; known {
				continue
			}
			name := contactName(info)
			if pid, _ := client.Store.LIDs.GetPNForLID(ctx, jid); !pid.IsEmpty() {
				if pentry, ok := names[strFromJid(pid)]; ok {
					names[userId] = pentry
					continue
				}
			}
			if name != "" {
				names[userId] = contactEntry{name, isSaved(info)}
			}
		}

		for userId, e := range names {
			if userId == selfId || userId == selfLid {
				continue
			}
			c.listener.OnContact(userId, e.name, phoneFromUserId(userId), false, false, e.saved)
		}
	}

	groups, err := client.GetJoinedGroups(ctx)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("get groups error %v", err))
	} else {
		for _, group := range groups {
			c.listener.OnContact(strFromJid(group.JID), group.Name, "", false, true, false)
		}
	}

	c.listener.OnContactsSynced()

	requestNewsletters(c)
}

const newsletterFetchTimeout = 20 * time.Second

func requestNewsletters(c *conn) {
	mx.Lock()
	fetched := c.newslettersFetched
	mx.Unlock()
	if fetched {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), newsletterFetchTimeout)
	defer cancel()
	newsletters, err := c.getClient().GetSubscribedNewsletters(ctx)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("get newsletters error %v", err))
		return
	}
	valid := newsletters[:0]
	roles := make(map[string]types.NewsletterRole)
	for _, nl := range newsletters {
		if nl == nil || nl.ID.Server != types.NewsletterServer || nl.ID.User == "" {
			continue
		}
		valid = append(valid, nl)
		if nl.ViewerMeta != nil {
			roles[strFromJid(nl.ID)] = nl.ViewerMeta.Role
		}
	}
	mx.Lock()
	c.newsletterRoles = roles
	c.newslettersFetched = true
	mx.Unlock()
	for _, nl := range valid {
		if name := nl.ThreadMeta.Name.Text; name != "" {
			c.listener.OnContact(strFromJid(nl.ID), name, "", false, false, false)
		}
	}
}

func newsletterCanPost(connId int, chatId string) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	mx.Lock()
	role := c.newsletterRoles[chatId]
	mx.Unlock()
	return role == types.NewsletterRoleOwner || role == types.NewsletterRoleAdmin
}

func resolveChatId(connId int, chatId string) string {
	c := getConn(connId)
	if c == nil {
		return chatId
	}
	jid, err := types.ParseJID(chatId)
	if err != nil {
		return chatId
	}
	return getChatId(c.getClient(), &jid, nil)
}

func getAvatarPath(connId int, chatId string) string {
	return fetchAvatar(connId, chatId, true)
}

func getAvatarFullPath(connId int, chatId string) string {
	return fetchAvatar(connId, chatId, false)
}

func avatarFilePath(c *conn, chatId string, preview bool) string {
	sanitized := safeName(chatId, true)
	suffix := ".jpg"
	if !preview {
		suffix = "_full.jpg"
	}
	return c.path + "/avatars/" + sanitized + suffix
}

func fetchAvatar(connId int, chatId string, preview bool) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	avatarPath := avatarFilePath(c, chatId, preview)
	cached := ""
	if info, err := os.Stat(avatarPath); err == nil {
		cached = avatarPath
		if time.Since(info.ModTime()) < time.Hour {
			return avatarPath
		}
	}

	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		return cached
	}
	start := time.Now()
	var data []byte
	picId := ""
	if chatJid.Server == types.NewsletterServer {
		data = newsletterPicture(c, chatJid, preview)
	} else {
		existing := ""
		if cached != "" {
			if b, err := os.ReadFile(avatarPath + ".id"); err == nil {
				existing = string(b)
			}
		}
		pic, err := c.getClient().GetProfilePictureInfo(context.TODO(), chatJid,
			&whatsmeow.GetProfilePictureParams{Preview: preview, ExistingID: existing})
		switch {
		case errors.Is(err, whatsmeow.ErrProfilePictureNotSet),
			errors.Is(err, whatsmeow.ErrProfilePictureUnauthorized):
			os.Remove(avatarPath)
			os.Remove(avatarPath + ".id")
			return ""
		case err != nil:
		case pic == nil:
			if existing != "" {
				os.Chtimes(avatarPath, start, start)
				markIfChangedSince(avatarPath, start)
			}
			return cached
		default:
			data = downloadAvatar(pic.URL)
			picId = pic.ID
		}
	}
	if data == nil {
		return cached
	}
	tmp := fmt.Sprintf("%s.tmp%d", avatarPath, time.Now().UnixNano())
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		os.Remove(tmp)
		return cached
	}
	if err := os.Rename(tmp, avatarPath); err != nil {
		os.Remove(tmp)
		return cached
	}
	if picId != "" {
		os.WriteFile(avatarPath+".id", []byte(picId), 0600)
	} else {
		os.Remove(avatarPath + ".id")
	}
	markIfChangedSince(avatarPath, start)
	return avatarPath
}

var avatarChangedAt sync.Map

func markIfChangedSince(avatarPath string, start time.Time) {
	if t, ok := avatarChangedAt.Load(avatarPath); ok && !t.(time.Time).Before(start) {
		os.Chtimes(avatarPath, time.Unix(0, 0), time.Unix(0, 0))
	}
}

var avatarHTTP = &http.Client{Timeout: 20 * time.Second}

func downloadAvatar(url string) []byte {
	if url == "" {
		return nil
	}
	resp, err := avatarHTTP.Get(url)
	if err != nil {
		return nil
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, maxAvatarBytes+1))
	if err != nil || len(data) > maxAvatarBytes {
		return nil
	}
	return data
}

func newsletterPicture(c *conn, jid types.JID, preview bool) []byte {
	ctx, cancel := context.WithTimeout(context.Background(), newsletterFetchTimeout)
	defer cancel()
	client := c.getClient()
	meta, err := client.GetNewsletterInfo(ctx, jid)
	if err != nil || meta == nil {
		return nil
	}
	pic := &meta.ThreadMeta.Preview
	if !preview && meta.ThreadMeta.Picture != nil {
		pic = meta.ThreadMeta.Picture
	}
	if pic.URL != "" {
		return downloadAvatar(pic.URL)
	}
	if pic.DirectPath == "" {
		return nil
	}
	data, err := client.DownloadMediaWithOnlyPath(ctx, pic.DirectPath)
	if err != nil || len(data) > maxAvatarBytes {
		return nil
	}
	return data
}

const maxAvatarBytes = 8 << 20

func getCachedAvatarPath(connId int, chatId string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	path := avatarFilePath(c, chatId, true)
	if _, err := os.Stat(path); err != nil {
		return ""
	}
	return path
}

func handleEvent(connId int, c *conn, rawEvt interface{}) {
	switch evt := rawEvt.(type) {

	case *events.Connected:
		mx.Lock()
		c.newslettersFetched = false
		mx.Unlock()
		c.setState("connected")
		go c.keepChatsArchived(false)
		c.drainHistory()

	case *events.DeleteForMe:
		if evt.FromFullSync {
			return
		}
		c.listener.OnMessageDeletedForMe(getChatId(c.getClient(), &evt.ChatJID, nil), evt.MessageID)

	case *events.UnarchiveChatsSetting:
		if evt.Action.GetUnarchiveChats() {
			go c.keepChatsArchived(true)
		}

	case *events.Disconnected:
		c.setState("disconnected")

	case *events.LoggedOut:
		c.setState("logged_out")
		if !c.resetDevice() {
			c.setState(stateStoreBroken)
		}

	case *events.ClientOutdated:
		c.setState("outdated")

	case *events.StreamReplaced:
		c.setState("disconnected")

	case *events.TemporaryBan:
		c.log(LogWarning, "temporarily banned: "+evt.String())
		c.setState("disconnected")

	case *events.ConnectFailure:
		c.log(LogError, fmt.Sprintf("connect failure %s: %s", evt.Reason, evt.Message))
		c.setState("disconnected")

	case *events.CATRefreshError:
		c.log(LogError, fmt.Sprintf("CAT refresh error %v", evt.Error))
		c.setState("disconnected")

	case *events.AppStateSyncComplete:
		if evt.Name == appstate.WAPatchCriticalBlock {
			if cl := c.getClient(); cl != nil && cl.IsConnected() {
				c.setState("connected")
			}
		} else if evt.Name == appstate.WAPatchRegular {
			requestContactsAsync(c)
		}

	case *events.OfflineSyncCompleted:
		requestContactsAsync(c)

	case *events.Message:
		if n := evt.Message.GetProtocolMessage().GetHistorySyncNotification(); n != nil && evt.Info.IsFromMe {
			c.storeHistoryNotification(evt.Info.ID, n)
			return
		}
		liftBotMetadata(evt.RawMessage)
		handleMessageFull(c, evt.Info, evt.Message, false, false, false, evt.IsViewOnce, false)

	case *events.UndecryptableMessage:
		handleUndecryptableMessage(c, evt)

	case *events.Receipt:
		handleReceipt(c, evt)

	case *events.ChatPresence:
		chatId := getChatId(c.getClient(), &evt.Chat, &evt.Sender)
		userId := getUserId(c.getClient(), &evt.Chat, &evt.Sender)
		state := "paused"
		if evt.State == types.ChatPresenceComposing {
			if evt.Media == types.ChatPresenceMediaAudio {
				state = "recording"
			} else {
				state = "typing"
			}
		}
		c.listener.OnChatState(chatId, userId, state)

	case *events.Mute:
		chatId := getChatId(c.getClient(), &evt.JID, nil)
		c.listener.OnMute(chatId, isMuteActive(evt.Action))

	case *events.Archive:
		c.listener.OnArchive(getChatId(c.getClient(), &evt.JID, nil), evt.Action.GetArchived())
		c.emitAnchor(evt.JID, evt.Action.GetMessageRange(), !evt.FromFullSync)

	case *events.MarkChatAsRead:
		c.emitAnchor(evt.JID, evt.Action.GetMessageRange(), !evt.FromFullSync)

	case *events.Pin:
		c.listener.OnPin(getChatId(c.getClient(), &evt.JID, nil), evt.Action.GetPinned())

	case *events.DeleteChat:
		if !evt.FromFullSync {
			c.listener.OnChatDeleted(getChatId(c.getClient(), &evt.JID, nil), evt.DeleteMedia)
		}

	case *events.Presence:
		userId := getUserId(c.getClient(), nil, &evt.From)
		lastSeen := int64(0)
		if !evt.LastSeen.IsZero() {
			lastSeen = evt.LastSeen.Unix()
		}
		c.listener.OnPresence(userId, !evt.Unavailable, lastSeen)


	case *events.MediaRetry:
		handleMediaRetryEvent(c, evt)

	case *events.GroupInfo:
		handleGroupEvent(c, evt)

	case *events.Picture:
		handlePictureChange(c, evt)
	case *events.NewsletterLiveUpdate:
		handleNewsletterLiveUpdate(c, evt)
	}
}

func handlePictureChange(c *conn, evt *events.Picture) {
	client := c.getClient()
	if client == nil {
		return
	}
	chatId := getChatId(client, &evt.JID, nil)
	ids := []string{chatId}
	if raw := strFromJid(evt.JID); raw != chatId {
		ids = append(ids, raw)
	}
	now := time.Now()
	for _, id := range ids {
		for _, preview := range []bool{true, false} {
			path := avatarFilePath(c, id, preview)
			avatarChangedAt.Store(path, now)
			if evt.Remove {
				os.Remove(path)
				os.Remove(path + ".id")
			} else {
				os.Chtimes(path, time.Unix(0, 0), time.Unix(0, 0))
			}
		}
		c.listener.OnAvatarChanged(id)
	}
}

func removeAvatarFiles(c *conn, chatId string) {
	for _, preview := range []bool{true, false} {
		path := avatarFilePath(c, chatId, preview)
		os.Remove(path)
		os.Remove(path + ".id")
	}
}

func handleGroupEvent(c *conn, evt *events.GroupInfo) {
	client := c.getClient()
	if client == nil {
		return
	}
	chatId := getChatId(client, &evt.JID, nil)
	senderId := ""
	if evt.Sender != nil {
		senderId = getUserId(client, &evt.JID, evt.Sender)
	}
	timeSent := evt.Timestamp.Unix()
	emit := func(msgId, sender, msgType, text string) {
		if sender == "" {
			sender = chatId
		}
		isRead := msgType != "left" && msgType != "removed"
		c.listener.OnMessage(chatId, msgId, sender, text, c.isSelf(sender), timeSent, isRead, msgType,
			"", 0, 0, 0, false, false, "", "", "", "", false)
	}
	lineId := func(msgType, key string) string { return fmt.Sprintf("%s-%d-%s", msgType, timeSent, key) }
	members := func(jids []types.JID) (string, string) {
		ids := make([]string, 0, len(jids))
		for i := range jids {
			ids = append(ids, getUserId(client, nil, &jids[i]))
		}
		return strings.Join(ids, ","), ids[0]
	}
	if len(evt.Leave) > 0 {
		text, first := members(evt.Leave)
		leaver := getUserId(client, &evt.JID, &evt.Leave[0])
		if len(evt.Leave) == 1 && (senderId == "" || senderId == leaver) {
			emit(lineId("leave", first), leaver, "left", "")
		} else {
			emit(lineId("leave", first), senderId, "removed", text)
		}
	}
	if len(evt.Join) > 0 {
		text, first := members(evt.Join)
		joiner := getUserId(client, &evt.JID, &evt.Join[0])
		if len(evt.Join) == 1 && (senderId == "" || evt.JoinReason == "invite" || senderId == joiner) {
			emit(lineId("joined", first), joiner, "joined", "")
		} else {
			emit(lineId("added", first), senderId, "added", text)
		}
	}
	if len(evt.Promote) > 0 {
		text, first := members(evt.Promote)
		emit(lineId("promoted", first), senderId, "promoted", text)
	}
	if len(evt.Demote) > 0 {
		text, first := members(evt.Demote)
		emit(lineId("demoted", first), senderId, "demoted", text)
	}
	if evt.Name != nil && evt.Name.Name != "" {
		c.listener.OnContact(chatId, evt.Name.Name, "", false, true, false)
		emit(lineId("renamed", ""), senderId, "renamed", evt.Name.Name)
	}
}

func handleMediaRetryEvent(c *conn, evt *events.MediaRetry) {
	pending, ok := c.takePendingMediaRetry(evt.MessageID)
	if !ok {
		return
	}
	if pending.timer != nil {
		pending.timer.Stop()
	}
	fail := func(why string, err error) {
		c.log(LogWarning, fmt.Sprintf("%s error %v", why, err))
		c.listener.OnFileDownloaded(pending.chatId, evt.MessageID, "", 3)
	}
	notif, err := whatsmeow.DecryptMediaRetryNotification(evt, pending.downloadable.GetMediaKey())
	if err != nil {
		fail("media retry decrypt", err)
		return
	}
	if notif.GetResult() != waMmsRetry.MediaRetryNotification_SUCCESS {
		fail("media retry result", fmt.Errorf("result=%v", notif.GetResult()))
		return
	}
	pending.setDirectPath(notif.GetDirectPath())
	msgId := evt.MessageID
	go func() {
		path, err := downloadToPath(c, pending.chatId, msgId, pending.downloadable, pending.ext, pending.total)
		if err != nil {
			if errors.Is(err, context.Canceled) {
				c.listener.OnFileDownloaded(pending.chatId, msgId, "", 0)
				return
			}
			fail("media retry download", err)
			return
		}
		c.listener.OnFileDownloaded(pending.chatId, msgId, path, 2)
	}()
}

func handleReceipt(c *conn, receipt *events.Receipt) {
	chatId := getChatId(c.getClient(), &receipt.Chat, &receipt.Sender)
	switch receipt.Type {
	case events.ReceiptTypeReadSelf:
		c.listener.OnChatReadSelf(chatId, "")
		emitReceiptRefs(c, chatId, receipt, "read")
	case events.ReceiptTypeRead:
		for _, msgId := range receipt.MessageIDs {
			c.listener.OnMessageRead(chatId, msgId)
		}
	case events.ReceiptTypePlayed, types.ReceiptTypePlayedSelf:
		for _, msgId := range receipt.MessageIDs {
			c.listener.OnMessagePlayed(chatId, msgId)
		}
		if receipt.Type == types.ReceiptTypePlayedSelf {
			emitReceiptRefs(c, chatId, receipt, "played")
		}
	}
}

func emitReceiptRefs(c *conn, chatId string, receipt *events.Receipt, reason string) {
	if receipt.Chat.Server == types.NewsletterServer || isStatusBroadcast(receipt.Chat) {
		return
	}
	sender := receipt.MessageSender
	if sender.IsEmpty() {
		if receipt.Chat.Server == types.GroupServer {
			return
		}
		sender = receipt.Chat
	}
	c.listener.OnMessageRef(chatId, receipt.MessageIDs, getUserId(c.getClient(), &receipt.Chat, &sender), reason)
}

func reactionTargetSender(c *conn, info types.MessageInfo, key *waCommon.MessageKey) string {
	client := c.getClient()
	if key.GetFromMe() {
		return getUserId(client, &info.Chat, &info.Sender)
	}
	if part := key.GetParticipant(); part != "" {
		if jid, err := types.ParseJID(part); err == nil {
			return getUserId(client, &info.Chat, &jid)
		}
		return ""
	}
	if info.Chat.Server == types.GroupServer {
		return ""
	}
	if info.IsFromMe {
		return getChatId(client, &info.Chat, nil)
	}
	if client.Store.ID != nil {
		return strFromJid(*client.Store.ID)
	}
	return ""
}

func historyPage(msgs []*waHistorySync.HistorySyncMsg) (size int, oldestId string, oldestTime int64, oldestFromMe bool) {
	for _, syncMessage := range msgs {
		webMessageInfo := syncMessage.Message
		id := webMessageInfo.GetKey().GetID()
		if id == "" {
			continue
		}
		size++
		t := int64(webMessageInfo.GetMessageTimestamp())
		if oldestId == "" || t <= oldestTime {
			oldestId, oldestTime, oldestFromMe = id, t, webMessageInfo.GetKey().GetFromMe()
		}
	}
	return
}

func handleHistorySync(c *conn, historySync *events.HistorySync, bulk bool) {
	client := c.getClient()
	if client.Store.ID == nil {
		return
	}
	selfJid := *client.Store.ID

	onDemand := bulk || historySync.Data.GetSyncType() == waHistorySync.HistorySync_ON_DEMAND
	answers := onDemand && !bulk

	progress := int(historySync.Data.GetProgress())
	c.listener.OnSyncProgress(progress)

	c.log(LogDebug, fmt.Sprintf("history sync: type=%s conversations=%d progress=%d",
		historySync.Data.GetSyncType(), len(historySync.Data.GetConversations()), progress))

	answeredPending := false
	for _, conversation := range historySync.Data.GetConversations() {
		chatJid, err := types.ParseJID(conversation.GetID())
		if err != nil {
			continue
		}
		if isStatusBroadcast(chatJid) {
			continue
		}

		type parsedMsg struct {
			info      *types.MessageInfo
			msg       *waE2E.Message
			viewOnce  bool
			peerRead  bool
			played    bool
			reactions []*waWeb.Reaction
			votes     []*waWeb.PollUpdate
		}
		pageSize, oldestId, oldestTime, oldestFromMe := historyPage(conversation.GetMessages())

		var parsed []parsedMsg
		for _, syncMessage := range conversation.GetMessages() {
			webMessageInfo := syncMessage.Message
			messageInfo := parseWebMessageInfo(selfJid, chatJid, webMessageInfo)
			message := webMessageInfo.GetMessage()
			if messageInfo == nil || message == nil {
				continue
			}
			status := webMessageInfo.GetStatus()
			peerRead := status >= waWeb.WebMessageInfo_READ
			played := status >= waWeb.WebMessageInfo_PLAYED
			liftBotMetadata(message)
			unwrapped := (&events.Message{RawMessage: message}).UnwrapRaw()
			parsed = append(parsed, parsedMsg{messageInfo, unwrapped.Message, unwrapped.IsViewOnce,
				peerRead, played, webMessageInfo.GetReactions(), webMessageInfo.GetPollUpdates()})
		}

		sort.SliceStable(parsed, func(i, j int) bool {
			return parsed[i].info.Timestamp.After(parsed[j].info.Timestamp)
		})

		convChatId := getChatId(client, &chatJid, nil)
		forExport := answers && c.exportRouted(convChatId)
		answerRequest := func() {
			if !answers {
				return
			}
			answeredPending = true
			c.clearPendingActive()
			c.listener.OnChatHistoryDelivered(convChatId, pageSize, forExport,
				oldestId, oldestTime, oldestFromMe)
		}
		if forExport {
			for _, p := range parsed {
				id, msg := p.info.ID, p.msg
				action, target, inner := protocolOf(msg)
				switch action {
				case protoIgnore:
					continue
				case protoRevoke:
					c.listener.OnExportRevoke(convChatId, target)
					continue
				case protoEdit:
					id, msg = target, inner
				}
				content, ok := getMessageContent(msg, false)
				if !ok || content.msgType == unsupportedType {
					continue
				}
				if p.viewOnce {
					content = viewOnceContent(content)
				}
				senderId := getUserId(client, &p.info.Chat, &p.info.Sender)
				c.listener.OnExportMessage(convChatId, id, senderId, content.text,
					p.info.IsFromMe, p.info.Timestamp.Unix(), content.msgType,
					content.fileId, p.info.PushName, action == protoEdit)
				for i, fileId := range content.extraFileIds {
					c.listener.OnExportMessage(convChatId, fmt.Sprintf("%s~%d", id, i+1), senderId, "",
						p.info.IsFromMe, p.info.Timestamp.Unix(), content.msgType,
						fileId, p.info.PushName, action == protoEdit)
				}
			}
			answerRequest()
			continue
		}

		unreadLeft := int(conversation.GetUnreadCount())
		if onDemand {
			unreadLeft = 0
		}

		lastMessageTime := int64(0)
		hasMessages := false
		for _, p := range parsed {
			if p.msg.GetProtocolMessage() != nil {
				continue
			}
			isRead := true
			if !p.info.IsFromMe && unreadLeft > 0 && isDisplayable(p.msg) {
				isRead = false
				unreadLeft--
			}
			handleMessageFull(c, *p.info, p.msg, isRead, p.peerRead, true, p.viewOnce, false)
			if p.played {
				c.listener.OnMessagePlayed(getChatId(client, &p.info.Chat, &p.info.Sender), p.info.ID)
			}
			for _, reaction := range p.reactions {
				sender := reactionSender(c, chatJid, reaction.GetKey())
				if sender == "" || reaction.GetText() == "" {
					continue
				}
				c.listener.OnReaction(
					getChatId(client, &p.info.Chat, &p.info.Sender),
					p.info.ID, sender, reaction.GetText(), reaction.GetSenderTimestampMS()/1000)
			}
			for _, vote := range p.votes {
				voter := reactionSender(c, chatJid, vote.GetPollUpdateMessageKey())
				if voter == "" {
					continue
				}
				c.listener.OnPollVote(getChatId(client, &p.info.Chat, &p.info.Sender), p.info.ID, voter,
					pollHashes(vote.GetVote().GetSelectedOptions()), vote.GetSenderTimestampMS()/1000)
			}
			hasMessages = true
			if t := p.info.Timestamp.Unix(); t > lastMessageTime {
				lastMessageTime = t
			}
		}
		for i := len(parsed) - 1; i >= 0; i-- {
			p := parsed[i]
			if p.msg.GetProtocolMessage() == nil {
				continue
			}
			handleMessageFull(c, *p.info, p.msg, true, p.peerRead, true, false, false)
		}

		if hasMessages && !onDemand {
			c.listener.OnChat(convChatId, conversation.GetName(), int(conversation.GetUnreadCount()),
				conversation.GetArchived(), lastMessageTime)
			if conversation.GetPinned() > 0 {
				c.listener.OnPin(convChatId, true)
			}
		}
		answerRequest()
	}

	if answers && !answeredPending {
		if chatId, forExport, ok := c.takePendingHistory(); ok {
			c.log(LogDebug, fmt.Sprintf("on-demand page empty: chat=%s export=%v", chatId, forExport))
			c.listener.OnChatHistoryDelivered(chatId, 0, forExport, "", 0, false)
		}
	}
}

func isDisplayable(msg *waE2E.Message) bool {
	if msg == nil || msg.GetReactionMessage() != nil || msg.GetProtocolMessage() != nil {
		return false
	}
	_, ok := getMessageContent(msg, false)
	return ok
}

func reactionUserId(c *conn, jid types.JID) string {
	if jid.Server == types.HiddenUserServer {
		if pn, _ := c.getClient().Store.LIDs.GetPNForLID(context.TODO(), jid); !pn.IsEmpty() {
			return strFromJid(pn)
		}
	}
	return strFromJid(jid)
}

func reactionSender(c *conn, chatJid types.JID, key *waCommon.MessageKey) string {
	if key == nil {
		return ""
	}
	if key.GetFromMe() {
		if c.getClient().Store.ID != nil {
			return strFromJid(*c.getClient().Store.ID)
		}
		return ""
	}
	if part := key.GetParticipant(); part != "" {
		if jid, err := types.ParseJID(part); err == nil {
			return reactionUserId(c, jid)
		}
	}
	return getChatId(c.getClient(), &chatJid, nil)
}

func (c *conn) isSelfChat(chatId string) bool {
	return c.getClient().Store.ID != nil && chatId == strFromJid(*c.getClient().Store.ID)
}

func (c *conn) messageIsRead(chatId string, fromMe bool, timeSent time.Time, isSyncRead bool, peerRead bool) bool {
	isSelf := c.isSelfChat(chatId)
	if fromMe {
		return peerRead || isSelf
	}
	return isSyncRead || isSelf || timeSent.Before(c.getTimeRead(chatId))
}

func handleMessageFull(c *conn, messageInfo types.MessageInfo, msg *waE2E.Message, isSyncRead bool, peerRead bool, isHistory bool, isViewOnce bool, ownSend bool) {
	if isStatusBroadcast(messageInfo.Chat) {
		return
	}
	if r := msg.GetReactionMessage(); r != nil {
		if key := r.GetKey(); key != nil && key.GetID() != "" {
			chatId := getChatId(c.getClient(), &messageInfo.Chat, &messageInfo.Sender)
			senderId := reactionUserId(c, messageInfo.Sender)
			c.listener.OnReaction(chatId, key.GetID(), senderId, r.GetText(), messageInfo.Timestamp.Unix())
			if !isHistory && !ownSend && r.GetText() != "" {
				if target := reactionTargetSender(c, messageInfo, key); target != "" {
					c.listener.OnMessageRef(chatId, []string{key.GetID()}, target, "reaction")
				}
			}
		}
		return
	}
	if msg.GetPollUpdateMessage() != nil {
		handlePollVote(c, messageInfo, msg)
		return
	}

	isEdited := len(messageInfo.Edit) > 0
	switch action, target, inner := protocolOf(msg); action {
	case protoIgnore:
		return
	case protoRevoke:
		chatId := getChatId(c.getClient(), &messageInfo.Chat, &messageInfo.Sender)
		c.listener.OnMessageDeleted(chatId, target)
		return
	case protoEdit:
		messageInfo.ID, msg, isEdited = target, inner, true
	}

	content, ok := getMessageContent(msg, ownSend)
	if !ok {
		return
	}
	if isViewOnce {
		content = viewOnceContent(content)
	}

	chatId := getChatId(c.getClient(), &messageInfo.Chat, &messageInfo.Sender)
	senderId := getUserId(c.getClient(), &messageInfo.Chat, &messageInfo.Sender)
	fromMe := messageInfo.IsFromMe
	timeSent := messageInfo.Timestamp
	isRead := c.messageIsRead(chatId, fromMe, timeSent, isSyncRead, peerRead)

	c.listener.OnMessage(chatId, messageInfo.ID, senderId, content.text, fromMe, timeSent.Unix(),
		isRead, content.msgType, content.fileId, content.fileSize, content.latitude, content.longitude,
		isHistory, isEdited, content.quotedId, content.quotedText,
		content.quotedType, messageInfo.PushName, content.forwarded)
	for i, fileId := range content.extraFileIds {
		c.listener.OnMessage(chatId, fmt.Sprintf("%s~%d", messageInfo.ID, i+1), senderId, "", fromMe,
			timeSent.Unix(), isRead, content.msgType, fileId, 0, 0, 0,
			isHistory, isEdited, "", "", "", messageInfo.PushName, content.forwarded)
	}
	if len(content.pollOptions) > 0 {
		c.listener.OnPoll(chatId, messageInfo.ID, content.pollOptions, content.pollMulti)
	}
	if !isHistory && !ownSend && content.quotedId != "" && content.quotedSender != "" {
		if jid, err := types.ParseJID(content.quotedSender); err == nil {
			c.listener.OnMessageRef(chatId, []string{content.quotedId}, getUserId(c.getClient(), &messageInfo.Chat, &jid), "reply")
		}
	}
	if len(content.thumb) > 0 {
		c.listener.OnThumbnail(chatId, messageInfo.ID, content.thumb)
	}
	if messageInfo.Chat.Server == types.NewsletterServer && messageInfo.ServerID != 0 {
		c.listener.OnServerId(chatId, messageInfo.ID, int64(messageInfo.ServerID))
	}
}

type protocolAction int

const (
	protoNone protocolAction = iota
	protoEdit
	protoRevoke
	protoIgnore
)

func protocolOf(msg *waE2E.Message) (protocolAction, string, *waE2E.Message) {
	pm := msg.GetProtocolMessage()
	if pm == nil {
		return protoNone, "", msg
	}
	switch pm.GetType() {
	case waE2E.ProtocolMessage_MESSAGE_EDIT:
		if edited := pm.GetEditedMessage(); edited != nil {
			return protoEdit, pm.GetKey().GetID(), edited
		}
	case waE2E.ProtocolMessage_REVOKE:
		return protoRevoke, pm.GetKey().GetID(), nil
	}
	return protoIgnore, "", nil
}

func viewOnceContent(content msgContent) msgContent {
	return msgContent{
		msgType:    viewOnceType,
		quotedId:   content.quotedId,
		quotedText: content.quotedText,
		quotedType: content.quotedType,
		quotedSender: content.quotedSender,
		forwarded:  content.forwarded,
	}
}

func handleUndecryptableMessage(c *conn, evt *events.UndecryptableMessage) {
	if isStatusBroadcast(evt.Info.Chat) {
		return
	}
	msgType := undecryptableType
	if evt.UnavailableType == events.UnavailableTypeViewOnce {
		msgType = viewOnceType
	} else if evt.DecryptFailMode == events.DecryptFailHide {
		return
	}
	chatId := getChatId(c.getClient(), &evt.Info.Chat, &evt.Info.Sender)
	senderId := getUserId(c.getClient(), &evt.Info.Chat, &evt.Info.Sender)
	timeSent := evt.Info.Timestamp
	isRead := c.messageIsRead(chatId, evt.Info.IsFromMe, timeSent, false, false)
	c.listener.OnMessage(chatId, evt.Info.ID, senderId, "", evt.Info.IsFromMe, timeSent.Unix(),
		isRead, msgType, "", 0, 0, 0, false, false, "", "", "", evt.Info.PushName, false)
}

type msgContent struct {
	text       string
	msgType    string
	fileId     string
	fileSize   int64
	thumb      []byte
	quotedId   string
	quotedText string
	quotedType string
	quotedSender string
	forwarded  bool
	latitude   float64
	longitude  float64
	pollOptions []string
	pollMulti   bool
	extraFileIds []string
}


func pollCreationOf(msg *waE2E.Message) *waE2E.PollCreationMessage {
	for _, p := range []*waE2E.PollCreationMessage{
		msg.GetPollCreationMessage(), msg.GetPollCreationMessageV2(),
		msg.GetPollCreationMessageV3(), msg.GetPollCreationMessageV5(),
		msg.GetPollCreationMessageV6(), msg.GetPollCreationMessageV4().GetMessage().GetPollCreationMessage(),
	} {
		if p != nil {
			return p
		}
	}
	return nil
}

func pollHashes(hashes [][]byte) []string {
	out := make([]string, 0, len(hashes))
	for _, h := range hashes {
		out = append(out, "h"+hex.EncodeToString(h))
	}
	return out
}

func handlePollVote(c *conn, info types.MessageInfo, msg *waE2E.Message) {
	key := msg.GetPollUpdateMessage().GetPollCreationMessageKey()
	if key.GetID() == "" {
		return
	}
	vote, err := c.getClient().DecryptPollVote(context.TODO(), &events.Message{Info: info, Message: msg})
	if err != nil {
		c.log(LogDebug, fmt.Sprintf("poll vote decrypt error %v", err))
		return
	}
	chatId := getChatId(c.getClient(), &info.Chat, &info.Sender)
	c.listener.OnPollVote(chatId, key.GetID(), reactionUserId(c, info.Sender),
		pollHashes(vote.GetSelectedOptions()), info.Timestamp.Unix())
}

func sendPoll(connId int, chatId string, msgId string, question string, names []string, multi bool) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	chatJid, err := types.ParseJID(chatId)
	if err != nil {
		return ""
	}
	selectable := 1
	if multi {
		selectable = 0
	}
	return sendWithEcho(c, chatJid, msgId, c.getClient().BuildPollCreation(question, names, selectable), "send poll")
}

func votePoll(connId int, chatId string, pollId string, pollSenderId string, pollFromMe bool, names []string) bool {
	c := getConn(connId)
	if c == nil {
		return false
	}
	client := c.getClient()
	chatJid, err := types.ParseJID(chatId)
	if err != nil || client.Store.ID == nil {
		return false
	}
	sender := chatJid
	if pollFromMe {
		sender = client.Store.ID.ToNonAD()
	} else if pollSenderId != "" {
		if s, err := types.ParseJID(pollSenderId); err == nil {
			sender = s
		}
	}
	info := &types.MessageInfo{
		MessageSource: types.MessageSource{Chat: chatJid, Sender: sender, IsFromMe: pollFromMe,
			IsGroup: chatJid.Server == types.GroupServer},
		ID: pollId,
	}
	if names == nil {
		names = []string{}
	}
	vote, err := client.BuildPollVote(context.TODO(), info, names)
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("poll vote build error %v", err))
		return false
	}
	if _, err := client.SendMessage(context.Background(), chatJid, vote); err != nil {
		c.log(LogWarning, fmt.Sprintf("poll vote send error %v", err))
		return false
	}
	return true
}

func extractQuote(ci *waE2E.ContextInfo) (id string, text string, msgType string) {
	if ci == nil {
		return "", "", ""
	}
	id = ci.GetStanzaID()
	if id == "" {
		return "", "", ""
	}
	quoted := ci.GetQuotedMessage()
	if quoted == nil {
		return id, "", ""
	}
	qc, ok := getMessageContent(quoted, false)
	if !ok {
		return id, "", ""
	}
	if qc.msgType == "audio" {
		return id, "", qc.msgType
	}
	return id, qc.text, qc.msgType
}

func contactText(name, vcard string) (text, waid string) {
	var phones []string
	for _, l := range strings.Split(vcard, "\n") {
		l = strings.TrimRight(l, "\r")
		u := strings.ToUpper(l)
		if !strings.HasPrefix(u, "TEL") && !strings.Contains(u, ".TEL") {
			continue
		}
		i := strings.LastIndex(l, ":")
		if i < 0 {
			continue
		}
		num := strings.TrimSpace(l[i+1:])
		if j := strings.Index(l[:i], "waid="); j >= 0 {
			w := l[j+5 : i]
			if k := strings.IndexByte(w, ';'); k >= 0 {
				w = w[:k]
			}
			if waid == "" {
				waid = w
			}
			if w != "" {
				num = "+" + w
			}
		}
		phones = append(phones, num)
	}
	phones = contactNumbers(phones)
	if name == "" {
		if len(phones) == 0 {
			return "", waid
		}
		name = phones[0]
	}
	return strings.Join(append([]string{name}, phones...), "\n"), waid
}

func contactNumbers(numbers []string) []string {
	out := make([]string, 0, len(numbers))
	seen := map[string]bool{}
	for _, n := range numbers {
		n = strings.TrimSpace(n)
		digits := strings.Map(func(r rune) rune {
			if r >= '0' && r <= '9' {
				return r
			}
			return -1
		}, n)
		if digits == "" || seen[digits] {
			continue
		}
		seen[digits] = true
		out = append(out, n)
	}
	return out
}

func fromContext(ci *waE2E.ContextInfo) msgContent {
	id, text, msgType := extractQuote(ci)
	m := msgContent{
		quotedId:   id,
		quotedText: text,
		quotedType: msgType,
		forwarded:  ci.GetIsForwarded(),
	}
	if id != "" && ci.GetRemoteJID() == "" {
		m.quotedSender = ci.GetParticipant()
	}
	return m
}

const viewOnceType = "viewonce"

const undecryptableType = "undecryptable"

func getMessageContent(msg *waE2E.Message, ownSend bool) (msgContent, bool) {
	if msg == nil {
		return msgContent{}, false
	}
	if inner := msg.GetDocumentWithCaptionMessage().GetMessage(); inner != nil {
		msg = inner
	}
	if text := msg.GetConversation(); len(text) > 0 {
		return msgContent{text: text}, true
	}
	if ext := msg.GetExtendedTextMessage(); ext != nil {
		m := fromContext(ext.GetContextInfo())
		m.text = ext.GetText()
		return m, true
	}
	if img := msg.GetImageMessage(); img != nil {
		if img.GetViewOnce() && !ownSend {
			return msgContent{msgType: viewOnceType}, true
		}
		m := fromContext(img.GetContextInfo())
		m.text, m.msgType, m.fileId = img.GetCaption(), "image", encodeFileId("img", img)
		m.fileSize = int64(img.GetFileLength())
		// encodeFileId drops the thumbnail to keep the id small, so take it here.
		m.thumb = img.GetJPEGThumbnail()
		return m, true
	}
	if vid := msg.GetVideoMessage(); vid != nil {
		if vid.GetViewOnce() && !ownSend {
			return msgContent{msgType: viewOnceType}, true
		}
		m := fromContext(vid.GetContextInfo())
		m.text, m.msgType, m.fileId = vid.GetCaption(), "video", encodeFileId("vid", vid)
		m.fileSize = int64(vid.GetFileLength())
		if vid.GetGifPlayback() {
			m.msgType, m.thumb = "gif", vid.GetJPEGThumbnail()
		}
		return m, true
	}
	if ptv := msg.GetPtvMessage(); ptv != nil {
		if ptv.GetViewOnce() && !ownSend {
			return msgContent{msgType: viewOnceType}, true
		}
		m := fromContext(ptv.GetContextInfo())
		m.text, m.msgType, m.fileId = ptv.GetCaption(), "video", encodeFileId("ptv", ptv)
		m.fileSize = int64(ptv.GetFileLength())
		return m, true
	}
	if aud := msg.GetAudioMessage(); aud != nil {
		if aud.GetViewOnce() && !ownSend {
			return msgContent{msgType: viewOnceType}, true
		}
		m := fromContext(aud.GetContextInfo())
		m.msgType, m.fileId = audioType(aud), encodeFileId("aud", aud)
		if m.msgType == "audio" {
			m.text = formatDuration(int(aud.GetSeconds()))
		}
		m.fileSize = int64(aud.GetFileLength())
		return m, true
	}
	if doc := msg.GetDocumentMessage(); doc != nil {
		m := fromContext(doc.GetContextInfo())
		m.text, m.msgType, m.fileId = doc.GetFileName(), "document", encodeFileId("doc", doc)
		m.fileSize = int64(doc.GetFileLength())
		return m, true
	}
	if stk := msg.GetStickerMessage(); stk != nil {
		m := fromContext(stk.GetContextInfo())
		m.msgType, m.fileId = "sticker", encodeFileId("stk", stk)
		return m, true
	}
	if con := msg.GetContactMessage(); con != nil {
		m := fromContext(con.GetContextInfo())
		m.msgType = "contact"
		m.text, m.fileId = contactText(con.GetDisplayName(), con.GetVcard())
		return m, true
	}
	if arr := msg.GetContactsArrayMessage(); arr != nil {
		m := fromContext(arr.GetContextInfo())
		m.msgType = "contact"
		var parts []string
		for _, con := range arr.GetContacts() {
			if t, _ := contactText(con.GetDisplayName(), con.GetVcard()); t != "" {
				parts = append(parts, t)
			}
		}
		m.text = strings.Join(parts, "\n\n")
		return m, true
	}
	if loc := msg.GetLocationMessage(); loc != nil {
		m := fromContext(loc.GetContextInfo())
		m.text, m.msgType = loc.GetName(), "location"
		m.latitude, m.longitude = loc.GetDegreesLatitude(), loc.GetDegreesLongitude()
		return m, true
	}
	if poll := pollCreationOf(msg); poll != nil {
		m := fromContext(poll.GetContextInfo())
		m.msgType, m.text = "poll", poll.GetName()
		for _, o := range poll.GetOptions() {
			m.pollOptions = append(m.pollOptions, o.GetOptionName())
		}
		m.pollMulti = poll.GetSelectableOptionsCount() != 1
		return m, true
	}
	if live := msg.GetLiveLocationMessage(); live != nil {
		m := fromContext(live.GetContextInfo())
		m.msgType = "livelocation"
		return m, true
	}
	if msg.GetEventMessage() != nil {
		return msgContent{msgType: "event"}, true
	}
	if msg.GetGroupInviteMessage() != nil {
		return msgContent{msgType: "groupinvite"}, true
	}
	if msg.GetViewOnceMessage() != nil || msg.GetViewOnceMessageV2() != nil ||
		msg.GetViewOnceMessageV2Extension() != nil {
		if !ownSend {
			return msgContent{msgType: viewOnceType}, true
		}
		for _, w := range []*waE2E.FutureProofMessage{
			msg.GetViewOnceMessage(), msg.GetViewOnceMessageV2(),
			msg.GetViewOnceMessageV2Extension(),
		} {
			if w.GetMessage() != nil {
				return getMessageContent(w.GetMessage(), true)
			}
		}
		return msgContent{msgType: viewOnceType}, true
	}
	if eph := msg.GetEphemeralMessage(); eph != nil {
		return getMessageContent(eph.GetMessage(), ownSend)
	}
	if edited := msg.GetEditedMessage(); edited != nil {
		return getMessageContent(edited.GetMessage(), ownSend)
	}
	if rich := msg.GetRichResponseMessage(); rich != nil {
		if m, ok := richResponseContent(msg, rich); ok {
			return m, true
		}
	}
	if child := msg.GetAssociatedChildMessage().GetMessage(); child != nil {
		return getMessageContent(child, ownSend)
	}
	if hasUnknownContent(msg) {
		return msgContent{msgType: unsupportedType}, true
	}
	return msgContent{}, false
}

const unsupportedType = "unsupported"

var metadataFields = map[protoreflect.Name]bool{
	"senderKeyDistributionMessage": true, "fastRatchetKeySenderKeyDistributionMessage": true,
	"messageContextInfo": true, "protocolMessage": true, "reactionMessage": true,
	"encReactionMessage": true, "pollUpdateMessage": true, "encEventResponseMessage": true,
	"encCommentMessage": true, "keepInChatMessage": true, "pinInChatMessage": true,
	"stickerSyncRmrMessage": true, "secretEncryptedMessage": true, "albumMessage": true,
	"messageHistoryBundle": true, "messageHistoryNotice": true, "groupRootKeyShare": true,
	"rootSecretDistributeMessage": true, "call": true, "callLogMesssage": true, "bcallMessage": true,
	"eventCoverImage": true, "associatedChildMessage": true, "statusAddYours": true,
	"groupStatusMessage": true, "groupStatusMessageV2": true,
}

func hasUnknownContent(msg *waE2E.Message) bool {
	r := msg.ProtoReflect()
	if len(r.GetUnknown()) > 0 {
		return true
	}
	found := false
	r.Range(func(fd protoreflect.FieldDescriptor, _ protoreflect.Value) bool {
		found = !metadataFields[fd.Name()]
		return !found
	})
	return found
}

func richResponseContent(msg *waE2E.Message, rich *waE2E.AIRichResponseMessage) (msgContent, bool) {
	m := fromContext(rich.GetContextInfo())
	m.text = richResponseText(rich.GetUnifiedResponse().GetData())
	var ids []string
	for _, md := range msg.GetMessageContextInfo().GetBotMetadata().GetUnifiedResponseMutation().GetMediaDetailsMetadataList() {
		img := botMediaImage(md.GetHighResMedia())
		if img == nil {
			img = botMediaImage(md.GetPreviewMedia())
		}
		if img != nil {
			ids = append(ids, encodeFileId("img", img))
		}
	}
	if len(ids) > 0 {
		m.msgType, m.fileId, m.extraFileIds = "image", ids[0], ids[1:]
	}
	return m, m.text != "" || m.fileId != ""
}

func liftBotMetadata(m *waE2E.Message) {
	var meta *waAICommon.BotMetadata
	for ; m != nil; m = wrappedMessage(m) {
		own := m.GetMessageContextInfo().GetBotMetadata()
		hasMedia := own.GetUnifiedResponseMutation() != nil
		if m.GetRichResponseMessage() != nil {
			if meta != nil && !hasMedia {
				if m.MessageContextInfo == nil {
					m.MessageContextInfo = new(waE2E.MessageContextInfo)
				}
				m.MessageContextInfo.BotMetadata = meta
			}
			return
		}
		if meta == nil && hasMedia {
			meta = own
		}
	}
}

func wrappedMessage(m *waE2E.Message) *waE2E.Message {
	for _, inner := range []*waE2E.Message{
		m.GetDeviceSentMessage().GetMessage(), m.GetBotForwardedMessage().GetMessage(),
		m.GetBotInvokeMessage().GetMessage(), m.GetEphemeralMessage().GetMessage(),
		m.GetEditedMessage().GetMessage(), m.GetProtocolMessage().GetEditedMessage(),
	} {
		if inner != nil {
			return inner
		}
	}
	return nil
}

func botMediaImage(media *waAICommon.BotMediaMetadata) *waE2E.ImageMessage {
	dec := func(s string) []byte {
		b, _ := base64.StdEncoding.DecodeString(s)
		return b
	}
	key, sha, encSha := dec(media.GetMediaKey()), dec(media.GetFileSHA256()), dec(media.GetFileEncSHA256())
	if media.GetDirectPath() == "" || len(key) != 32 || len(sha) != sha256.Size || len(encSha) != sha256.Size {
		return nil
	}
	return &waE2E.ImageMessage{
		DirectPath:        proto.String(media.GetDirectPath()),
		Mimetype:          proto.String(media.GetMimetype()),
		MediaKey:          key,
		FileSHA256:        sha,
		FileEncSHA256:     encSha,
		MediaKeyTimestamp: proto.Int64(media.GetMediaKeyTimestamp() / 1000),
	}
}

var sandboxImageLink = regexp.MustCompile(`!\[[^\]]*\]\(sandbox:[^)]*\)`)

const maxRichResponseSize = 1 << 20

func richResponseText(data []byte) string {
	if zr, err := gzip.NewReader(bytes.NewReader(data)); err == nil {
		raw, err := io.ReadAll(io.LimitReader(zr, maxRichResponseSize+1))
		if err != nil || len(raw) > maxRichResponseSize {
			return ""
		}
		data = raw
	}
	var outer struct {
		PassthroughPayload struct {
			JarvisEnvelope string `json:"jarvis_envelope"`
		} `json:"passthrough_payload"`
	}
	json.Unmarshal(data, &outer)
	var env struct {
		StreamEventRow struct {
			DisplayText string `json:"display_text"`
		} `json:"stream_event_row"`
	}
	if json.Unmarshal([]byte(outer.PassthroughPayload.JarvisEnvelope), &env) == nil {
		if text := strings.TrimSpace(sandboxImageLink.ReplaceAllString(env.StreamEventRow.DisplayText, "")); text != "" {
			return text
		}
	}
	var sections richresponse.RichResponse
	if json.Unmarshal(data, &sections) != nil {
		return ""
	}
	var parts []string
	for _, s := range sections.Sections {
		if s.Model == nil {
			continue
		}
		for _, p := range s.Model.GetPrimitives() {
			if t := primitiveText(p); t != "" {
				parts = append(parts, t)
			}
		}
	}
	return strings.Join(parts, "\n")
}

func primitiveText(p richresponse.Primitive) (text string) {
	if p == nil {
		return ""
	}
	defer func() {
		if recover() != nil {
			text = ""
		}
	}()
	return strings.TrimSpace(p.String())
}

func strFromJid(jid types.JID) string {
	return jid.User + "@" + jid.Server
}

func phoneFromUserId(userId string) string {
	phone := ""
	if strings.HasSuffix(userId, "@"+types.DefaultUserServer) {
		phone = strings.TrimSuffix(userId, "@"+types.DefaultUserServer)
	}
	return phone
}

func isStatusBroadcast(jid types.JID) bool {
	return jid.Server == types.BroadcastServer && jid.User == "status"
}

func getChatId(client *whatsmeow.Client, chatJid *types.JID, senderJid *types.JID) string {
	if chatJid == nil {
		return ""
	} else if isStatusBroadcast(*chatJid) {
		return strFromJid(*chatJid)
	} else if chatJid.Server == types.BroadcastServer {
		if senderJid != nil {
			userId := getUserId(client, nil, senderJid)
			if client.Store.ID != nil && userId == strFromJid(*client.Store.ID) {
				return strFromJid(*chatJid)
			}
			return userId
		}
	} else if chatJid.Server == types.HiddenUserServer {
		ctx := context.TODO()
		if pChatJid, _ := client.Store.LIDs.GetPNForLID(ctx, *chatJid); !pChatJid.IsEmpty() {
			return strFromJid(pChatJid)
		}
	}
	return strFromJid(*chatJid)
}

func getUserId(client *whatsmeow.Client, chatJid *types.JID, userJid *types.JID) string {
	if userJid == nil {
		return ""
	} else if chatJid != nil && chatJid.Server == types.GroupServer {
		return strFromJid(*userJid)
	} else if userJid.Server == types.HiddenUserServer {
		ctx := context.TODO()
		if pUserJid, _ := client.Store.LIDs.GetPNForLID(ctx, *userJid); !pUserJid.IsEmpty() {
			return strFromJid(pUserJid)
		}
	}
	return strFromJid(*userJid)
}

func parseWebMessageInfo(selfJid types.JID, chatJid types.JID, webMsg *waWeb.WebMessageInfo) *types.MessageInfo {
	info := types.MessageInfo{
		MessageSource: types.MessageSource{
			Chat:     chatJid,
			IsFromMe: webMsg.GetKey().GetFromMe(),
			IsGroup:  chatJid.Server == types.GroupServer,
		},
		ID:        webMsg.GetKey().GetID(),
		PushName:  webMsg.GetPushName(),
		Timestamp: time.Unix(int64(webMsg.GetMessageTimestamp()), 0),
	}
	if info.IsFromMe {
		info.Sender = selfJid
	} else if webMsg.GetParticipant() != "" {
		info.Sender, _ = types.ParseJID(webMsg.GetParticipant())
	} else if webMsg.GetKey().GetParticipant() != "" {
		info.Sender, _ = types.ParseJID(webMsg.GetKey().GetParticipant())
	} else {
		info.Sender = chatJid
	}
	if info.Sender.IsEmpty() {
		return nil
	}
	return &info
}

func sendStickerMessage(connId int, chatId string, msgId string, filePath string, width int, height int, animated bool, quotedId string, quotedText string, quotedSender string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	return sendMedia(c, chatId, msgId, filePath, "sticker", whatsmeow.MediaImage,
		func(uploaded whatsmeow.UploadResponse) (*waE2E.Message, string) {
			sticker := &waE2E.StickerMessage{
				URL:           proto.String(uploaded.URL),
				DirectPath:    proto.String(uploaded.DirectPath),
				MediaKey:      uploaded.MediaKey,
				Mimetype:      proto.String("image/webp"),
				FileEncSHA256: uploaded.FileEncSHA256,
				FileSHA256:    uploaded.FileSHA256,
				FileLength:    proto.Uint64(uploaded.FileLength),
				Width:         proto.Uint32(uint32(width)),
				Height:        proto.Uint32(uint32(height)),
				IsAnimated:    proto.Bool(animated),
				ContextInfo:   buildQuoteContext(quotedId, quotedText, quotedSender),
			}
			return &waE2E.Message{StickerMessage: sticker}, ".webp"
		})
}
