#include <jni.h>

#include <exception>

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
