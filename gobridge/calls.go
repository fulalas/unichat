package wmbridge

import (
	"context"
	"encoding/binary"
	"fmt"
	"strings"
	"sync"
	"time"

	"github.com/purpshell/meowcaller"
	"github.com/rs/zerolog"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/types"
)

const (
	callMicBacklog     = 3
	callSpeakerBacklog = 8
	callNoAnswer       = 60 * time.Second
)

type liveCall struct {
	call    *meowcaller.Call
	chatId  string
	mu      sync.Mutex
	mic     []float32
	speaker chan []byte
	ended   chan struct{}
	endOnce sync.Once
}

func (lc *liveCall) ReadFrame() ([]float32, error) {
	lc.mu.Lock()
	defer lc.mu.Unlock()
	if len(lc.mic) < meowcaller.FrameSamples {
		return nil, nil
	}
	frame := append([]float32(nil), lc.mic[:meowcaller.FrameSamples]...)
	lc.mic = lc.mic[meowcaller.FrameSamples:]
	return frame, nil
}

func (lc *liveCall) Close() error { return nil }

func (lc *liveCall) WriteFrame(frame []float32) error {
	out := make([]byte, len(frame)*2)
	for i, s := range frame {
		v := s * 32768
		if v > 32767 {
			v = 32767
		} else if v < -32768 {
			v = -32768
		}
		binary.LittleEndian.PutUint16(out[i*2:], uint16(int16(v)))
	}
	for {
		select {
		case lc.speaker <- out:
			return nil
		default:
		}
		select {
		case <-lc.speaker:
		default:
		}
	}
}

type callSet struct {
	client *meowcaller.Client
	mu     sync.Mutex
	calls  map[string]*liveCall
}

type callLogWriter struct{ c *conn }

func (w callLogWriter) Write(p []byte) (int, error) {
	w.c.log(LogInfo, "calls: "+strings.TrimSpace(string(p)))
	return len(p), nil
}

func installCalls(c *conn, wa *whatsmeow.Client) {
	logger := zerolog.New(callLogWriter{c}).Level(zerolog.InfoLevel)
	mc := meowcaller.NewClient(wa, meowcaller.WithLogger(logger))
	if err := mc.HookError(); err != nil {
		c.log(LogWarning, fmt.Sprintf("calls unavailable: %v", err))
	}
	set := &callSet{client: mc, calls: map[string]*liveCall{}}
	mc.OnIncomingCall(func(call *meowcaller.Call) {
		lc := set.track(c, call, reactionUserId(c, call.Peer().ToNonAD()))
		reason := ""
		if call.IsVideo() {
			reason = "video"
		}
		c.listener.OnCall(call.ID(), lc.chatId, "incoming", reason)
	})
	c.calls.Store(set)
}

func liveCallOf(connId int, callId string) *liveCall {
	c := getConn(connId)
	if c == nil {
		return nil
	}
	set := c.calls.Load()
	if set == nil {
		return nil
	}
	return set.get(callId)
}

func (s *callSet) get(callId string) *liveCall {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.calls[callId]
}

func (s *callSet) track(c *conn, call *meowcaller.Call, chatId string) *liveCall {
	lc := &liveCall{
		call:    call,
		chatId:  chatId,
		speaker: make(chan []byte, callSpeakerBacklog),
		ended:   make(chan struct{}),
	}
	id := call.ID()
	s.mu.Lock()
	s.calls[id] = lc
	s.mu.Unlock()
	call.OnStateChange(func(p meowcaller.CallPhase) {
		switch p {
		case meowcaller.CallPhaseConnecting:
			c.listener.OnCall(id, lc.chatId, "connecting", "")
		case meowcaller.CallPhaseActive:
			c.listener.OnCall(id, lc.chatId, "active", "")
		}
	})
	call.OnEnd(func(reason string) {
		lc.endOnce.Do(func() { close(lc.ended) })
		s.mu.Lock()
		delete(s.calls, id)
		s.mu.Unlock()
		c.listener.OnCall(id, lc.chatId, "ended", reason)
	})
	call.Play(lc)
	call.Receive(lc)
	return lc
}

func CallStart(connId int, chatId string) string {
	c := getConn(connId)
	if c == nil {
		return ""
	}
	set := c.calls.Load()
	if set == nil {
		return ""
	}
	jid, err := types.ParseJID(chatId)
	if err != nil || (jid.Server != types.DefaultUserServer && jid.Server != types.HiddenUserServer) {
		return ""
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	call, err := set.client.Call(ctx, jid.ToNonAD().String())
	if err != nil {
		c.log(LogWarning, fmt.Sprintf("place call failed: %v", err))
		return ""
	}
	lc := set.track(c, call, chatId)
	go func() {
		select {
		case <-lc.ended:
		case <-time.After(callNoAnswer):
			if call.State() == meowcaller.CallPhaseCalling {
				_ = call.Hangup()
			}
		}
	}()
	return call.ID()
}

func CallAnswer(connId int, callId string) bool {
	lc := liveCallOf(connId, callId)
	if lc == nil {
		return false
	}
	if err := lc.call.Answer(); err != nil {
		if c := getConn(connId); c != nil {
			c.log(LogWarning, fmt.Sprintf("answer call failed: %v", err))
		}
		return false
	}
	return true
}

func CallReject(connId int, callId string) {
	if lc := liveCallOf(connId, callId); lc != nil {
		_ = lc.call.Reject()
	}
}

func CallHangup(connId int, callId string) {
	if lc := liveCallOf(connId, callId); lc != nil {
		_ = lc.call.Hangup()
	}
}

func CallSetMuted(connId int, callId string, muted bool) {
	if lc := liveCallOf(connId, callId); lc != nil {
		_ = lc.call.SetMuted(muted)
	}
}

func CallWriteAudio(connId int, callId string, pcm []byte) {
	lc := liveCallOf(connId, callId)
	if lc == nil {
		return
	}
	lc.mu.Lock()
	for i := 0; i+1 < len(pcm); i += 2 {
		lc.mic = append(lc.mic, float32(int16(binary.LittleEndian.Uint16(pcm[i:])))/32768)
	}
	if over := len(lc.mic) - callMicBacklog*meowcaller.FrameSamples; over > 0 {
		lc.mic = lc.mic[over:]
	}
	lc.mu.Unlock()
}

func CallReadAudio(connId int, callId string, timeoutMs int) []byte {
	lc := liveCallOf(connId, callId)
	if lc == nil {
		return nil
	}
	select {
	case b := <-lc.speaker:
		return b
	case <-lc.ended:
		return nil
	case <-time.After(time.Duration(timeoutMs) * time.Millisecond):
		return nil
	}
}
