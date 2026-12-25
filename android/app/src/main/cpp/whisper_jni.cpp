#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <fstream>
#include <sstream>
#include <cstdint>
#include <algorithm>
#include "whisper.h"

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "WhisperJNI", __VA_ARGS__)

static std::string json_escape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (static_cast<unsigned char>(c) < 0x20) out += ' ';
                else out += c;
        }
    }
    return out;
}

// Reads a 16kHz mono 16-bit PCM WAV file into float samples [-1, 1]
static bool read_wav_16k_mono(const std::string& path, std::vector<float>& pcmf32) {
    std::ifstream ifs(path, std::ios::binary);
    if (!ifs.is_open()) return false;
    char hdr[44];
    ifs.read(hdr, 44);
    if (ifs.gcount() < 44) return false;
    std::vector<int16_t> buf;
    ifs.seekg(0, std::ios::end);
    std::streamsize dataBytes = static_cast<std::streamsize>(ifs.tellg()) - 44;
    if (dataBytes <= 0) return false;
    ifs.seekg(44, std::ios::beg);
    size_t nSamples = static_cast<size_t>(dataBytes) / sizeof(int16_t);
    buf.resize(nSamples);
    ifs.read(reinterpret_cast<char*>(buf.data()), static_cast<std::streamsize>(nSamples * sizeof(int16_t)));
    pcmf32.resize(nSamples);
    for (size_t i = 0; i < nSamples; ++i) {
        pcmf32[i] = static_cast<float>(buf[i]) / 32768.0f;
    }
    return true;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_executor_pro_WhisperLocalPlugin_nativeTranscribeWav(
    JNIEnv* env, jobject /*thiz*/,
    jstring jModelPath, jstring jWavPath, jstring jLang, jint jThreads) {

    const char* cModel = env->GetStringUTFChars(jModelPath, nullptr);
    const char* cWav = env->GetStringUTFChars(jWavPath, nullptr);
    const char* cLang = env->GetStringUTFChars(jLang, nullptr);
    std::string modelPath(cModel ? cModel : "");
    std::string wavPath(cWav ? cWav : "");
    std::string lang(cLang ? cLang : "hi");
    env->ReleaseStringUTFChars(jModelPath, cModel);
    env->ReleaseStringUTFChars(jWavPath, cWav);
    env->ReleaseStringUTFChars(jLang, cLang);

    std::vector<float> pcmf32;
    if (!read_wav_16k_mono(wavPath, pcmf32)) {
        LOGE("Failed to read WAV: %s", wavPath.c_str());
        return env->NewStringUTF("{\"words\":[],\"text\":\"\"}");
    }

    struct whisper_context_params cparams = whisper_context_default_params();
    struct whisper_context* ctx = whisper_init_from_file_with_params(modelPath.c_str(), cparams);
    if (!ctx) {
        LOGE("Failed to init whisper context from: %s", modelPath.c_str());
        return env->NewStringUTF("{\"words\":[],\"text\":\"\"}");
    }

    struct whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = std::max(1, static_cast<int>(jThreads));
    params.language = lang.c_str();
    params.translate = false;
    params.token_timestamps = true;
    params.max_len = 1; // Encourage clean word-level segmentation
    params.no_context = true;
    params.single_segment = false;

    if (whisper_full(ctx, params, pcmf32.data(), static_cast<int>(pcmf32.size())) != 0) {
        LOGE("whisper_full failed");
        whisper_free(ctx);
        return env->NewStringUTF("{\"words\":[],\"text\":\"\"}");
    }

    std::ostringstream oss;
    oss << "{\"words\":[";
    std::string fullText;
    bool first = true;
    int nSeg = whisper_full_n_segments(ctx);
    for (int i = 0; i < nSeg; ++i) {
        int nTok = whisper_full_n_tokens(ctx, i);
        for (int j = 0; j < nTok; ++j) {
            const char* txt = whisper_full_get_token_text(ctx, i, j);
            if (!txt || txt[0] == '[' || txt[0] == '\0') continue;
            whisper_token_data td = whisper_full_get_token_data(ctx, i, j);
            double sSec = td.t0 / 100.0;
            double eSec = std::max(sSec + 0.05, td.t1 / 100.0);
            std::string tokStr(txt);
            if (!first) oss << ",";
            first = false;
            oss << "{\"word\":\"" << json_escape(tokStr) << "\","
                << "\"start\":" << sSec << ","
                << "\"end\":" << eSec << "}";
            fullText += tokStr;
        }
    }
    oss << "],\"text\":\"" << json_escape(fullText) << "\"}";
    whisper_free(ctx);
    return env->NewStringUTF(oss.str().c_str());
}
