#include <jni.h>

#include <exception>

#include "story_teller.h"
#include "text_reader.h"

/** The text comes as UTF-8 bytes, because JNI's own strings use a different encoding for emoji. */
extern "C" JNIEXPORT jfloatArray JNICALL
Java_app_contained_videos_TextReader_read(JNIEnv *env, jobject, jstring path, jbyteArray text, jint limit, jint threads) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    const std::string file(p);
    env->ReleaseStringUTFChars(path, p);
    std::string words(env->GetArrayLength(text), '\0');
    env->GetByteArrayRegion(text, 0, (jsize) words.size(), reinterpret_cast<jbyte *>(words.data()));
    try {
        const std::vector<float> rows = read_text(file, words, limit, threads);
        jfloatArray out = env->NewFloatArray((jsize) rows.size());
        if (out) env->SetFloatArrayRegion(out, 0, (jsize) rows.size(), rows.data());
        return out;
    } catch (const std::exception &e) {
        env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
        return nullptr;
    }
}

static StoryTeller *teller(jlong handle) { return reinterpret_cast<StoryTeller *>(handle); }

static std::string bytes(JNIEnv *env, jbyteArray from) {
    std::string out(env->GetArrayLength(from), '\0');
    env->GetByteArrayRegion(from, 0, (jsize) out.size(), reinterpret_cast<jbyte *>(out.data()));
    return out;
}

extern "C" JNIEXPORT jlong JNICALL
Java_app_contained_StoryTeller_open(JNIEnv *env, jobject, jstring path, jint room, jint threads, jboolean rearrange) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    const std::string file(p);
    env->ReleaseStringUTFChars(path, p);
    try {
        return reinterpret_cast<jlong>(new StoryTeller(file, room, threads, rearrange));
    } catch (const std::exception &e) {
        env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_contained_StoryTeller_reply(JNIEnv *env, jobject, jlong handle, jobjectArray roles, jobjectArray texts, jint longest, jint seed, jobject listener) {
    std::vector<StoryTeller::Turn> turns;
    for (jsize i = 0; i < env->GetArrayLength(roles); i++) {
        auto role = (jstring) env->GetObjectArrayElement(roles, i);
        auto text = (jbyteArray) env->GetObjectArrayElement(texts, i);
        const char *r = env->GetStringUTFChars(role, nullptr);
        turns.push_back({r, bytes(env, text)});
        env->ReleaseStringUTFChars(role, r);
        env->DeleteLocalRef(role);
        env->DeleteLocalRef(text);
    }
    const jmethodID on_text = env->GetMethodID(env->GetObjectClass(listener), "onText", "([B)V");
    try {
        teller(handle)->reply(turns, longest, (unsigned) seed, [&](const std::string &piece) {
            if (env->ExceptionCheck()) return;
            jbyteArray out = env->NewByteArray((jsize) piece.size());
            env->SetByteArrayRegion(out, 0, (jsize) piece.size(), reinterpret_cast<const jbyte *>(piece.data()));
            env->CallVoidMethod(listener, on_text, out);
            env->DeleteLocalRef(out);
            if (env->ExceptionCheck()) teller(handle)->stop();
        });
    } catch (const std::exception &e) {
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
    }
}

extern "C" JNIEXPORT void JNICALL Java_app_contained_StoryTeller_stop(JNIEnv *, jobject, jlong handle) { teller(handle)->stop(); }
extern "C" JNIEXPORT void JNICALL Java_app_contained_StoryTeller_close(JNIEnv *, jobject, jlong handle) { delete teller(handle); }
