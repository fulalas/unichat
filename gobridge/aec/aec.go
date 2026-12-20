package aec

/*
#cgo CFLAGS: -I${SRCDIR} -I${SRCDIR}/../ext/speexdsp/include -I${SRCDIR}/../ext/speexdsp/libspeexdsp
#cgo CFLAGS: -DFLOATING_POINT -DUSE_SMALLFT -DEXPORT= -O2 -w
#cgo LDFLAGS: -lm
#include <speex/speex_echo.h>
#include <speex/speex_preprocess.h>

static void aec_setup(SpeexEchoState *echo, SpeexPreprocessState *pre, int rate) {
	spx_int32_t v = rate;
	speex_echo_ctl(echo, SPEEX_ECHO_SET_SAMPLING_RATE, &v);
	speex_preprocess_ctl(pre, SPEEX_PREPROCESS_SET_ECHO_STATE, echo);
	v = -15;
	speex_preprocess_ctl(pre, SPEEX_PREPROCESS_SET_NOISE_SUPPRESS, &v);
	v = -45;
	speex_preprocess_ctl(pre, SPEEX_PREPROCESS_SET_ECHO_SUPPRESS, &v);
	v = -20;
	speex_preprocess_ctl(pre, SPEEX_PREPROCESS_SET_ECHO_SUPPRESS_ACTIVE, &v);
}
*/
import "C"

import "unsafe"

type Canceller struct {
	echo *C.SpeexEchoState
	pre  *C.SpeexPreprocessState
}

func New(frame, tail, rate int) *Canceller {
	c := &Canceller{
		echo: C.speex_echo_state_init(C.int(frame), C.int(tail)),
		pre:  C.speex_preprocess_state_init(C.int(frame), C.int(rate)),
	}
	C.aec_setup(c.echo, c.pre, C.int(rate))
	return c
}

func (c *Canceller) Process(mic, far, out []int16) {
	C.speex_echo_cancellation(c.echo,
		(*C.spx_int16_t)(unsafe.Pointer(&mic[0])),
		(*C.spx_int16_t)(unsafe.Pointer(&far[0])),
		(*C.spx_int16_t)(unsafe.Pointer(&out[0])))
	C.speex_preprocess_run(c.pre, (*C.spx_int16_t)(unsafe.Pointer(&out[0])))
}

func (c *Canceller) Close() {
	C.speex_preprocess_state_destroy(c.pre)
	C.speex_echo_state_destroy(c.echo)
}
