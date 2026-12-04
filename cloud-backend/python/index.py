# -*- coding: utf-8 -*-
"""
Huawei Cloud FunctionGraph Python 3.10 / 3.12 zero-dependency entrypoint.
All heavy inference runs in native C++17 (libcyime_cloud.so) + ONNX Runtime C API:
- Hanzhang Tongbian: pure C++17 AVX2 Q8_0 GPT-2 + KV Cache (~28 MB RAM)
- Zhiyi: native C++17 BPE + libonnxruntime.so (~85 MB RAM, lazy-loaded)
"""

import ctypes
import json
import os

_BASE = os.path.dirname(os.path.abspath(__file__))
_LIB_PATH = os.path.join(_BASE, "libcyime_cloud.so")

_lib = ctypes.CDLL(_LIB_PATH)
_lib.cyime_cloud_init.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_char_p, ctypes.c_int]
_lib.cyime_cloud_init.restype = ctypes.c_int
_lib.cyime_cloud_handle.argtypes = [ctypes.c_char_p]
_lib.cyime_cloud_handle.restype = ctypes.c_void_p
_lib.cyime_cloud_free.argtypes = [ctypes.c_void_p]
_lib.cyime_cloud_free.restype = None

_TONGBIAN = os.environ.get(
    "TONGBIAN_MODEL",
    os.path.join(_BASE, "models", "hanzhang-tongbian-small.qjm"),
)
def _default_zhiyi_dir():
    for name in ("zhiyi-onnx", "zhiyi-feather-onnx"):
        p = os.path.join(_BASE, "models", name)
        if os.path.isdir(p):
            return p
    return os.path.join(_BASE, "models", "zhiyi-onnx")


_ZHIYI_DIR = os.environ.get("ZHIYI_DIR", _default_zhiyi_dir())
_ORT_LIB = os.environ.get(
    "ORT_LIB",
    os.path.join(_BASE, "libonnxruntime.so"),
)
_THREADS = int(os.environ.get("THREADS", "0"))

_lib.cyime_cloud_init(
    _TONGBIAN.encode("utf-8"),
    _ZHIYI_DIR.encode("utf-8"),
    _ORT_LIB.encode("utf-8"),
    _THREADS,
)


def handler(event, context):
    if isinstance(event, (bytes, bytearray)):
        payload = event
    elif isinstance(event, str):
        payload = event.encode("utf-8")
    elif isinstance(event, dict):
        # Support Huawei Cloud FunctionGraph TIMER keepalive trigger
        if event.get("trigger_type") == "TIMER":
            ue = event.get("user_event")
            if isinstance(ue, str) and ue.strip().startswith("{"):
                payload = ue.encode("utf-8")
            else:
                payload = b'{"op":"warmup","mode":"both"}'
        # Support both direct InvokeFunction event JSON and HTTP trigger body
        elif "body" in event and isinstance(event["body"], str):
            payload = event["body"].encode("utf-8")
        else:
            payload = json.dumps(event, ensure_ascii=False).encode("utf-8")
    else:
        payload = b"{}"

    ptr = _lib.cyime_cloud_handle(payload)
    if not ptr:
        return {"ok": False, "error": "null response"}
    try:
        raw = ctypes.string_at(ptr).decode("utf-8")
    finally:
        _lib.cyime_cloud_free(ptr)
    return json.loads(raw)
