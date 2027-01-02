#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "QNN/HTP/QnnHtpDevice.h"
#include "QNN/HTP/QnnHtpPerfInfrastructure.h"
#include "QNN/QnnInterface.h"
#include "QNN/System/QnnSystemInterface.h"

#define LOG_TAG "LyraQnnJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

using QnnInterfaceGetProvidersFn =
    Qnn_ErrorHandle_t (*)(const QnnInterface_t*** providerList, uint32_t* numProviders);
using QnnSystemInterfaceGetProvidersFn =
    Qnn_ErrorHandle_t (*)(const QnnSystemInterface_t*** providerList, uint32_t* numProviders);

void qnnLogCallback(const char* fmt, QnnLog_Level_t level, uint64_t /*timestamp*/, va_list args) {
    int prio = ANDROID_LOG_INFO;
    if (level == QNN_LOG_LEVEL_ERROR) prio = ANDROID_LOG_ERROR;
    else if (level == QNN_LOG_LEVEL_WARN) prio = ANDROID_LOG_WARN;
    else return; // suppress verbose info/debug chatter
    __android_log_vprint(prio, LOG_TAG, fmt, args);
}

struct TensorDesc {
    uint32_t id = 0;
    std::string name;
    Qnn_TensorType_t type = QNN_TENSOR_TYPE_UNDEFINED;
    Qnn_TensorDataFormat_t dataFormat = QNN_TENSOR_DATA_FORMAT_FLAT_BUFFER;
    Qnn_DataType_t dataType = QNN_DATATYPE_UNDEFINED;
    Qnn_QuantizeParams_t quantizeParams = QNN_QUANTIZE_PARAMS_INIT;
    std::vector<uint32_t> dims;
    size_t elemCount = 0;
    size_t byteSize = 0;
    float scale = 1.0f;
    int32_t offset = 0;
};

size_t dataTypeByteSize(Qnn_DataType_t dt) {
    switch (dt) {
        case QNN_DATATYPE_FLOAT_32:
        case QNN_DATATYPE_INT_32:
        case QNN_DATATYPE_UINT_32:
            return 4;
        case QNN_DATATYPE_FLOAT_16:
        case QNN_DATATYPE_UFIXED_POINT_16:
        case QNN_DATATYPE_SFIXED_POINT_16:
        case QNN_DATATYPE_INT_16:
        case QNN_DATATYPE_UINT_16:
            return 2;
        case QNN_DATATYPE_UFIXED_POINT_8:
        case QNN_DATATYPE_SFIXED_POINT_8:
        case QNN_DATATYPE_INT_8:
        case QNN_DATATYPE_UINT_8:
            return 1;
        default:
            return 0;
    }
}

bool extractTensorDesc(const Qnn_Tensor_t& src, TensorDesc& dst) {
    if (src.version == QNN_TENSOR_VERSION_1) {
        const auto& t = src.v1;
        dst.id = t.id;
        dst.name = t.name ? t.name : "";
        dst.type = t.type;
        dst.dataFormat = t.dataFormat;
        dst.dataType = t.dataType;
        dst.quantizeParams = t.quantizeParams;
        dst.dims.assign(t.dimensions, t.dimensions + t.rank);
    } else if (src.version == QNN_TENSOR_VERSION_2) {
        const auto& t = src.v2;
        dst.id = t.id;
        dst.name = t.name ? t.name : "";
        dst.type = t.type;
        dst.dataFormat = t.dataFormat;
        dst.dataType = t.dataType;
        dst.quantizeParams = t.quantizeParams;
        dst.dims.assign(t.dimensions, t.dimensions + t.rank);
    } else {
        return false;
    }

    size_t elems = 1;
    for (uint32_t d : dst.dims) elems *= static_cast<size_t>(d);
    const size_t bpe = dataTypeByteSize(dst.dataType);
    if (elems == 0 || bpe == 0) return false;
    dst.elemCount = elems;
    dst.byteSize = elems * bpe;

    if (dst.quantizeParams.encodingDefinition == QNN_DEFINITION_DEFINED &&
        dst.quantizeParams.quantizationEncoding == QNN_QUANTIZATION_ENCODING_SCALE_OFFSET) {
        dst.scale = dst.quantizeParams.scaleOffsetEncoding.scale;
        dst.offset = dst.quantizeParams.scaleOffsetEncoding.offset;
    }
    return true;
}

Qnn_Tensor_t makeRuntimeTensor(const TensorDesc& desc, void* rawBuf) {
    Qnn_Tensor_t t = QNN_TENSOR_INIT;
    t.version = QNN_TENSOR_VERSION_1;
    t.v1.id = desc.id;
    t.v1.name = desc.name.c_str();
    t.v1.type = desc.type;
    t.v1.dataFormat = desc.dataFormat;
    t.v1.dataType = desc.dataType;
    t.v1.quantizeParams = desc.quantizeParams;
    t.v1.rank = static_cast<uint32_t>(desc.dims.size());
    t.v1.dimensions = const_cast<uint32_t*>(desc.dims.data());
    t.v1.memType = QNN_TENSORMEMTYPE_RAW;
    t.v1.clientBuf.data = rawBuf;
    t.v1.clientBuf.dataSize = static_cast<uint32_t>(desc.byteSize);
    return t;
}

struct QnnSession {
    std::mutex execMutex;
    void* backendSo = nullptr;
    void* systemSo = nullptr;
    QNN_INTERFACE_VER_TYPE qnn = {};
    QNN_SYSTEM_INTERFACE_VER_TYPE qnnSys = {};

    Qnn_LogHandle_t logHandle = nullptr;
    Qnn_BackendHandle_t backendHandle = nullptr;
    Qnn_DeviceHandle_t deviceHandle = nullptr;
    Qnn_ContextHandle_t contextHandle = nullptr;
    Qnn_GraphHandle_t graphHandle = nullptr;

    QnnHtpDevice_PerfInfrastructure_t perfInfra = QNN_HTP_DEVICE_PERF_INFRASTRUCTURE_INIT;
    uint32_t powerConfigId = 0;
    bool hasPowerConfig = false;

    std::string graphName;
    TensorDesc inputDesc;
    TensorDesc outputDesc;
    std::vector<uint8_t> inputRawBuf;
    std::vector<uint8_t> outputRawBuf;
    std::vector<float> tmpFloatIn;
    std::vector<float> tmpFloatOut;

    void setBurstPerformance(bool enable) {
        if (!hasPowerConfig || !perfInfra.setPowerConfig) return;

        QnnHtpPerfInfrastructure_PowerConfig_t dcvsCfg = {};
        dcvsCfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_DCVS_V3;
        dcvsCfg.dcvsV3Config.contextId = powerConfigId;
        dcvsCfg.dcvsV3Config.setDcvsEnable = 1;
        dcvsCfg.dcvsV3Config.dcvsEnable = enable ? 0 : 1;
        dcvsCfg.dcvsV3Config.powerMode = enable
            ? QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_PERFORMANCE_MODE
            : QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_POWER_SAVER_MODE;
        dcvsCfg.dcvsV3Config.setSleepLatency = 1;
        dcvsCfg.dcvsV3Config.sleepLatency = enable ? 40 : 1000;
        dcvsCfg.dcvsV3Config.setSleepDisable = 1;
        dcvsCfg.dcvsV3Config.sleepDisable = enable ? 1 : 0;
        dcvsCfg.dcvsV3Config.setBusParams = 1;
        dcvsCfg.dcvsV3Config.busVoltageCornerMin =
            enable ? DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER : DCVS_VOLTAGE_VCORNER_SVS2;
        dcvsCfg.dcvsV3Config.busVoltageCornerTarget =
            enable ? DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER : DCVS_VOLTAGE_VCORNER_SVS2;
        dcvsCfg.dcvsV3Config.busVoltageCornerMax = DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER;
        dcvsCfg.dcvsV3Config.setCoreParams = 1;
        dcvsCfg.dcvsV3Config.coreVoltageCornerMin =
            enable ? DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER : DCVS_VOLTAGE_VCORNER_SVS2;
        dcvsCfg.dcvsV3Config.coreVoltageCornerTarget =
            enable ? DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER : DCVS_VOLTAGE_VCORNER_SVS2;
        dcvsCfg.dcvsV3Config.coreVoltageCornerMax = DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER;

        QnnHtpPerfInfrastructure_PowerConfig_t rpcCfg = {};
        rpcCfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_RPC_CONTROL_LATENCY;
        rpcCfg.rpcControlLatencyConfig = enable ? 100 : 1000;

        QnnHtpPerfInfrastructure_PowerConfig_t pollCfg = {};
        pollCfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_RPC_POLLING_TIME;
        pollCfg.rpcPollingTimeConfig = enable ? QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_MAX_RPC_POLLING_TIME : 0;

        QnnHtpPerfInfrastructure_PowerConfig_t hmxCfg = {};
        hmxCfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_HMX_TIMEOUT_INTERVAL_US;
        hmxCfg.hmxTimeoutIntervalUsConfig = enable ? 500000 : 10000;

        const QnnHtpPerfInfrastructure_PowerConfig_t* fullCfgs[] = {
            &dcvsCfg, &rpcCfg, &pollCfg, &hmxCfg, nullptr
        };
        Qnn_ErrorHandle_t err = perfInfra.setPowerConfig(powerConfigId, fullCfgs);
        if (err != QNN_SUCCESS) {
            const QnnHtpPerfInfrastructure_PowerConfig_t* baseCfgs[] = {&dcvsCfg, &rpcCfg, nullptr};
            err = perfInfra.setPowerConfig(powerConfigId, baseCfgs);
            if (err != QNN_SUCCESS) {
                LOGW("setPowerConfig(burst=%d) returned %lu", enable ? 1 : 0, (unsigned long)err);
            }
        }
    }

    ~QnnSession() {
        if (hasPowerConfig && perfInfra.destroyPowerConfigId) {
            setBurstPerformance(false);
            perfInfra.destroyPowerConfigId(powerConfigId);
            hasPowerConfig = false;
        }
        if (contextHandle && qnn.contextFree) {
            qnn.contextFree(contextHandle, nullptr);
            contextHandle = nullptr;
        }
        if (deviceHandle && qnn.deviceFree) {
            qnn.deviceFree(deviceHandle);
            deviceHandle = nullptr;
        }
        if (backendHandle && qnn.backendFree) {
            qnn.backendFree(backendHandle);
            backendHandle = nullptr;
        }
        if (logHandle && qnn.logFree) {
            qnn.logFree(logHandle);
            logHandle = nullptr;
        }
        if (systemSo) dlclose(systemSo);
        if (backendSo) dlclose(backendSo);
    }
};

static inline uint16_t floatToFp16(float f) {
    uint32_t x;
    std::memcpy(&x, &f, sizeof(x));
    uint32_t sign = (x >> 16) & 0x8000u;
    int32_t exp = static_cast<int32_t>((x >> 23) & 0xFFu) - 127 + 15;
    uint32_t mant = x & 0x7FFFFFu;
    if (exp <= 0) return static_cast<uint16_t>(sign);
    if (exp >= 31) return static_cast<uint16_t>(sign | 0x7BFFu);
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | (mant >> 13));
}

static inline float fp16ToFloat(uint16_t h) {
    uint32_t sign = (static_cast<uint32_t>(h) & 0x8000u) << 16;
    uint32_t exp = (h >> 10) & 0x1Fu;
    uint32_t mant = h & 0x3FFu;
    uint32_t out;
    if (exp == 0) {
        if (mant == 0) {
            out = sign;
        } else {
            float v = static_cast<float>(mant) * (1.0f / 16777216.0f);
            return sign ? -v : v;
        }
    } else if (exp == 31) {
        out = sign | 0x7F800000u | (mant << 13);
    } else {
        out = sign | ((exp + 112u) << 23) | (mant << 13);
    }
    float res;
    std::memcpy(&res, &out, sizeof(res));
    return res;
}

bool readFileBytes(const std::string& path, std::vector<uint8_t>& out) {
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f) return false;
    const std::streamsize sz = f.tellg();
    if (sz <= 0) return false;
    out.resize(static_cast<size_t>(sz));
    f.seekg(0, std::ios::beg);
    return static_cast<bool>(f.read(reinterpret_cast<char*>(out.data()), sz));
}

bool parseBinaryMetadata(QnnSession& s, const std::vector<uint8_t>& binBuf) {
    QnnSystemContext_Handle_t sysCtx = nullptr;
    if (s.qnnSys.systemContextCreate(&sysCtx) != QNN_SUCCESS || !sysCtx) {
        LOGE("systemContextCreate failed");
        return false;
    }
    const QnnSystemContext_BinaryInfo_t* binInfo = nullptr;
    Qnn_ContextBinarySize_t binInfoSize = 0;
    Qnn_ErrorHandle_t err = s.qnnSys.systemContextGetBinaryInfo(
        sysCtx,
        const_cast<uint8_t*>(binBuf.data()),
        static_cast<uint64_t>(binBuf.size()),
        &binInfo,
        &binInfoSize);
    if (err != QNN_SUCCESS || !binInfo) {
        LOGE("systemContextGetBinaryInfo failed: %lu", (unsigned long)err);
        s.qnnSys.systemContextFree(sysCtx);
        return false;
    }

    uint32_t numGraphs = 0;
    const QnnSystemContext_GraphInfo_t* graphs = nullptr;
    if (binInfo->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_1) {
        numGraphs = binInfo->contextBinaryInfoV1.numGraphs;
        graphs = binInfo->contextBinaryInfoV1.graphs;
    } else if (binInfo->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2) {
        numGraphs = binInfo->contextBinaryInfoV2.numGraphs;
        graphs = binInfo->contextBinaryInfoV2.graphs;
    } else if (binInfo->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3) {
        numGraphs = binInfo->contextBinaryInfoV3.numGraphs;
        graphs = binInfo->contextBinaryInfoV3.graphs;
    }
    if (numGraphs == 0 || !graphs) {
        LOGE("No graphs found in QNN context binary");
        s.qnnSys.systemContextFree(sysCtx);
        return false;
    }

    const QnnSystemContext_GraphInfo_t& g0 = graphs[0];
    const char* gName = nullptr;
    uint32_t nIn = 0, nOut = 0;
    const Qnn_Tensor_t* inT = nullptr;
    const Qnn_Tensor_t* outT = nullptr;
    if (g0.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_1) {
        gName = g0.graphInfoV1.graphName;
        nIn = g0.graphInfoV1.numGraphInputs;
        inT = g0.graphInfoV1.graphInputs;
        nOut = g0.graphInfoV1.numGraphOutputs;
        outT = g0.graphInfoV1.graphOutputs;
    } else if (g0.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2) {
        gName = g0.graphInfoV2.graphName;
        nIn = g0.graphInfoV2.numGraphInputs;
        inT = g0.graphInfoV2.graphInputs;
        nOut = g0.graphInfoV2.numGraphOutputs;
        outT = g0.graphInfoV2.graphOutputs;
    } else if (g0.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3) {
        gName = g0.graphInfoV3.graphName;
        nIn = g0.graphInfoV3.numGraphInputs;
        inT = g0.graphInfoV3.graphInputs;
        nOut = g0.graphInfoV3.numGraphOutputs;
        outT = g0.graphInfoV3.graphOutputs;
    }

    bool ok = (gName != nullptr && nIn >= 1 && nOut >= 1 && inT != nullptr && outT != nullptr);
    if (ok) {
        s.graphName = gName;
        ok = extractTensorDesc(inT[0], s.inputDesc) && extractTensorDesc(outT[0], s.outputDesc);
    }
    s.qnnSys.systemContextFree(sysCtx);
    return ok;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_zhuo_c1cam_processing_LyraQnnNative_nativeCreate(
    JNIEnv* env,
    jclass /*clazz*/,
    jstring jHtpSoPath,
    jstring jSystemSoPath,
    jstring jBinPath) {

    const char* htpPathC = env->GetStringUTFChars(jHtpSoPath, nullptr);
    const char* sysPathC = env->GetStringUTFChars(jSystemSoPath, nullptr);
    const char* binPathC = env->GetStringUTFChars(jBinPath, nullptr);
    std::string htpPath(htpPathC ? htpPathC : "");
    std::string sysPath(sysPathC ? sysPathC : "");
    std::string binPath(binPathC ? binPathC : "");
    if (htpPathC) env->ReleaseStringUTFChars(jHtpSoPath, htpPathC);
    if (sysPathC) env->ReleaseStringUTFChars(jSystemSoPath, sysPathC);
    if (binPathC) env->ReleaseStringUTFChars(jBinPath, binPathC);

    auto s = std::make_unique<QnnSession>();

    s->backendSo = dlopen(htpPath.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!s->backendSo) {
        LOGE("dlopen(%s) failed: %s", htpPath.c_str(), dlerror());
        return 0;
    }
    s->systemSo = dlopen(sysPath.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!s->systemSo) {
        LOGE("dlopen(%s) failed: %s", sysPath.c_str(), dlerror());
        return 0;
    }

    auto getProviders = reinterpret_cast<QnnInterfaceGetProvidersFn>(
        dlsym(s->backendSo, "QnnInterface_getProviders"));
    auto getSysProviders = reinterpret_cast<QnnSystemInterfaceGetProvidersFn>(
        dlsym(s->systemSo, "QnnSystemInterface_getProviders"));
    if (!getProviders || !getSysProviders) {
        LOGE("Missing QNN provider entry points");
        return 0;
    }

    const QnnInterface_t** providers = nullptr;
    uint32_t numProviders = 0;
    if (getProviders(&providers, &numProviders) != QNN_SUCCESS || !providers || numProviders == 0) {
        LOGE("QnnInterface_getProviders failed");
        return 0;
    }
    const QnnInterface_t* chosen = nullptr;
    for (uint32_t i = 0; i < numProviders; ++i) {
        if (providers[i] &&
            providers[i]->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR &&
            providers[i]->apiVersion.coreApiVersion.minor <= QNN_API_VERSION_MINOR) {
            chosen = providers[i];
            break;
        }
    }
    if (!chosen) chosen = providers[0];
    s->qnn = chosen->QNN_INTERFACE_VER_NAME;

    const QnnSystemInterface_t** sysProviders = nullptr;
    uint32_t numSysProviders = 0;
    if (getSysProviders(&sysProviders, &numSysProviders) != QNN_SUCCESS || !sysProviders || numSysProviders == 0) {
        LOGE("QnnSystemInterface_getProviders failed");
        return 0;
    }
    s->qnnSys = sysProviders[0]->QNN_SYSTEM_INTERFACE_VER_NAME;

    if (s->qnn.logCreate) {
        s->qnn.logCreate(qnnLogCallback, QNN_LOG_LEVEL_WARN, &s->logHandle);
    }

    Qnn_ErrorHandle_t err = s->qnn.backendCreate(s->logHandle, nullptr, &s->backendHandle);
    if (err != QNN_SUCCESS || !s->backendHandle) {
        LOGE("QnnBackend_create failed: %lu", (unsigned long)err);
        return 0;
    }

    if (s->qnn.deviceCreate) {
        err = s->qnn.deviceCreate(s->logHandle, nullptr, &s->deviceHandle);
        if (err != QNN_SUCCESS && err != QNN_DEVICE_ERROR_UNSUPPORTED_FEATURE) {
            LOGE("QnnDevice_create failed: %lu", (unsigned long)err);
            return 0;
        }
    }

    if (s->qnn.deviceGetInfrastructure) {
        QnnDevice_Infrastructure_t infraPtr = nullptr;
        if (s->qnn.deviceGetInfrastructure(&infraPtr) == QNN_SUCCESS && infraPtr) {
            auto* htpInfra = reinterpret_cast<QnnHtpDevice_Infrastructure_t*>(infraPtr);
            if (htpInfra->infraType == QNN_HTP_DEVICE_INFRASTRUCTURE_TYPE_PERF) {
                s->perfInfra = htpInfra->perfInfra;
                if (s->perfInfra.createPowerConfigId &&
                    s->perfInfra.createPowerConfigId(0, 0, &s->powerConfigId) == QNN_SUCCESS) {
                    s->hasPowerConfig = true;
                }
            }
        }
    }

    std::vector<uint8_t> binBuf;
    if (!readFileBytes(binPath, binBuf)) {
        LOGE("Failed reading context binary: %s", binPath.c_str());
        return 0;
    }

    if (!parseBinaryMetadata(*s, binBuf)) {
        LOGE("Failed parsing QNN context binary metadata");
        return 0;
    }

    err = s->qnn.contextCreateFromBinary(
        s->backendHandle,
        s->deviceHandle,
        nullptr,
        binBuf.data(),
        static_cast<Qnn_ContextBinarySize_t>(binBuf.size()),
        &s->contextHandle,
        nullptr);
    if (err != QNN_SUCCESS || !s->contextHandle) {
        LOGE("QnnContext_createFromBinary failed: %lu (bin=%s)", (unsigned long)err, binPath.c_str());
        return 0;
    }

    err = s->qnn.graphRetrieve(s->contextHandle, s->graphName.c_str(), &s->graphHandle);
    if (err != QNN_SUCCESS || !s->graphHandle) {
        LOGE("QnnGraph_retrieve(%s) failed: %lu", s->graphName.c_str(), (unsigned long)err);
        return 0;
    }

    s->inputRawBuf.resize(s->inputDesc.byteSize);
    s->outputRawBuf.resize(s->outputDesc.byteSize);
    s->tmpFloatIn.resize(s->inputDesc.elemCount);
    s->tmpFloatOut.resize(s->outputDesc.elemCount);

    LOGI("Loaded QNN HTP binary graph=%s in=%zu(dt=0x%x,s=%.3e,o=%d) out=%zu(dt=0x%x,s=%.3e,o=%d)",
         s->graphName.c_str(),
         s->inputDesc.elemCount,
         static_cast<unsigned>(s->inputDesc.dataType),
         s->inputDesc.scale,
         s->inputDesc.offset,
         s->outputDesc.elemCount,
         static_cast<unsigned>(s->outputDesc.dataType),
         s->outputDesc.scale,
         s->outputDesc.offset);

    return reinterpret_cast<jlong>(s.release());
}

JNIEXPORT void JNICALL
Java_com_zhuo_c1cam_processing_LyraQnnNative_nativeSetBurst(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle,
    jboolean enable) {
    if (!handle) return;
    auto* s = reinterpret_cast<QnnSession*>(handle);
    std::lock_guard<std::mutex> lock(s->execMutex);
    s->setBurstPerformance(enable == JNI_TRUE);
}

JNIEXPORT jboolean JNICALL
Java_com_zhuo_c1cam_processing_LyraQnnNative_nativeRunTile(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jfloatArray jInputChw,
    jfloatArray jOutputChw) {
    if (!handle || !jInputChw || !jOutputChw) return JNI_FALSE;
    auto* s = reinterpret_cast<QnnSession*>(handle);
    std::lock_guard<std::mutex> lock(s->execMutex);

    const jsize inLen = env->GetArrayLength(jInputChw);
    const jsize outLen = env->GetArrayLength(jOutputChw);
    if (static_cast<size_t>(inLen) != s->inputDesc.elemCount ||
        static_cast<size_t>(outLen) != s->outputDesc.elemCount) {
        LOGE("Tile tensor size mismatch: got in=%d out=%d expected in=%zu out=%zu",
             inLen, outLen, s->inputDesc.elemCount, s->outputDesc.elemCount);
        return JNI_FALSE;
    }

    env->GetFloatArrayRegion(jInputChw, 0, inLen, s->tmpFloatIn.data());
    if (env->ExceptionCheck()) return JNI_FALSE;

    const size_t nIn = s->inputDesc.elemCount;
    if (s->inputDesc.dataType == QNN_DATATYPE_UFIXED_POINT_16) {
        auto* dst = reinterpret_cast<uint16_t*>(s->inputRawBuf.data());
        const float invScale = 1.0f / s->inputDesc.scale;
        const float negOffset = -static_cast<float>(s->inputDesc.offset);
        const float* src = s->tmpFloatIn.data();
        for (size_t i = 0; i < nIn; ++i) {
            float q = src[i] * invScale + negOffset;
            if (q <= 0.0f) dst[i] = 0u;
            else if (q >= 65535.0f) dst[i] = 65535u;
            else dst[i] = static_cast<uint16_t>(q + 0.5f);
        }
    } else if (s->inputDesc.dataType == QNN_DATATYPE_FLOAT_32) {
        std::memcpy(s->inputRawBuf.data(), s->tmpFloatIn.data(), nIn * sizeof(float));
    } else if (s->inputDesc.dataType == QNN_DATATYPE_FLOAT_16) {
        auto* dst = reinterpret_cast<uint16_t*>(s->inputRawBuf.data());
        const float* src = s->tmpFloatIn.data();
        for (size_t i = 0; i < nIn; ++i) dst[i] = floatToFp16(src[i]);
    } else {
        LOGE("Unsupported input QNN dtype: 0x%x", static_cast<unsigned>(s->inputDesc.dataType));
        return JNI_FALSE;
    }

    Qnn_Tensor_t inTensor = makeRuntimeTensor(s->inputDesc, s->inputRawBuf.data());
    Qnn_Tensor_t outTensor = makeRuntimeTensor(s->outputDesc, s->outputRawBuf.data());

    Qnn_ErrorHandle_t err = s->qnn.graphExecute(
        s->graphHandle,
        &inTensor,
        1,
        &outTensor,
        1,
        nullptr,
        nullptr);
    if (err != QNN_SUCCESS) {
        LOGE("QnnGraph_execute failed: %lu", (unsigned long)err);
        return JNI_FALSE;
    }

    const size_t nOut = s->outputDesc.elemCount;
    float* outF = s->tmpFloatOut.data();
    if (s->outputDesc.dataType == QNN_DATATYPE_UFIXED_POINT_16) {
        const auto* src = reinterpret_cast<const uint16_t*>(s->outputRawBuf.data());
        const float scale = s->outputDesc.scale;
        const int32_t offset = s->outputDesc.offset;
        for (size_t i = 0; i < nOut; ++i) {
            outF[i] = static_cast<float>(static_cast<int32_t>(src[i]) + offset) * scale;
        }
    } else if (s->outputDesc.dataType == QNN_DATATYPE_FLOAT_32) {
        std::memcpy(outF, s->outputRawBuf.data(), nOut * sizeof(float));
    } else if (s->outputDesc.dataType == QNN_DATATYPE_FLOAT_16) {
        const auto* src = reinterpret_cast<const uint16_t*>(s->outputRawBuf.data());
        for (size_t i = 0; i < nOut; ++i) outF[i] = fp16ToFloat(src[i]);
    } else {
        LOGE("Unsupported output QNN dtype: 0x%x", static_cast<unsigned>(s->outputDesc.dataType));
        return JNI_FALSE;
    }

    env->SetFloatArrayRegion(jOutputChw, 0, outLen, outF);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_zhuo_c1cam_processing_LyraQnnNative_nativeDestroy(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle) {
    if (!handle) return;
    auto* s = reinterpret_cast<QnnSession*>(handle);
    delete s;
}

} // extern "C"
