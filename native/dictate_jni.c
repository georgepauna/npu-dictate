// The app's bridge to whisper.cpp. Plain C: no C++ runtime needed.
#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <android/log.h>
#include "ggml.h"
#include "whisper.h"

// whisper.cpp's messages, kept so the app can show them (which processor is used, timings, errors).
static pthread_mutex_t log_lock = PTHREAD_MUTEX_INITIALIZER;
static char log_text[24000];
static size_t log_len;

static void on_log(enum ggml_log_level level, const char *text, void *user) {
    (void) level; (void) user;
    if (!text) return;
    __android_log_write(ANDROID_LOG_INFO, "dictate", text);
    size_t n = strlen(text);
    pthread_mutex_lock(&log_lock);
    if (n >= sizeof log_text / 2) { text += n - sizeof log_text / 2 + 1; n = sizeof log_text / 2 - 1; }
    if (log_len + n >= sizeof log_text) {              // full: keep the newer half
        size_t drop = log_len / 2 + n;
        if (drop > log_len) drop = log_len;
        memmove(log_text, log_text + drop, log_len - drop);
        log_len -= drop;
    }
    memcpy(log_text + log_len, text, n);
    log_len += n;
    pthread_mutex_unlock(&log_lock);
}

static jbyteArray bytes(JNIEnv *env, const char *s, size_t n) {
    jbyteArray a = (*env)->NewByteArray(env, (jsize) n);
    if (a) (*env)->SetByteArrayRegion(env, a, 0, (jsize) n, (const jbyte *) s);
    return a;
}

JNIEXPORT jbyteArray JNICALL Java_io_github_georgepauna_dictate_Engine_nLog(JNIEnv *env, jclass c) {
    (void) c;
    pthread_mutex_lock(&log_lock);
    jbyteArray a = bytes(env, log_text, log_len);
    pthread_mutex_unlock(&log_lock);
    return a;
}

JNIEXPORT void JNICALL Java_io_github_georgepauna_dictate_Engine_nLogClear(JNIEnv *env, jclass c) {
    (void) env; (void) c;
    pthread_mutex_lock(&log_lock);
    log_len = 0;
    pthread_mutex_unlock(&log_lock);
}

JNIEXPORT jlong JNICALL Java_io_github_georgepauna_dictate_Engine_nInit(JNIEnv *env, jclass c, jstring jpath, jboolean npu) {
    (void) c;
    whisper_log_set(on_log, NULL);
    ggml_log_set(on_log, NULL);
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    struct whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = npu;            // the NPU registers as ggml's accelerator device
    cp.flash_attn = false;       // not supported by the NPU backend
    struct whisper_context *ctx = whisper_init_from_file_with_params(path, cp);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return (jlong) (intptr_t) ctx;
}

JNIEXPORT void JNICALL Java_io_github_georgepauna_dictate_Engine_nFree(JNIEnv *env, jclass c, jlong h) {
    (void) env; (void) c;
    if (h) whisper_free((struct whisper_context *) (intptr_t) h);
}

// Ends the text once it is longer than the speech can possibly hold: a recogniser that has started repeating itself would
// otherwise go on to its limit (some 220 word pieces), several times over.
static void limit_length(struct whisper_context *ctx, struct whisper_state *state, const whisper_token_data *tokens, int n_tokens,
        float *logits, void *user) {
    (void) state; (void) tokens;
    if (n_tokens < *(const int *) user) return;
    int n = whisper_n_vocab(ctx), eot = whisper_token_eot(ctx);
    for (int i = 0; i < n; i++) if (i != eot) logits[i] = -INFINITY;
}

// Returns the text as UTF-8 bytes, or null when recognition failed.
JNIEXPORT jbyteArray JNICALL Java_io_github_georgepauna_dictate_Engine_nRun(JNIEnv *env, jclass c, jlong h, jfloatArray jpcm,
        jstring jlang, jstring jprompt, jint threads, jint audio_ctx, jint beam, jint max_tokens) {
    (void) c;
    struct whisper_context *ctx = (struct whisper_context *) (intptr_t) h;
    if (!ctx) return NULL;
    jsize n = (*env)->GetArrayLength(env, jpcm);
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jpcm, NULL);
    const char *lang = (*env)->GetStringUTFChars(env, jlang, NULL);
    const char *prompt = jprompt ? (*env)->GetStringUTFChars(env, jprompt, NULL) : NULL;

    struct whisper_full_params p = whisper_full_default_params(beam > 1 ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
    if (beam > 1) p.beam_search.beam_size = beam;
    p.print_realtime = p.print_progress = p.print_timestamps = p.print_special = false;
    p.no_timestamps = true;
    p.no_context = true;
    p.translate = false;
    p.suppress_nst = true;
    p.language = lang;
    p.initial_prompt = prompt;    // what was said just before: keeps spelling and capitals consistent across stretches
    p.n_threads = threads;
    p.audio_ctx = audio_ctx;
    p.temperature_inc = 0.4f;     // at most two retries when a result looks wrong
    p.logits_filter_callback = limit_length;
    p.logits_filter_callback_user_data = &max_tokens;

    int rc = whisper_full(ctx, p, pcm, n);
    (*env)->ReleaseStringUTFChars(env, jlang, lang);
    if (prompt) (*env)->ReleaseStringUTFChars(env, jprompt, prompt);
    (*env)->ReleaseFloatArrayElements(env, jpcm, pcm, JNI_ABORT);
    whisper_print_timings(ctx);
    whisper_reset_timings(ctx);
    if (rc != 0) return NULL;

    char out[8192];
    size_t len = 0;
    int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; i++) {
        const char *t = whisper_full_get_segment_text(ctx, i);
        size_t m = t ? strlen(t) : 0;
        if (len + m >= sizeof out) break;
        memcpy(out + len, t, m);
        len += m;
    }
    return bytes(env, out, len);
}
