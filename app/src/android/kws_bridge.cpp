#include <jni.h>
#include <string>
#include <vector>
#include "c-api.h"

struct Engine {
  const SherpaOnnxKeywordSpotter *spotter = nullptr;
  const SherpaOnnxOnlineStream *stream = nullptr;
  ~Engine() {
    if (stream) SherpaOnnxDestroyOnlineStream(stream);
    if (spotter) SherpaOnnxDestroyKeywordSpotter(spotter);
  }
};

extern "C" JNIEXPORT jlong JNICALL Java_KwsEngine_create(JNIEnv *env, jclass, jstring directory) {
  const char *path = env->GetStringUTFChars(directory, nullptr);
  std::string base(path);
  env->ReleaseStringUTFChars(directory, path);
  std::string encoder=base+"/encoder-epoch-12-avg-2-chunk-16-left-64.onnx";
  std::string decoder=base+"/decoder-epoch-12-avg-2-chunk-16-left-64.onnx";
  std::string joiner=base+"/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx";
  std::string tokens=base+"/tokens.txt", keywords=base+"/wake.txt";
  SherpaOnnxKeywordSpotterConfig config{};
  config.feat_config.sample_rate=16000; config.feat_config.feature_dim=80;
  config.model_config.transducer={encoder.c_str(),decoder.c_str(),joiner.c_str()};
  // 【2026-12-15】num_threads 2 -> 1：onnxruntime 的线程池默认会自旋等待，
  // 在这台 4 核 A53 上空转的 worker 把 3 个核吃掉（实测 app 302% CPU），
  // 小爱唤醒因此卡顿。小模型单线程反而更快（官方实测 14M RTF 单线程优于多线程）。
  config.model_config.tokens=tokens.c_str(); config.model_config.num_threads=1;
  config.model_config.provider="cpu"; config.model_config.model_type="zipformer2";
  config.max_active_paths=8; config.num_trailing_blanks=0;
  config.keywords_score=3.0f; config.keywords_threshold=0.1f;
  config.keywords_file=keywords.c_str();
  Engine *engine=new Engine;
  engine->spotter=SherpaOnnxCreateKeywordSpotter(&config);
  if (engine->spotter) engine->stream=SherpaOnnxCreateKeywordStream(engine->spotter);
  if (!engine->stream) {
    delete engine;
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),"KWS initialization failed");
    return 0;
  }
  return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT jboolean JNICALL Java_KwsEngine_accept(JNIEnv *env,jclass,jlong handle,jfloatArray samples) {
  Engine *engine=reinterpret_cast<Engine *>(handle);
  jsize count=env->GetArrayLength(samples);
  std::vector<float> pcm(count);
  env->GetFloatArrayRegion(samples,0,count,pcm.data());
  SherpaOnnxOnlineStreamAcceptWaveform(engine->stream,16000,pcm.data(),count);
  bool hit=false;
  while (SherpaOnnxIsKeywordStreamReady(engine->spotter,engine->stream)) {
    SherpaOnnxDecodeKeywordStream(engine->spotter,engine->stream);
    const auto *result=SherpaOnnxGetKeywordResult(engine->spotter,engine->stream);
    if (result && result->keyword && result->keyword[0]) hit=true;
    if (result) SherpaOnnxDestroyKeywordResult(result);
    if (hit) { SherpaOnnxResetKeywordStream(engine->spotter,engine->stream); break; }
  }
  return hit;
}

/**
 * Same decode, but returns WHICH keyword fired (the `@label` from wake.txt).
 *
 * Why this exists: with a single spotter holding both the wake word and the
 * "回到小爱" switch word, the boolean API cannot tell them apart, so the Java
 * side used to replay the last 2.5 s of audio through a second spotter to
 * decide. Measured on device that replay cost 2953 ms out of a ~3.4 s wake
 * latency. sherpa already reports the matched keyword, we just never surfaced
 * it. Returns an empty string when nothing fired.
 */
extern "C" JNIEXPORT jstring JNICALL Java_KwsEngine_acceptKeyword(JNIEnv *env,jclass,jlong handle,jfloatArray samples) {
  Engine *engine=reinterpret_cast<Engine *>(handle);
  jsize count=env->GetArrayLength(samples);
  std::vector<float> pcm(count);
  env->GetFloatArrayRegion(samples,0,count,pcm.data());
  SherpaOnnxOnlineStreamAcceptWaveform(engine->stream,16000,pcm.data(),count);
  std::string matched;
  while (SherpaOnnxIsKeywordStreamReady(engine->spotter,engine->stream)) {
    SherpaOnnxDecodeKeywordStream(engine->spotter,engine->stream);
    const auto *result=SherpaOnnxGetKeywordResult(engine->spotter,engine->stream);
    if (result && result->keyword && result->keyword[0]) matched = result->keyword;
    if (result) SherpaOnnxDestroyKeywordResult(result);
    if (!matched.empty()) { SherpaOnnxResetKeywordStream(engine->spotter,engine->stream); break; }
  }
  // 没命中时返回 null，而不是空串：这个函数每 20ms 调一次，
  // 每次都 NewStringUTF 会在 1GB 的机器上持续制造小对象，实测 worst_feed 从 130ms 涨到 400ms。
  if (matched.empty()) return nullptr;
  return env->NewStringUTF(matched.c_str());
}

extern "C" JNIEXPORT void JNICALL Java_KwsEngine_reset(JNIEnv *,jclass,jlong handle) {
  Engine *engine=reinterpret_cast<Engine *>(handle);
  // Recreate stream so feature history from a previous conversation cannot trigger.
  SherpaOnnxDestroyOnlineStream(engine->stream);
  engine->stream=SherpaOnnxCreateKeywordStream(engine->spotter);
}

extern "C" JNIEXPORT void JNICALL Java_KwsEngine_destroy(JNIEnv *,jclass,jlong handle) {
  delete reinterpret_cast<Engine *>(handle);
}
