package main

/*
#cgo CFLAGS: -I../src
#cgo LDFLAGS: -L${SRCDIR}/.. -lcyime_cloud -Wl,-rpath,$ORIGIN
#include <stdlib.h>
#include "cyime_cloud.h"
*/
import "C"

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strconv"
	"unsafe"

	"huaweicloud.com/go-runtime/go-api/context"
	"huaweicloud.com/go-runtime/pkg/runtime"
)

func init() {
	exe, _ := os.Executable()
	base := filepath.Dir(exe)
	tb := envOr("TONGBIAN_MODEL", filepath.Join(base, "models", "hanzhang-tongbian-small.qjm"))
	zy := envOr("ZHIYI_DIR", filepath.Join(base, "models", "zhiyi-feather-onnx"))
	ort := envOr("ORT_LIB", filepath.Join(base, "libonnxruntime.so"))
	threads, _ := strconv.Atoi(envOr("THREADS", "0"))

	cTb, cZy, cOrt := C.CString(tb), C.CString(zy), C.CString(ort)
	defer C.free(unsafe.Pointer(cTb))
	defer C.free(unsafe.Pointer(cZy))
	defer C.free(unsafe.Pointer(cOrt))
	C.cyime_cloud_init(cTb, cZy, cOrt, C.int(threads))
}

func envOr(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func Handler(payload []byte, _ context.RuntimeContext) (interface{}, error) {
	cReq := C.CString(string(payload))
	defer C.free(unsafe.Pointer(cReq))
	cResp := C.cyime_cloud_handle(cReq)
	if cResp == nil {
		return map[string]interface{}{"ok": false, "error": "null response"}, nil
	}
	defer C.cyime_cloud_free(cResp)
	var out map[string]interface{}
	if err := json.Unmarshal([]byte(C.GoString(cResp)), &out); err != nil {
		return map[string]interface{}{"ok": false, "error": err.Error()}, nil
	}
	return out, nil
}

func main() {
	runtime.Register(Handler)
}
