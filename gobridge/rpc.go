package wmbridge

import (
	"encoding/json"
	"strconv"
	"strings"
)

type rpcError struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

func (e *rpcError) Error() string { return e.Code + ": " + e.Message }

func fail(code, message string) error { return &rpcError{Code: code, Message: message} }

var errFailed = fail("failed", "")

type rpcHandler func(connId int, params json.RawMessage) (any, error)

func method[T any](f func(connId int, p T) (any, error)) rpcHandler {
	return func(connId int, params json.RawMessage) (any, error) {
		var p T
		if len(params) > 0 && string(params) != "null" {
			if err := json.Unmarshal(params, &p); err != nil {
				return nil, fail("bad_request", err.Error())
			}
		}
		return f(connId, p)
	}
}

type none struct{}

var done = struct{}{}

func okIf(ok bool) (any, error) {
	if ok {
		return done, nil
	}
	return nil, errFailed
}

func idOr(id string, err error) (any, error) {
	if id == "" {
		return nil, err
	}
	return obj{"message_id": id}, nil
}

func Call(service string, request string) string {
	var req struct {
		ID     int64           `json:"id"`
		Method string          `json:"method"`
		Params json.RawMessage `json:"params"`
	}
	if err := json.Unmarshal([]byte(request), &req); err != nil {
		return rpcReply(0, nil, fail("bad_request", err.Error()))
	}
	table, connId := sgMethods, 0
	if rest, ok := strings.CutPrefix(service, "whatsapp:"); ok {
		table = waMethods
		connId, _ = strconv.Atoi(rest)
	}
	h, ok := table[req.Method]
	if !ok {
		return rpcReply(req.ID, nil, fail("unsupported", "unknown method "+req.Method))
	}
	result, err := h(connId, req.Params)
	return rpcReply(req.ID, result, err)
}

func rpcReply(id int64, result any, err error) string {
	out := obj{"id": id}
	if err != nil {
		e, ok := err.(*rpcError)
		if !ok {
			e = &rpcError{Code: "failed", Message: err.Error()}
		}
		out["error"] = e
	} else {
		out["result"] = result
	}
	b, merr := json.Marshal(out)
	if merr != nil {
		b, _ = json.Marshal(obj{"id": id, "error": rpcError{Code: "failed", Message: merr.Error()}})
	}
	return string(b)
}

type msgRef struct {
	MessageID string `json:"message_id"`
	SenderID  string `json:"sender_id"`
	Outgoing  bool   `json:"outgoing"`
	Timestamp int64  `json:"timestamp"`
}

type quoteParam struct {
	ID       string `json:"id"`
	Text     string `json:"text"`
	SenderID string `json:"sender_id"`
}

type pollParam struct {
	Question string   `json:"question"`
	Options  []string `json:"options"`
	Multiple bool     `json:"multiple"`
}

type sendParams struct {
	ChatID        string       `json:"chat_id"`
	MessageID     string       `json:"message_id"`
	Text          string       `json:"text"`
	Styles        string       `json:"styles"`
	Mentions      []string     `json:"mentions"`
	Quote         *quoteParam  `json:"quote"`
	FilePath      string       `json:"file_path"`
	FileKind      string       `json:"file_kind"`
	FileName      string       `json:"file_name"`
	Mime          string       `json:"mime"`
	DurationS     int          `json:"duration_s"`
	Waveform      []byte       `json:"waveform"`
	Width         int          `json:"width"`
	Height        int          `json:"height"`
	LinkPreview   *previewData `json:"link_preview"`
	ViewOnce      bool         `json:"view_once"`
	Animated      bool         `json:"animated"`
	ContactName   string       `json:"contact_name"`
	ContactPhones []string     `json:"contact_phones"`
	Vcard         string       `json:"vcard"`
	Latitude      float64      `json:"latitude"`
	Longitude     float64      `json:"longitude"`
	Poll          *pollParam   `json:"poll"`
}

func (q *quoteParam) parts() (id, text, sender string) {
	if q == nil {
		return "", "", ""
	}
	return q.ID, q.Text, q.SenderID
}

func chatResult(id, failed string) (any, error) {
	switch id {
	case failed:
		return nil, errFailed
	case "":
		return nil, nil
	default:
		return obj{"chat_id": id}, nil
	}
}

type chatParam struct {
	ChatID string `json:"chat_id"`
}

type chatMsgParam struct {
	ChatID    string `json:"chat_id"`
	MessageID string `json:"message_id"`
	SenderID  string `json:"sender_id"`
	Outgoing  bool   `json:"outgoing"`
}

type refsParam struct {
	ChatID      string   `json:"chat_id"`
	Messages    []msgRef `json:"messages"`
	DeleteMedia bool     `json:"delete_media"`
}

func (p refsParam) newest() msgRef {
	if len(p.Messages) == 0 {
		return msgRef{}
	}
	return p.Messages[0]
}

type flagParam struct {
	ChatID   string `json:"chat_id"`
	Muted    bool   `json:"muted"`
	Pinned   bool   `json:"pinned"`
	Archived bool   `json:"archived"`
	Enabled  bool   `json:"enabled"`
	Flag     string `json:"flag"`
	Last     msgRef `json:"last"`
}

type textParam struct {
	ChatID       string `json:"chat_id"`
	UserID       string `json:"user_id"`
	Name         string `json:"name"`
	About        string `json:"about"`
	Description  string `json:"description"`
	Phone        string `json:"phone"`
	Link         string `json:"link"`
	Path         string `json:"path"`
	Setting      string `json:"setting"`
	Level        string `json:"level"`
	Code         string `json:"code"`
	Token        string `json:"token"`
	Pin          string `json:"pin"`
	Voice        bool   `json:"voice"`
	Reset        bool   `json:"reset"`
	Enabled      bool   `json:"enabled"`
	Full         bool   `json:"full"`
	Cached       bool   `json:"cached"`
	Discoverable bool   `json:"discoverable"`
}

type membersParam struct {
	ChatID  string   `json:"chat_id"`
	Name    string   `json:"name"`
	UserIDs []string `json:"user_ids"`
	Change  string   `json:"change"`
}

type editParams struct {
	ChatID      string       `json:"chat_id"`
	MessageID   string       `json:"message_id"`
	Text        string       `json:"text"`
	Styles      string       `json:"styles"`
	Mentions    []string     `json:"mentions"`
	Handle      string       `json:"handle"`
	Handles     []string     `json:"handles"`
	Timestamp   int64        `json:"timestamp"`
	Quote       *quoteParam  `json:"quote"`
	LinkPreview *previewData `json:"link_preview"`
}

type reactParams struct {
	ChatID    string `json:"chat_id"`
	MessageID string `json:"message_id"`
	SenderID  string `json:"sender_id"`
	Outgoing  bool   `json:"outgoing"`
	Emoji     string `json:"emoji"`
	ServerID  int64  `json:"server_id"`
}

type voteParams struct {
	ChatID    string   `json:"chat_id"`
	MessageID string   `json:"message_id"`
	SenderID  string   `json:"sender_id"`
	Outgoing  bool     `json:"outgoing"`
	Options   []string `json:"options"`
	Choices   []int    `json:"choices"`
	Stamp     int64    `json:"stamp"`
}

type downloadParams struct {
	ChatID    string `json:"chat_id"`
	MessageID string `json:"message_id"`
	Media     struct {
		Handle string `json:"handle"`
	} `json:"media"`
	SenderID string `json:"sender_id"`
	Outgoing bool   `json:"outgoing"`
}

type historyParams struct {
	ChatID         string `json:"chat_id"`
	BeforeID       string `json:"before_id"`
	BeforeTS       int64  `json:"before_ts"`
	BeforeOutgoing bool   `json:"before_outgoing"`
	Limit          int    `json:"limit"`
	ForExport      bool   `json:"for_export"`
	Before         int64  `json:"before"`
}

type forwardParams struct {
	ChatID    string `json:"chat_id"`
	MessageID string `json:"message_id"`
	Contents  []struct {
		Text  string `json:"text"`
		Media struct {
			Handle    string `json:"handle"`
			LocalPath string `json:"local_path"`
		} `json:"media"`
	} `json:"contents"`
}

type mediaParam struct {
	Handle string `json:"handle"`
}

type presenceParams struct {
	ChatID  string   `json:"chat_id"`
	State   string   `json:"state"`
	Online  bool     `json:"online"`
	ChatIDs []string `json:"chat_ids"`
}

func orFailed[T any](v *T) (any, error) {
	if v == nil {
		return nil, errFailed
	}
	return v, nil
}

func strResult(key, value string) (any, error) {
	if value == "" {
		return nil, errFailed
	}
	return obj{key: value}, nil
}
