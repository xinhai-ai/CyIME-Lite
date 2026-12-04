#pragma once

#if defined(__GNUC__) || defined(__clang__)
#define CYIME_CLOUD_API __attribute__((visibility("default")))
#else
#define CYIME_CLOUD_API
#endif

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Initialize paths for the cloud inference engine (lazy: models are not loaded
 * until first warmup or inference request matching their mode).
 *
 * @param tongbian_qjm_path  Path to hanzhang-tongbian-small.qjm (nullable/empty if unused)
 * @param zhiyi_dir          Directory containing laya.int8g.onnx, tokenizer.json, unified_vocab.json
 * @param ort_lib_path       Path to libonnxruntime.so (nullable/empty -> auto-search beside zhiyi_dir/so)
 * @param threads            CPU worker thread count (<= 0 -> auto)
 * @return 0 on success
 */
CYIME_CLOUD_API int cyime_cloud_init(
    const char* tongbian_qjm_path,
    const char* zhiyi_dir,
    const char* ort_lib_path,
    int threads);

/**
 * Handle a single JSON request and return a newly allocated UTF-8 JSON response string.
 * Caller MUST free the returned string with cyime_cloud_free().
 */
CYIME_CLOUD_API char* cyime_cloud_handle(const char* request_json);

/** Free a string returned by cyime_cloud_handle(). */
CYIME_CLOUD_API void cyime_cloud_free(char* ptr);

#ifdef __cplusplus
}
#endif
