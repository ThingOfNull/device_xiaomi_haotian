/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

#define LOG_TAG "XiaomiAonJni"

#include <android/binder_ibinder.h>
#include <android/binder_manager.h>
#include <android/binder_parcel.h>
#include <android/binder_stability.h>
#include <jni.h>
#include <log/log.h>

#include <cstdint>
#include <mutex>
#include <vector>

namespace {

constexpr char kServiceInstance[] = "vendor.xiaomi.hardware.aon.IAlwaysOn/miaonservicehal";
constexpr char kIAlwaysOnDesc[] = "vendor.xiaomi.hardware.aon.IAlwaysOn";
constexpr char kIAlwaysOnListenerDesc[] = "vendor.xiaomi.hardware.aon.IAlwaysOnListener";

JavaVM* gVm = nullptr;
std::mutex gLock;
AIBinder* gService = nullptr;
AIBinder* gListener = nullptr;
int32_t gActiveServiceType = -1;
jobject gJavaCallback = nullptr;
jmethodID gOnEventMethod = nullptr;
AIBinder_Class* gServiceClass = nullptr;
AIBinder_Class* gListenerClass = nullptr;

void* onCreate(void* args) { return args; }
void onDestroy(void*) {}

binder_status_t onServiceTransact(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return STATUS_UNKNOWN_TRANSACTION;
}

binder_status_t onListenerTransact(AIBinder*, transaction_code_t code,
                                   const AParcel* in, AParcel* out) {
    if (code != FIRST_CALL_TRANSACTION + 0) {
        return STATUS_UNKNOWN_TRANSACTION;
    }

    int32_t type = 0;
    int32_t len = -1;
    AParcel_readInt32(in, &type);
    AParcel_readInt32(in, &len);

    std::vector<int32_t> data;
    if (len > 0 && len <= 256) {
        data.resize(static_cast<size_t>(len));
        for (int32_t i = 0; i < len; ++i) {
            AParcel_readInt32(in, &data[static_cast<size_t>(i)]);
        }
    }

    AParcel_writeInt32(out, 0);  // EX_NONE

    jobject cb = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(gLock);
        cb = gJavaCallback;
        mid = gOnEventMethod;
    }

    if (gVm != nullptr && cb != nullptr && mid != nullptr) {
        JNIEnv* env = nullptr;
        bool attached = false;
        if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
            if (gVm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
                attached = true;
            }
        }
        if (env != nullptr) {
            jintArray arr = env->NewIntArray(static_cast<jsize>(data.size()));
            if (arr != nullptr) {
                if (!data.empty()) {
                    env->SetIntArrayRegion(arr, 0, static_cast<jsize>(data.size()), data.data());
                }
                env->CallVoidMethod(cb, mid, static_cast<jint>(type), arr);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
                env->DeleteLocalRef(arr);
            }
            if (attached) {
                gVm->DetachCurrentThread();
            }
        }
    }

    return STATUS_OK;
}

AIBinder* getServiceLocked() {
    if (gServiceClass == nullptr) {
        gServiceClass = AIBinder_Class_define(kIAlwaysOnDesc, onCreate, onDestroy,
                                              onServiceTransact);
    }
    if (gService != nullptr && AIBinder_isAlive(gService)) {
        return gService;
    }
    if (gService != nullptr) {
        AIBinder_decStrong(gService);
        gService = nullptr;
    }
    AIBinder* svc = AServiceManager_checkService(kServiceInstance);
    if (svc == nullptr) {
        ALOGW("AON HAL service %s unavailable", kServiceInstance);
        return nullptr;
    }
    if (!AIBinder_associateClass(svc, gServiceClass)) {
        ALOGW("Failed to associate class for AON HAL service");
        AIBinder_decStrong(svc);
        return nullptr;
    }
    gService = svc;
    return gService;
}

void stopSessionLocked(JNIEnv* env) {
    if (gService != nullptr && gListener != nullptr && gActiveServiceType >= 0) {
        AParcel* in = nullptr;
        AParcel* out = nullptr;
        if (AIBinder_prepareTransaction(gService, &in) == STATUS_OK) {
            AParcel_writeInt32(in, gActiveServiceType);
            AParcel_writeStrongBinder(in, gListener);
            AIBinder_transact(gService, FIRST_CALL_TRANSACTION + 2, &in, &out, 0);
            if (out != nullptr) {
                AParcel_delete(out);
            }
        }
    }
    if (gListener != nullptr) {
        AIBinder_decStrong(gListener);
        gListener = nullptr;
    }
    gActiveServiceType = -1;
    if (gJavaCallback != nullptr && env != nullptr) {
        env->DeleteGlobalRef(gJavaCallback);
        gJavaCallback = nullptr;
    }
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    gVm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_lineageos_xiaomi_aon_XiaomiAonBridge_nativeGetCapability(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gLock);
    AIBinder* svc = getServiceLocked();
    if (svc == nullptr) {
        return -1;
    }
    AParcel* in = nullptr;
    AParcel* out = nullptr;
    if (AIBinder_prepareTransaction(svc, &in) != STATUS_OK) {
        return -1;
    }
    binder_status_t st = AIBinder_transact(svc, FIRST_CALL_TRANSACTION + 0, &in, &out, 0);
    int32_t ex = -1;
    int32_t cap = -1;
    if (st == STATUS_OK && out != nullptr) {
        AParcel_readInt32(out, &ex);
        if (ex == 0) {
            AParcel_readInt32(out, &cap);
        }
    }
    if (out != nullptr) {
        AParcel_delete(out);
    }
    return (st == STATUS_OK && ex == 0) ? cap : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_lineageos_xiaomi_aon_XiaomiAonBridge_nativeStartSession(
        JNIEnv* env, jclass, jint serviceType, jfloat fps, jint timeoutMs, jobject callback) {
    std::lock_guard<std::mutex> lock(gLock);
    stopSessionLocked(env);

    AIBinder* svc = getServiceLocked();
    if (svc == nullptr || callback == nullptr) {
        return -1;
    }

    jclass cbClass = env->GetObjectClass(callback);
    jmethodID mid = env->GetMethodID(cbClass, "onAonEvent", "(I[I)V");
    env->DeleteLocalRef(cbClass);
    if (mid == nullptr) {
        return -2;
    }

    if (gListenerClass == nullptr) {
        gListenerClass = AIBinder_Class_define(kIAlwaysOnListenerDesc, onCreate, onDestroy,
                                               onListenerTransact);
    }
    AIBinder* listener = AIBinder_new(gListenerClass, nullptr);
    if (listener == nullptr) {
        return -3;
    }
    AIBinder_markVintfStability(listener);

    gJavaCallback = env->NewGlobalRef(callback);
    gOnEventMethod = mid;
    gListener = listener;
    gActiveServiceType = serviceType;

    AParcel* in = nullptr;
    AParcel* out = nullptr;
    if (AIBinder_prepareTransaction(svc, &in) != STATUS_OK) {
        stopSessionLocked(env);
        return -4;
    }
    AParcel_writeInt32(in, serviceType);
    AParcel_writeFloat(in, fps);
    AParcel_writeInt32(in, timeoutMs);
    AParcel_writeStrongBinder(in, listener);

    binder_status_t st = AIBinder_transact(svc, FIRST_CALL_TRANSACTION + 1, &in, &out, 0);
    int32_t ex = -1;
    int32_t ret = -1;
    if (st == STATUS_OK && out != nullptr) {
        AParcel_readInt32(out, &ex);
        if (ex == 0) {
            AParcel_readInt32(out, &ret);
        }
    }
    if (out != nullptr) {
        AParcel_delete(out);
    }

    if (st != STATUS_OK || ex != 0 || ret != 0) {
        ALOGW("registerListener(type=%d) failed: st=%d ex=%d ret=%d", serviceType, st, ex, ret);
        stopSessionLocked(env);
        return (ret != 0) ? ret : -5;
    }

    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_org_lineageos_xiaomi_aon_XiaomiAonBridge_nativeStopSession(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(gLock);
    stopSessionLocked(env);
}
