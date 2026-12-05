#include <jni.h>

JNIEXPORT jint JNICALL Java_com_github_catvod_spider_FreedeskNativeFixture_nativeValue(JNIEnv *env, jclass type) {
    (void)env;
    (void)type;
    return 42;
}
