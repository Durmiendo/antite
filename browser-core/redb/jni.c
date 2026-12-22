#include <jni.h>
#include "tabs.h"

JNIEXPORT jbyteArray JNICALL Java_dev_antite_browser_data_RedbBridge_call(
        JNIEnv *env, jclass type, jstring path, jbyteArray request) {
    (void) type;
    jsize size = (*env)->GetArrayLength(env, request);
    if (!size) return NULL;
    const char *file = (*env)->GetStringUTFChars(env, path, NULL);
    if (!file) return NULL;
    jbyte *input = (*env)->GetByteArrayElements(env, request, NULL);
    TabResult result;
    int status = input ? tabs_call(file, (const uint8_t *)input, size, &result) : -1;
    if (input) (*env)->ReleaseByteArrayElements(env, request, input, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, path, file);
    if (status) return NULL;
    jbyteArray bytes = result.size <= INT32_MAX ? (*env)->NewByteArray(env, result.size) : NULL;
    if (bytes && result.size) (*env)->SetByteArrayRegion(env, bytes, 0, result.size, (const jbyte *)result.data);
    tabs_free(&result);
    return bytes;
}
