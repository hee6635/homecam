// WebRTC AEC3 (webrtc-audio-processing) for the app's two-way talk: a small JNI wrapper.
// The app feeds 10 ms frames: first what the camera speaker played (render), then what the camera
// mic heard (capture), and gets the capture back with my voice removed.
#include <jni.h>
#include <cstdint>
#include <type_traits>
#include <modules/audio_processing/include/audio_processing.h>

namespace {
struct H {
    decltype(webrtc::AudioProcessingBuilder().Create()) apm;
    int rate;
};
}

extern "C" {

JNIEXPORT jlong JNICALL Java_com_homecam_viewer_Aec3_create(JNIEnv*, jobject, jint rate) {
    auto* h = new H{webrtc::AudioProcessingBuilder().Create(), rate};
    if (!h->apm) { delete h; return 0; }
    webrtc::AudioProcessing::Config c;
    c.echo_canceller.enabled = true;
    c.echo_canceller.mobile_mode = false;          // full AEC3, not the old mobile AECM
    c.high_pass_filter.enabled = true;
    c.noise_suppression.enabled = false;           // keep the other side's sound as it is
    c.gain_controller1.enabled = false;
    c.gain_controller2.enabled = false;
    h->apm->ApplyConfig(c);
    h->apm->Initialize();
    return reinterpret_cast<jlong>(h);
}

JNIEXPORT void JNICALL Java_com_homecam_viewer_Aec3_render(JNIEnv* env, jobject, jlong p, jshortArray a) {
    auto* h = reinterpret_cast<H*>(p);
    if (!h) return;
    jshort* s = env->GetShortArrayElements(a, nullptr);
    webrtc::StreamConfig sc(h->rate, 1);
    h->apm->ProcessReverseStream(reinterpret_cast<const int16_t*>(s), sc, sc, reinterpret_cast<int16_t*>(s));
    env->ReleaseShortArrayElements(a, s, JNI_ABORT);
}

JNIEXPORT void JNICALL Java_com_homecam_viewer_Aec3_capture(JNIEnv* env, jobject, jlong p, jshortArray a) {
    auto* h = reinterpret_cast<H*>(p);
    if (!h) return;
    jshort* s = env->GetShortArrayElements(a, nullptr);
    webrtc::StreamConfig sc(h->rate, 1);
    h->apm->set_stream_delay_ms(0);
    h->apm->ProcessStream(reinterpret_cast<const int16_t*>(s), sc, sc, reinterpret_cast<int16_t*>(s));
    env->ReleaseShortArrayElements(a, s, 0);
}

JNIEXPORT jdouble JNICALL Java_com_homecam_viewer_Aec3_erle(JNIEnv*, jobject, jlong p) {
    auto* h = reinterpret_cast<H*>(p);
    if (!h) return -1;
    auto st = h->apm->GetStatistics();
    return st.echo_return_loss_enhancement ? *st.echo_return_loss_enhancement : -1.0;
}

JNIEXPORT jint JNICALL Java_com_homecam_viewer_Aec3_delayMs(JNIEnv*, jobject, jlong p) {
    auto* h = reinterpret_cast<H*>(p);
    if (!h) return -1;
    auto st = h->apm->GetStatistics();
    return st.delay_ms ? *st.delay_ms : -1;
}

JNIEXPORT void JNICALL Java_com_homecam_viewer_Aec3_destroy(JNIEnv*, jobject, jlong p) {
    auto* h = reinterpret_cast<H*>(p);
    if (!h) return;
    if constexpr (std::is_pointer_v<decltype(h->apm)>) delete h->apm;
    delete h;
}

}
