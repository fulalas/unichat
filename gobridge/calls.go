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

	"unichat/gobridge/aec"
)

const CallFrameBytes = callAecFrame * 2

const (
	callMicBacklog = 3
	callFarBacklog = 8
	callNoAnswer   = 60 * time.Second
	callAecFrame   = 320
	callAecTail    = 8000
)

type liveCall struct {
	call    *meowcaller.Call
	chatId  string
	mu      sync.Mutex
	mic     []float32
	far     []int16
	ended   chan struct{}
	endOnce sync.Once

	aecMu    sync.Mutex
	aec      *aec.Canceller
	nearBuf  [callAecFrame]int16
	farBuf   [callAecFrame]int16
	cleanBuf [callAecFrame]int16
	outBuf   [CallFrameBytes]byte
}

func dropFront[T any](q []T, n int) []T {
	return q[:copy(q, q[n:])]
}

func (lc *liveCall) ReadFrame() ([]float32, error) {
	lc.mu.Lock()
	defer lc.mu.Unlock()
	if len(lc.mic) < meowcaller.FrameSamples {
		return nil, nil
	}
	frame := append([]float32(nil), lc.mic[:meowcaller.FrameSamples]...)
	lc.mic = dropFront(lc.mic, meowcaller.FrameSamples)
	return frame, nil
}

func (lc *liveCall) Close() error { return nil }

func (lc *liveCall) WriteFrame(frame []float32) error {
	lc.mu.Lock()
	defer lc.mu.Unlock()
	for _, s := range frame {
		v := s * 32768
		if v > 32767 {
			v = 32767
		} else if v < -32768 {
			v = -32768
		}
		lc.far = append(lc.far, int16(v))
	}
	if over := len(lc.far) - callFarBacklog*meowcaller.FrameSamples; over > 0 {
		lc.far = dropFront(lc.far, over)
	}
	return nil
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
		if _, group := call.GroupState(); group {
			reason = "group"
		} else if call.IsVideo() {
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
		call:   call,
		chatId: chatId,
		aec:    aec.New(callAecFrame, callAecTail, meowcaller.SampleRate),
		ended:  make(chan struct{}),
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
		lc.aecMu.Lock()
		if lc.aec != nil {
			lc.aec.Close()
			lc.aec = nil
		}
		lc.aecMu.Unlock()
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

func CallExchangeAudio(connId int, callId string, pcm []byte) []byte {
	lc := liveCallOf(connId, callId)
	if lc == nil || len(pcm) != CallFrameBytes {
		return nil
	}
	lc.aecMu.Lock()
	defer lc.aecMu.Unlock()
	near, far, clean := lc.nearBuf[:], lc.farBuf[:], lc.cleanBuf[:]
	for i := range near {
		near[i] = int16(binary.LittleEndian.Uint16(pcm[i*2:]))
	}
	clear(far)
	lc.mu.Lock()
	lc.far = dropFront(lc.far, copy(far, lc.far))
	lc.mu.Unlock()
	if lc.aec != nil {
		lc.aec.Process(near, far, clean)
		near = clean
	}
	lc.mu.Lock()
	for _, v := range near {
		lc.mic = append(lc.mic, float32(v)/32768)
	}
	if over := len(lc.mic) - callMicBacklog*meowcaller.FrameSamples; over > 0 {
		lc.mic = dropFront(lc.mic, over)
	}
	lc.mu.Unlock()
	for i, v := range far {
		binary.LittleEndian.PutUint16(lc.outBuf[i*2:], uint16(v))
	}
	return lc.outBuf[:]
}
