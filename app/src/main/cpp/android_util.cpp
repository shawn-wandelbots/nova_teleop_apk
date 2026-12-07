#include "android_util.h"

#include <android_native_app_glue.h>
#include <jni.h>

#include "log.h"

namespace {

bool clear_exception(JNIEnv* env) {
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return true;
    }
    return false;
}

std::string to_std(JNIEnv* env, jstring s) {
    if (!s) return "";
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

}  // namespace

std::vector<std::pair<std::string, std::string>> read_intent_extras(android_app* app,
                                                                    const std::vector<std::string>& keys) {
    std::vector<std::pair<std::string, std::string>> out;
    JNIEnv* env = nullptr;
    if (app->activity->vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return out;
    jobject activity = app->activity->clazz;
    jclass actCls = env->GetObjectClass(activity);
    jmethodID getIntent = env->GetMethodID(actCls, "getIntent", "()Landroid/content/Intent;");
    jobject intent = getIntent ? env->CallObjectMethod(activity, getIntent) : nullptr;
    if (clear_exception(env) || !intent) return out;
    jclass intentCls = env->GetObjectClass(intent);
    jmethodID getExtras = env->GetMethodID(intentCls, "getExtras", "()Landroid/os/Bundle;");
    jobject bundle = getExtras ? env->CallObjectMethod(intent, getExtras) : nullptr;
    if (clear_exception(env) || !bundle) return out;
    jclass bundleCls = env->GetObjectClass(bundle);
    jmethodID get = env->GetMethodID(bundleCls, "get", "(Ljava/lang/String;)Ljava/lang/Object;");
    jclass objCls = env->FindClass("java/lang/Object");
    jmethodID toString = objCls ? env->GetMethodID(objCls, "toString", "()Ljava/lang/String;") : nullptr;
    if (clear_exception(env) || !get || !toString) return out;
    for (const std::string& key : keys) {
        jstring jkey = env->NewStringUTF(key.c_str());
        jobject val = env->CallObjectMethod(bundle, get, jkey);
        if (!clear_exception(env) && val) {
            jstring s = static_cast<jstring>(env->CallObjectMethod(val, toString));
            if (!clear_exception(env) && s) out.emplace_back(key, to_std(env, s));
            if (s) env->DeleteLocalRef(s);
        }
        if (val) env->DeleteLocalRef(val);
        env->DeleteLocalRef(jkey);
    }
    return out;
}

std::string external_files_dir(android_app* app) {
    JNIEnv* env = nullptr;
    if (app->activity->vm->AttachCurrentThread(&env, nullptr) == JNI_OK && env) {
        jobject activity = app->activity->clazz;
        jclass actCls = env->GetObjectClass(activity);
        jmethodID m = env->GetMethodID(actCls, "getExternalFilesDir", "(Ljava/lang/String;)Ljava/io/File;");
        jobject file = m ? env->CallObjectMethod(activity, m, nullptr) : nullptr;
        if (!clear_exception(env) && file) {
            jclass fileCls = env->GetObjectClass(file);
            jmethodID getPath = env->GetMethodID(fileCls, "getAbsolutePath", "()Ljava/lang/String;");
            jstring s = getPath ? static_cast<jstring>(env->CallObjectMethod(file, getPath)) : nullptr;
            if (!clear_exception(env) && s) return to_std(env, s);
        }
    }
    if (app->activity->externalDataPath) return app->activity->externalDataPath;
    return "";
}

bool call_activity_void(android_app* app, const char* name) {
    JNIEnv* env = nullptr;
    if (!app || app->activity->vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return false;
    jclass cls = env->GetObjectClass(app->activity->clazz);
    jmethodID m = cls ? env->GetMethodID(cls, name, "()V") : nullptr;
    if (clear_exception(env) || !m) return false;
    env->CallVoidMethod(app->activity->clazz, m);
    return !clear_exception(env);
}

bool call_activity_pointer(android_app* app, int panel, float u, float v, bool trigger, bool interactive) {
    JNIEnv* env = nullptr;
    if (!app || app->activity->vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return false;
    jclass cls = env->GetObjectClass(app->activity->clazz);
    jmethodID m = cls ? env->GetMethodID(cls, "onPointer", "(IFFZZ)V") : nullptr;
    if (clear_exception(env) || !m) return false;
    env->CallVoidMethod(app->activity->clazz, m, (jint)panel, (jfloat)u, (jfloat)v, (jboolean)trigger,
                        (jboolean)interactive);
    return !clear_exception(env);
}

bool call_activity_stats(android_app* app, const float* values, int count) {
    JNIEnv* env = nullptr;
    if (!app || app->activity->vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return false;
    jclass cls = env->GetObjectClass(app->activity->clazz);
    jmethodID m = cls ? env->GetMethodID(cls, "onStats", "([F)V") : nullptr;
    if (clear_exception(env) || !m) return false;
    jfloatArray arr = env->NewFloatArray(count);
    if (!arr) return false;
    env->SetFloatArrayRegion(arr, 0, count, values);
    env->CallVoidMethod(app->activity->clazz, m, arr);
    env->DeleteLocalRef(arr);
    return !clear_exception(env);
}
